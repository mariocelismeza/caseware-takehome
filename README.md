# Caseware take-home: pending template updates

| Deliverable | Where |
|---|---|
| Design document (4 pages) | [`docs/architecture.md`](docs/architecture.md), rendered as [`docs/architecture.pdf`](docs/architecture.pdf) |
| Diagrams | [`docs/diagrams.md`](docs/diagrams.md) (Mermaid sources in `docs/*.mmd`) |
| Part 2 code: template-publish fan-out worker | `src/main/java/com/caseware/updates/fanout` |
| Cost arithmetic | [`docs/cost_model.py`](docs/cost_model.py) (`python3 docs/cost_model.py`) |
| AI-assisted engineering approach | [`docs/ai-usage.md`](docs/ai-usage.md) |

## What Part 2 implements

A publish of template T reaches each region as `TemplatePublished(templateId, versionId, market, contentHash, publicationSeq)`.

* **`PublishFanOutPlanner`** pages through the projection's index of engagements of T whose baseline is *not trusted* (unverified or suspect). It enqueues one durable work item per engagement and checkpoints its cursor after every page. Engagements with a trusted baseline need no slow work: "pending" for them is computed at read time.
* **`FanOutWorker`** claims items from the **`WorkStore`** ledger. It makes the ~60 s downstream call within a bounded budget, merges the result monotonically into the projection, and completes conditionally on its lease.
* **`com.caseware.updates.lifecycle`** holds the version and decision rules as pure functions: eligibility, decline, withdrawal, branches, intent vs confirmed application.
* **`com.caseware.updates.summary`** is an executable demo of summary validation, fallback and evidence, run on JSON fixtures.

Why this satisfies "template-publish fan-out" without loading every engagement: the publish → enumerate → enqueue → bounded slow call → visible status path is implemented and tested end to end (`PublishFanOutTest.publishToVisibleEndToEnd`). It loads exactly the engagements that cannot be evaluated without a load. Loading the others would cost 3.47 M one-minute loads a month and add no information.

## Worker tradeoffs

| Concern | Choice | Limit |
|---|---|---|
| Ownership | Durable lease + **fencing token**; every mutation is conditional on `(owner, token)` | Needs a store with conditional writes (DynamoDB in production) |
| Capacity, per region | Store-enforced **permit slots** (≤ C), taken in the claim transaction. No call starts unless `now + timeout ≤ lease end − margin`. Each request carries an absolute deadline. A permit is freed at once only when termination is **confirmed** (the downstream answered). After an **unknown outcome** (timeout, lost connection, crash, final-attempt expiry) it stays reserved until deadline or lease end plus quarantine | *Actual* server-side operations ≤ C only if the downstream honours the deadline or T_max ≤ quarantine (contract in `Downstream.java`). Otherwise permits bound ownership and calls started, not work still running on the server (`withoutQuarantineStalledCallCanOverlap`) |
| Crash after success, before ack | Stable idempotency key per (engagement, epoch); the downstream caches by key; monotonic merge | At-least-once. Without downstream caching a crash costs one extra load, not a duplicate business effect |
| Publish semantics | Work identity is the *verification epoch*, not the publication. N publishes cost one load per untrusted engagement; a publish only **promotes** a queued backfill item | Engagements whose template is unknown cannot be targeted by a publish; they stay in backfill |
| Planner restarts | CAS checkpoint per page. A crash repeats ≤ 1 page (idempotent). A duplicate delivery resumes; a superseded or withdrawn publication stops | Production: Lambda re-driven by its SQS message until COMPLETED |
| Retries / DLQ | Bounded exponential backoff, full jitter, `Retry-After` floor. Lease expiries count as attempts. Permanent errors, exhausted retries, poison items and **baseline regressions** go to DEAD; operator replay | Replay is manual |
| Wasted capacity | Items already verified by an organic open are completed without a call | Depends on `Loaded` events from engagement management |
| Ledger vs SQS | One DynamoDB table holds items, leases, permits and checkpoints | SQS plus a state table could do it too, but the table is needed anyway for coalescing, promotion, fencing and progress, and a queue would be a second source of truth. Idle polling: 4 shards every 2 s ≈ 7.9 M RRU/month ≈ $1 |

**Four things that are easy to conflate:**

* *At-least-once delivery*: an item can be processed twice.
* *Idempotent business effects*: processing twice changes nothing more than once.
* *Successful downstream execution*: the load happened.
* *Durable completion*: `complete()` committed with a matching token.

The last two can disagree. That is the window tested by `crashAfterDownstreamSuccessBeforeAck`.

**DynamoDB mapping (production adapter, not built).**

* `tryClaim` = `TransactWriteItems`:
  * update `PERMIT#n` with `attribute_not_exists(holder) OR expiresAt <= :now`;
  * update `ITEM#e` with `rowVersion = :seen`, `fencingToken + 1`.
* `complete`, `retryLater` and `deadLetter` use the same transaction shape, conditioned on `leaseOwner = :me AND fencingToken = :t`. They either release the permit (`holder = :item AND fencingToken = :t`) or, for an unknown outcome, extend its `expiresAt` to deadline + quarantine.
* Due items come from a sparse GSI; the claim's own condition decides ownership.
* `JdbcWorkStore` implements the same contract on SQL and runs the shared contract tests.

## Build and test

Requires JDK 21 and Maven 3.9. Every coordinate was checked against Maven Central's metadata on 2026-12-17:
* plugins: clean 3.2.0, resources 3.3.0, compiler 3.10.1, **surefire 3.5.2**, jar 3.3.0;
* test-only dependencies: JUnit 5.10.1, H2 2.2.220, Jackson 2.14.0.

```bash
mvn test                           # 119 tests
mvn -U -Dmaven.repo.local=/tmp/caseware-clean-m2 clean verify   # clean build from Maven Central
scripts/mutation-smoke.sh          # 21 guard-removing mutations; each must fail with assertion failures
python3 docs/cost_model.py         # every number in docs/architecture.md section 4
scripts/build-pdf.sh               # re-renders docs/architecture.pdf and prints its page count
```

| Test class | Tests | Covers |
|---|---|---|
| `FanOutWorkerTest` | 18 | Success, duplicates, races, retry/backoff, DLQ/replay, lease expiry, both crash windows, stale worker, stale epoch, concurrency |
| `CapacityAndDeadlineTest` | 13 | Stall before call, deadline in request, overlap without quarantine, no overlap with it, crashed permit, client timeout holds the permit, confirmed termination frees it, uncertain final attempt, skip-if-verified, epoch trust, same-revision conflict (projection, worker, and conflict after an in-flight trust restore) |
| `StoreAdapterTests` | 33 | 16 contract tests × {in-memory, **H2 via separate connections**} + crash-and-restart |
| `PublishFanOutTest` | 10 | Publish → visible end to end, targeting, pagination, duplicate delivery, crash mid-enumeration, shared checkpoint, superseded, withdrawn, regression to DLQ, pre-migration decline respected |
| `VersionLifecycleTest` | 25 | Accumulation, decline pinning, v5 → v7, withdrawals, forks, branches, opaque ids, two products sharing version ids, withdrawal reaching an incremental cache, withdrawal before publish, out-of-order replication and reload backstop, decision checks |
| `DecisionLifecycleTest` | 10 | Intent vs confirmed application, failure, concurrent users, late/duplicate events, **out-of-order ACCEPT/DECLINE** |
| `SummaryEvidenceTest` | 10 | Valid / invalid / plausible-but-wrong summaries, diff integrity, fallback, March → November verification, tampered raw response, missing cited change, cache identity |

Tests use a fake clock, never wait for the real 60 s call, and use real threads only for the concurrency tests.

**What was actually run (2026-12-17).**

* **Clean build from Maven Central, run by the candidate on his Mac.** The candidate ran it and supplied a screenshot of the console. The figures below come from that screenshot and from the Surefire reports the run left in `target/`.
  * Result: `BUILD SUCCESS`, finished 2026-12-17T15:23:14-05:00, total time 4.736 s. `target/template-update-fanout-0.1.0.jar` was built.
  * Tests: 119 run, 0 failures, 0 errors, 0 skipped, summed over the 10 Surefire reports. Per class: 18 / 13 / 33 / 10 / 25 / 10 / 10, matching the table above.
  * Environment (from the reports): OpenJDK 21.0.13.1 (Homebrew build), macOS 26.6.2, aarch64.
  * Empty local repository: `maven.repo.local` pointed to a freshly created temporary directory, and the console shows plugins and dependencies being downloaded from `repo.maven.apache.org`.
  * No Surefire override: the reports use Surefire 3's format and record no `surefire.version` property (a run with `-Dsurefire.version=2.22.3` records one), so the pinned 3.5.2 was used.
  * The code built was identical to this package: every Java source, test resource, `pom.xml`, doc and script matched by SHA-256 at the time of the run. Only `README.md` and `docs/ai-usage.md` were edited afterwards (documentation only).
  * **Not captured:** the exact command line and the Maven version. The run reached at least the `package` phase, since the jar was built.
* **Maven, offline mirror (Claude's sandbox, separate from the run above).** The sandbox cannot reach Maven Central. `mvn -s <ubuntu-mirror-settings> -Dsurefire.version=2.22.3 test`, using Ubuntu's packaged Maven repository, passed: 119 tests, 5 consecutive runs. 2.22.3 is a Debian-patched Surefire, **not** a Maven Central release, so it is used only through that override. v1.0 and v1.1 relied on it without saying so.
* **No Maven at all.** `javac -Xlint:all -Werror --release 21` compiled all main sources with no warnings. `java -jar junit-platform-console-standalone-1.9.1.jar execute --scan-classpath` then ran the tests: 119 found, 119 passed.
* **Mutations.** `scripts/mutation-smoke.sh -s <ubuntu-mirror-settings> -Dsurefire.version=2.22.3` passed the unmutated baseline (119 tests) and killed all 21 mutations by assertion failures.
  * It was also run with an empty offline repository. It correctly stopped with `BASELINE FAILED`, exit 2, and counted no mutation as killed.
  * It needs bash 3.2+, perl 5, JDK 21 and Maven on PATH, and it avoids GNU-only `sed`. It has run on Linux only; macOS has not been tried.
* **Docs.** The diagrams parse with mermaid 11. `scripts/build-pdf.sh` produces 4 pages; it needs pandoc, wkhtmltopdf, poppler and Python with pypdf + reportlab.

## Implemented vs designed only

| Implemented and tested | Designed only |
|---|---|
| Planner, worker, backoff, store contract with in-memory + JDBC adapters, confirmed/unknown outcome permit rules | DynamoDB adapter, Lambda/ECS wiring, IaC |
| Projection merge and trust/epoch rules (in-memory) | Projector Lambda, counters, Update Status API |
| Eligibility, decline, withdrawal, fork and decision rules; `(templateId, versionId)` registry with `registryRevision`; full-state decision events | UI, registry replication wiring |
| Summary validation, fallback, evidence verification (fixtures) | Bedrock calls, entailment judge, reviewer workflow, golden-set harness |

## Limitations

* No exactly-once external effects. A strict bound on actual concurrent loads depends on the downstream contract.
* Cost figures are list-price estimates with stated assumptions: about $579/month AWS in the base case, plus $1,950/month reviewer labour if counted. The engagement team's per-load cost *u* is a variable, and X is unknown.
* "Within seconds" applies to engagements whose baseline is verified. Others show "checking".
