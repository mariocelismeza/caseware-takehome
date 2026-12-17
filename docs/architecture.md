<p class="eyebrow">CASEWARE — STAFF JAVA DEVELOPER</p>

# Pending Template Updates

<p class="subtitle">Architecture &amp; Technical Design<br>Mario Celis · December 2026</p>

**Decision.** The ~1-minute engagement load is needed to learn an engagement's *applied baseline*, not to react to a *publish*: publishing a template does not change any engagement. So the slow call is used for **baseline discovery** (one load per pre-existing engagement during migration; new engagements get their baseline from the creation event) and for **targeted re-verification** (a weekly 0.1 % sample and repairs of suspect rows), never for every engagement on every publish. A regional projection, kept current by engagement-management events, holds each baseline. "Pending" is computed **at read time** against a replicated version registry, so a publish reaches trusted engagements within seconds with no per-engagement work. The **template-publish fan-out** (Part 2) turns each publish into bounded, durable work for exactly the engagements of that template whose baseline is not trusted.

Diagrams (not counted toward length): `docs/diagrams.md`. Arithmetic: `docs/cost_model.py`. Assumptions are tagged **[A#]** (§6).

## 1. Architecture and data ownership

| Criterion | A. Load every affected engagement on each publish | **B′ (chosen). Projection + registry; slow call only for untrusted baselines** |
|---|---|---|
| Visible after publish | 2.2 h (avg product, region holding 1/3) to 6.7 h (one region) at C=50 per region | Seconds for trusted baselines; "checking" for the rest |
| Downstream load | 3.47 M loads/month ≈ **79 concurrent, forever**: 53 % of 3×C; exceeds C in any region holding > 63 % of engagements | 0.84 M once; then ~4,060/month |

"Stale" means a projection row is **UNVERIFIED** (never loaded) or **SUSPECT** (reconciliation mismatch, revision regression, restore). A publish never makes a trusted row stale.

| Component | Owner | AWS | Region | Why it exists |
|---|---|---|---|---|
| Template store (existing) + outbox: `TemplatePublished` / `Withdrawn` | Template platform | existing DB → EventBridge | home | Immutable versions; the outbox means no publish is lost |
| **Version registry**: key `(templateId, versionId)`, market, parent, hash, `publicationSeq`, withdrawn, `registryRevision` | Template platform | DynamoDB global table | all | Template-only, non-confidential data; read locally |
| Engagement management (existing). Emits `Created`, `DecisionApplied`, `DecisionFailed`, `Loaded` from an outbox, each with the complete resulting template state and `templateStateRevision` **[A2, A3]** | Engagement team | existing → regional EventBridge | in-region | Only it knows the applied version; it also applies decisions (CAS on baseline) |
| **Projection**: per-engagement baseline, trust, epoch, pending decision; per-firm bucket counters | Update Status | SQS → Lambda → DynamoDB | in-region | Makes "pending?" a cheap query; holds no workpaper content |
| **Update Status API**: read-time eligibility; decision intake | Update Status | Lambda | in-region | A publish or withdrawal takes effect on the next read |
| **Publish fan-out planner + worker + work ledger** | Update Status | Lambda; ECS Fargate; DynamoDB | in-region | Bounded, durable slow calls (Part 2) |
| **Summary pipeline** | Update Status + content reviewers | SQS → Lambda → Bedrock | home | One validated summary per version pair and language, reused everywhere |
| **Evidence** | Update Status | S3 Object Lock (compliance mode) | summaries: home; decisions: in-region | Write-once, ≥ 7 years **[A7]** |

**Residency.** Engagement and firm IDs, decisions, logs, metrics dimensions, DLQs, backups (PITR, no cross-region copies) and operator tooling (replay and reconciliation CLIs with region-scoped IAM) stay in US, CA or EU **[A5]**. Only template data crosses regions: registry replication, template events forwarded to regional buses, and per-template baseline counts with no firm IDs. Bedrock prompts contain template diffs only.

**Read path at scale.** Each engagement row stores its baseline. Per-firm counters are keyed by `(template, market, baseline, latest declined target)` and updated in the same `TransactWriteItems`. The dashboard reads one firm's counters (a few hundred items, even for the 40,000-engagement firm) and evaluates eligibility **once per bucket**, not per engagement. Drill-down pages 50 rows from a GSI on `firm#template#baseline`. The registry is cached per API container. It is refreshed every 5 s from an append-only change log keyed by `registryRevision`: a dense revision assigned at home to every publish **and withdrawal**. `publicationSeq` is unchanged by a withdrawal, so it cannot be the watermark. Global tables replicate items unordered, so each cache keeps a **contiguous checkpoint**. An entry that arrives ahead of a gap is applied (per-key revision guard), but the checkpoint waits, so the next fetch re-reads the gap. A gap older than 60 s triggers a full reload (about 5k entries, ~2.5 MB) as backstop. A withdrawal that overtakes its publish is kept as a tombstone. Cache staleness plus global-table lag (about 1 s typically, not guaranteed) can show a new version late, or a withdrawn one for a few seconds. Accepting a withdrawn target is rejected by a strongly consistent decision-time read of the regional registry, and engagement management re-checks the authoritative template store when applying **[A2]**.

## 2. Version lifecycle (`UpdateEligibility`, `DecisionValidator`, `DecisionTransitions`; tested)

Terms: the **creation version** is history only. The **applied baseline** changes only on a *confirmed* `DecisionApplied` (or a load). The **latest eligible** version is the newest live, same-market descendant of the baseline by `publicationSeq`. Ids are opaque and scoped to their product: identity is `(templateId, versionId)`. An **offer** is `(baseline, target, targetContentHash)`. A **pending decision** is the user's intent, not yet applied.

Rules. **Accumulation:** one offer to the latest eligible version, summarised as the net diff baseline→target. **A decline pins that exact offer**: not "stay on v4 forever", and not "never show v5's changes". A later v7 descending from declined v5 is a new offer, flagged as including v5. **Withdrawal:** never a target. If the applied version is withdrawn, there is a banner and no rollback, and the next live version is offered (re-anchored at the nearest live ancestor). **Branches:** one live line per (template, market). If two live same-market lines exist, the result is "unknown" and an alert; the evaluator never guesses.

| Situation | User sees |
|---|---|
| Newest version applied, or no newer compatible version | Up to date |
| v5 published, baseline v4 | "Update available v4→v5" within seconds; deterministic change list at once, AI summary when approved |
| v5, v6, v7 before any decision | One offer v4→v7 "includes v5, v6, v7", net summary |
| Declined v5, later v7 (contains v5) | Offer v4→v7 "includes v5, which you declined on 3 Mar" |
| v5 declined, then v5 withdrawn | Up to date; a later v6 built on v5 is offered and flagged |
| User accepts / declines | "Applying v4→v7 (Ana, 10:02)". Baseline unchanged until `DecisionApplied`; on `DecisionFailed` the offer returns |
| Second user acts while a decision is pending; double click | "Decision in progress by Ana"; a retry with the same request id is a no-op |
| Accept after the baseline moved, or target withdrawn | "This file changed / update withdrawn, refresh". Engagement management's CAS is the final guard |
| Newer publish while deciding | The decision applies to the offer shown; the newer one is offered next |
| Applied version withdrawn | Banner "v5 withdrawn on …; not rolled back"; corrective v6 offered as v5→v6 |
| Baseline unverified, suspect or ambiguous | "Checking for updates" / "status unavailable". Never "up to date" |

Late or duplicate decision events are ignored by `templateStateRevision`; publish events are only triggers, and the registry is re-read.

## 3. Correctness and production evolution

**Delivery.** Producers use transactional outboxes, so delivery is at-least-once and nothing is exactly-once. Every event, `DecisionApplied` included, carries the complete resulting template state (applied version, declined offers), not a delta. The projector keeps the newest revision, so a duplicate or late event cannot roll state back; a late event only settles its own pending request (tested: ACCEPT at revision 10 arriving after DECLINE at revision 11). Freshness is bounded by outbox and replica lag, which is monitored, not guaranteed.

**Template-publish fan-out (Part 2).** `TemplatePublished(templateId, versionId, market, contentHash, publicationSeq)`, with `publicationId = template@version#hash`, is forwarded to each regional bus. The **planner** pages through the projection's sparse *untrusted* index for that template (pages of 500). It enqueues `(engagement, verification epoch)` items and checkpoints a cursor with a compare-and-set after each page. Consequences:

- A crash repeats at most one page, harmlessly.
- A duplicate delivery resumes from the same checkpoint, or does nothing once complete.
- A superseded or withdrawn publication stops its run; items already enqueued stay valid.
- Work is keyed by epoch, not by publication, so N publishes cost one load per untrusted engagement, and a publish only *promotes* a queued backfill item.
- Trusted engagements get no work item.
- Engagements whose template is still unknown cannot be attributed to the publish and stay in backfill.

The **worker** claims items from the DynamoDB ledger with conditional writes:

- Each claim increments a fencing token and takes a permit slot in the same transaction. The lease is 3 min; the call timeout is 90 s with a 30 s margin.
- The worker skips items the projection already trusts (for example after an organic open).
- Retries use bounded backoff with full jitter and respect `Retry-After`.
- Permanent failures, exhausted retries, poison items, *baseline regressions*, and same-revision observations that contradict the stored state go to a replayable DLQ. A same-revision contradiction is a conflict, never a confirmation.
- A crash after the downstream succeeds but before the ack is repeated with the same idempotency key. The downstream returns its cached result, and the projection merge is monotonic. **[A4]**

**Capacity model (per region; C=50 is a per-region assumption [A4]).**

- (1) *Durable permit ownership* ≤ C, enforced by the store unconditionally.
- (2) *Calls started*: only within the lease budget (`now + timeout ≤ lease end − margin`).
- (3) *Permit release follows the evidence.* If the downstream answered (2xx, 4xx, 5xx, 429), termination is confirmed and the permit is freed. After a client timeout, a lost connection, an unexpected error, a crash, or an expired final attempt going DEAD, the outcome is unknown: the permit stays reserved until the request deadline (or lease end) plus quarantine, and that engagement is not retried before then.
- (4) *Actual server-side operations* ≤ C **only if** the downstream rejects requests past their absolute deadline, or never runs longer than T_max ≤ quarantine. A client timeout does not cancel server-side work, and fencing stops stale writes, not in-flight reads. Without that contract, (4) is best-effort and the downstream's own 429 is the real protection. Tests show both cases.
- The ledger is preferred over SQS plus a state table because coalescing by engagement, priority promotion, fencing, permits and progress all need that table anyway. A queue would add a second source of truth for the same item.

**Migration (no maintenance window).**

- **P0:** ship the outboxes and the revision counter dark; the projector runs in shadow, and events are captured *before* any seeding.
- **P1:** enumerate engagements per firm **[A1]**. Seed `UNVERIFIED` rows insert-if-absent, so a seed never overwrites an event-created row. Enqueue `BACKFILL` items with per-firm ranks.
- **P2:** backfill at C per region. The revision guard means an observation taken before a concurrent decision cannot overwrite it. Organic opens verify engagements, which the worker then skips.
- **P3:** enable the UI by firm cohort after shadow comparison against sampled loads shows < 0.1 % mismatch.

The weekly sample and nightly counter recomputation detect silent drift and mark rows SUSPECT. Until verified, an engagement shows "checking"; there is no freshness claim for it.

**Deployment and rollback.** All changes are additive, behind per-feature flags; the existing engagement system is never stopped.

- Turning the UI flag off hides statuses.
- Scaling the worker to zero stops new downstream calls.
- A bad projector release is repaired by replaying the EventBridge archive into rows stamped `projectorVersion`, then re-verifying the affected rows.
- A wrong projection can show a wrong badge but cannot apply a wrong version: engagement management validates every decision.

## 4. Scale, cost and operations

**Arithmetic.** Calendar month = 730 h = 43,800 min.

| Quantity | Value |
|---|---|
| Average engagements per firm | 800,000 / 4,000 = **200**, 5× the median of 40 |
| Largest firm | 5 % of all engagements |
| Average engagements per product | 800,000 / 40 = **20,000** |
| Publishes | 40 × 52/12 = **173/month** (160 per 4-week month) |
| Approach A | 173 × 20,000 = 3.47 M loads ÷ 43,800 min = **79 concurrent** |
| B′ backfill | 840 k loads (5 % retries): **11.7 days** if all in one region at C=50, 3.9 days split evenly |
| Fairness | Every firm of ≤ 40 engagements verified within 40 × 4,000 / 50 = **53 h** (upper bound) |
| Summaries | 173 × 10 live baselines × 1 language **[A6]** = **1,733 pairs/month**, at $0.149 each (18k in / 2k out Sonnet, 50k / 3k Haiku checks) |

**Costs.** USD, us-east-1 list prices retrieved 2026-12-16/17, labelled OFFICIAL / AWS-DOC / EST in the script; CA/EU at +10 % (EST). *u* is the engagement team's unpriced cost per load.

| Bucket | Amount |
|---|---|
| **1. One-time migration** | **$164** AWS (DynamoDB writes $11, extra Fargate during backfill $21, launch summaries for 800 live pairs $131) + 840,000·*u*; golden-set labelling 50 h ≈ $3.75k |
| **2. Steady state / month** | **$579** AWS: Bedrock $284 + evaluation $60, Fargate $58, CloudWatch $57, DynamoDB $35, Lambda $23, API Gateway $22 (EST), events and queues $17, KMS $10, S3 $9, archive and orchestration $4. Plus 4,060·*u*. Year-7 evidence retention adds about $6 (294 GB, Standard) |
| **3. Pessimistic / month** | **$11,559** AWS: 4× baselines, 2 languages, 5× diff (generator and verifier), 2× decisions, VPC endpoints. Inference is about 96 % |
| **4. Labour and unpriced** | Reviewer time: 26 h ≈ **$1,950/month** base (30 % of publishes high-risk × 3 pairs × 10 min × $75/h, EST). Any further high-risk pair is either approved at about $12.50 per pair or keeps showing the deterministic fallback; a HIGH-materiality AI summary is never shown unreviewed. $52k/month if every pair in 2 languages is reviewed. *u*: at $0.002 / $0.01 / $0.05, A = $6.9k / $35k / $173k per month vs B′ = $8 / $41 / $203. Replay ≈ $10 per 30-day replay. Existing VPC/NAT |

**Budget condition.** X is not given, so the conclusion is conditional: AWS run cost fits iff **X > $579 + 4,060·u**, or **X > $2,529 + 4,060·u** if reviewer labour counts toward X. The pessimistic case needs X > $11,559 + …. The levers are capping eager summaries per publish (generate lazily for rare baselines), reusing approved claims across pairs, and translating validated claims instead of regenerating them. The read model's 4 RRU per view is conservative: the derived figure is 2.7, from bucket counts, item sizes and eventually consistent reads (in the script).

| SLO (steady state, verified engagements) | Target | Signal |
|---|---|---|
| Publish → visible | p99 ≤ 10 s | synthetic canary per region; outbox, replica and cache lag |
| Summary readiness | fallback at visibility; AI p95 ≤ 10 min; high-risk after review ≤ 1 business day | pairs pending; validation and fallback rates |
| Fan-out | planner completes ≤ 5 min; oldest `PUBLISH_REPAIR` ≤ 30 min; DLQ growth 0 | checkpoints, backlog by priority, oldest age |
| Downstream | permits ≤ C (hard); 429 < 1 % | permits in use, calls not started for deadline, call p99 |
| Recovery | expired lease reclaimed ≤ lease + quarantine + 1 poll | reclaims, fencing rejections |
| Consistency, audit, cost | drift < 0.1 %; 100 % of decisions linked to a verified bundle ≤ 5 min; < 80 % of X | weekly sample, daily evidence audit, Budgets |

During migration, freshness SLOs exclude unverified engagements; we publish percent verified per region instead.

## 5. Human-readable summaries and AI evaluation

**Identity.** A summary is keyed by `template, market, base hash, target hash, language, prompt version, model id, policy version`. This key is the **cache** key across all engagements and regions. A change to the prompt, model or policy creates new keys for *future* displays only: shown summaries are never mutated, and their evidence remains verifiable. Version ids are display labels only.

**Pipeline** (demonstrated, without Bedrock, by `SummaryValidator`, `EvidenceVerifier` and `src/test/resources/summary`):

- **1.** Canonical JSON and content hashes.
- **2.** The existing diff tool → change records with **stable ids**, `sha(op, path, before, after)`, and a diff hash.
- **3.** Deterministic, versioned classification of category and materiality, owned by the content team.
- **4.** Bedrock tool-use producing JSON claims, each citing change ids.
- **5.** **Deterministic gates:** diff integrity and stable ids; every citation resolves; every HIGH/MEDIUM change is covered; claim materiality matches what it cites; numbers (5 % ↔ 0.05) and identifiers (P-14) in the text appear in the cited changes; no advice or claims about client data; the low-change count matches.
- **6.** **Semantic gate:** a per-claim entailment check, plus a content-reviewer approval for anything citing HIGH changes.
- **7.** On failure, retry once, then the **deterministic fallback** (the classified change list, also shown during generation).

The fixtures show a valid summary, an invalid one (7 checks fail), and a *plausible-but-wrong* one ("raises … from 5 % to 4.5 %, listed entities only") that **passes every deterministic check**. That is why identifier, path and number checks do not prevent hallucination, and why step 6 exists. Temperature 0 is not reproducibility: outputs are stored, not regenerated.

**Defending March in November.** The write-once *summary bundle* (home region) stores:

- the key, diff-tool version, normalized diff and `diffHash`;
- `summaryHash` and the raw-response hash;
- the validator version and every check result;
- semantic verdicts and the reviewer role;
- timestamps.

The in-region *decision record* stores the user, engagement, offer key, `summaryHash` as displayed, timestamps and the engagement-management acknowledgement. The reviewer re-extracts the diff from the two immutable template versions. `EvidenceVerifier` then recomputes the diff, summary and raw-response hashes, fails if any cited change is missing, and traces each sentence to its change records. It proves integrity, not semantic adequacy, which rests on the stored entailment and reviewer verdicts. No model re-run is needed. **Evaluation:** a ~100-pair expert golden set gates prompt and model changes: 0 unsupported claims, ≥ 95 % HIGH recall, ≥ 90 % category accuracy. Production fallback and reviewer-rejection rates are reviewed weekly.

## 6. Tradeoffs, assumptions and exclusions

**Requirement I would challenge: "within seconds".** It holds for the pending *indicator* on verified engagements. A trustworthy *summary* needs minutes; high-risk content needs human review (hours); unverified engagements need a load first.

**Riskiest decision:** trusting the event-maintained baseline. Any path that changes the applied version without an event (support tooling, restore, legacy code) produces a wrong "up to date". Mitigations: the revision counter, organic-load observations, the weekly sample, dead-lettering baseline regressions for an operator, and engagement management's CAS on every decision.

**Assumptions.**

- **A1** Engagement IDs per firm can be listed without loading.
- **A2** A load reveals the *applied* version and recorded declines. Engagement management emits full-state decision results and re-checks withdrawal against the template store on apply.
- **A3** Engagement management can add an outbox and `templateStateRevision`.
- **A4** C = 50 concurrent loads **per region**. The downstream honours idempotency keys (24 h), request deadlines, and a T_max ≤ the permit quarantine.
- **A5** Regions are US, CA and EU. Template data may be processed in the home region.
- **A6** 50k users × 20 views per workday. 2 decisions and 10 opens per engagement per month. 10 live baselines per publish. English only.
- **A7** Retention ≥ 7 years.
- **A8** Versions are immutable and identified by `(templateId, versionId)`, with `publicationSeq` and `parent`. One live line per market.

**Excluded:** applying content and conflicts with engagement-local edits; per-engagement summaries; cross-market migration; choosing an intermediate version; a "never offer again" decline; notifications; the production DynamoDB adapter (the contract plus a tested JDBC reference only); a dynamic permit kill switch.
