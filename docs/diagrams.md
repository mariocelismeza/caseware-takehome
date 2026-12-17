# Diagrams

Two supporting diagrams for the design document. They are not counted toward its four pages. Select an image to open the full-resolution SVG.

## 1. System context, event flow and AWS boundaries

[![System context: home region with shared template services above one residency region; the region has three lanes (read and decision path, events and projection, publish fan-out) over the existing engagement system. Dashed arrows are the only flows that cross a residency boundary.](architecture-diagram.svg)](architecture-diagram.svg)

**How to read it**

* **Home region (top).** Shared template services. It holds template data only, never firm-specific data.
* **Residency region (bottom).** Deployed identically in US, CA and EU. Firm IDs, decisions, logs, queues and backups stay in the region. It has three lanes:
  * the read and decision path;
  * events and projection;
  * the bounded publish fan-out.

  The existing engagement-management system sits underneath all three.
* **Dashed arrows** are the only flows that cross a residency boundary:
  * template events;
  * replication of template metadata;
  * aggregate baseline counts with no firm IDs.
* **① Engagement events.** `Created`, `DecisionApplied`, `DecisionFailed` and `Loaded` each carry the complete resulting template state and its `templateStateRevision`.

## 2. Work item lifecycle: leases, permits, retries and recovery

[![State machine of a fan-out work item: PENDING, LEASED, COMPLETED and DEAD, with the main path from enqueue to completion and separate retry, dead-letter and replay paths labelled T1 to T13.](worker-lifecycle.svg)](worker-lifecycle.svg)

The four states are the persisted `WorkModel.Status` values. The guarantees panel under the diagram states which guarantees hold and under which conditions. The bound on actual server-side operations depends on the downstream honouring request deadlines (assumption A4).

**Transition table**

| # | From → to | Condition and effect |
|---|---|---|
| T1 | start → PENDING | The planner or seeder enqueues `(engagement, epoch)`. For an epoch already queued it is a no-op or a priority promotion. |
| T2 | PENDING → LEASED | `tryClaim` in one transaction: item CAS, `fencingToken++`, `attempts++`, and 1 of C permits, held for the lease plus quarantine. |
| T3 | LEASED → COMPLETED | Already verified by an organic open; completed without a downstream call. |
| T4 | LEASED → PENDING | Lease budget too short to start: `now + 90 s timeout > lease end − 30 s margin`. No call is made. |
| T5 | LEASED → COMPLETED | Downstream OK, monotonic merge into the projection. Completes only if owner and `fencingToken` still match. |
| T6 | LEASED → PENDING | A newer epoch was requested meanwhile: completion re-queues the item, and the next attempt uses a new idempotency key. |
| T7 | LEASED → PENDING | Transient failure; retry after bounded exponential backoff. If the downstream answered (5xx / 429), the permit is freed at once. On a timeout or lost connection, the permit is held to deadline + quarantine. |
| T8 | LEASED → DEAD | Permanent failure, retries exhausted, baseline regression (older revision), or a same-revision conflict (`UNRESOLVED_BASELINE`). |
| T9 | LEASED → LEASED | Lease expired (crash or hang): re-claimed with `fencingToken++` once a permit is free. |
| T10 | LEASED → DEAD | Lease expired on the final attempt (poison item); the permit stays quarantined. |
| T11 | COMPLETED → PENDING | A newer epoch is requested because the row became SUSPECT. |
| T12 | DEAD → PENDING | Operator replay; attempts are reset. |
| T13 | COMPLETED → end | Done until a newer epoch arrives (T11). |

A crash after the downstream succeeded but before `complete()` is retried with the same idempotency key. The downstream returns its cached result and the merge is monotonic, so there is no duplicate effect. A stale worker's `complete`, `retryLater` or `deadLetter` returns `LEASE_LOST` and leaves the permit untouched.

## Source files

| Diagram | Rendered | Editable (draw.io) | Text (Mermaid) |
|---|---|---|---|
| System context | [`architecture-diagram.svg`](architecture-diagram.svg) | [`architecture-diagram.drawio`](architecture-diagram.drawio) | [`architecture-diagram.mmd`](architecture-diagram.mmd) |
| Work item lifecycle | [`worker-lifecycle.svg`](worker-lifecycle.svg) | [`worker-lifecycle.drawio`](worker-lifecycle.drawio) | [`worker-lifecycle.mmd`](worker-lifecycle.mmd) |

* **SVG and `.drawio`.** Both share one hand-placed layout. The SVGs are self-contained: no external fonts, images or scripts, and a white background so they stay readable in GitHub's dark mode.
* **`.mmd`.** Lists the same components, relationships, states and transitions as text, for review and diffing. Mermaid's automatic layout renders it less legibly than the SVGs.
