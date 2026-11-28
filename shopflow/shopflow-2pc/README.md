# shopflow-2pc — two-phase commit (and why ShopFlow uses a saga instead)

The classic **atomic commit** protocol that makes several nodes agree to commit one distributed transaction
all-or-nothing — and the direct counterpart to the Kafka **saga** the services actually run
(order → inventory → payment). Knowing *why* ShopFlow chose a saga over 2PC is a staple backend-interview
answer; this module makes 2PC runnable so the comparison is concrete. Pure Java, fully unit-tested.

> Plain library like `shopflow-outbox` — never boots.

---

## The two phases
```
coordinator        p1        p2        p3
    │──prepare────▶│         │         │      PHASE 1: everyone does the work, makes it
    │◀────YES──────│──YES────│──YES────│              durable, and votes YES / NO
    │──commit─────▶│ commit  │ commit  │      PHASE 2: commit iff ALL voted YES, else abort
```
1. **Prepare / vote.** Each participant persists its change and votes **YES** ("I can commit and will honour
   your decision — I'm now *prepared*") or **NO**. A YES-voter has given up the right to decide for itself.
2. **Global decision.** All YES → the coordinator tells everyone **commit**; any NO (or timeout) → **abort**.
   One unanimous outcome applied everywhere = atomicity across nodes.

## The blocking problem (2PC's fatal flaw)
If the coordinator crashes **after** participants voted YES but **before** sending the decision, every
prepared participant is **in-doubt**: it can't commit (someone might have voted NO) and can't abort (everyone
might have voted YES), so it **blocks — holding its locks —** until the coordinator recovers. That's why 2PC
is a *blocking* protocol and why it's avoided across service boundaries.

```
prepare ─▶ all vote YES ─▶ ✗ coordinator dies ─▶ participants stuck PREPARED, locks held, indefinitely
```
3PC adds a pre-commit phase to dodge this (but needs reliable timeouts — mostly theoretical); real systems use
coordinator recovery logs + manual "heuristic" resolution (which can break atomicity).

## 2PC vs Saga — the ShopFlow decision
| | 2PC (`shopflow-2pc`) | Saga (order → inventory → payment, in the services) |
|---|---|---|
| Atomicity | true all-or-nothing | eventual, via **compensations** (refund, release stock) |
| Isolation | yes (locks held to commit) | **no** — intermediate states are visible |
| Availability | coordinator is a blocking SPOF | each step commits locally; no global lock |
| Failure handling | in-doubt blocking, manual recovery | compensate backwards; needs idempotency + retries |
| Fits | short txns, one trust domain, few nodes | long-running, cross-service, microservices |

ShopFlow is microservices with their own databases, so a cross-service 2PC would mean one service holding a
DB lock while waiting on another — the blocking problem in production. The saga gives that up: each service
commits its own step and publishes an event; a failure later triggers a **compensating** action
(`OrderRefundPending` → refund; release reserved stock). The price is lost isolation (you can observe a
half-done order) and the work of writing + testing every compensation — which is exactly what
`notification-service`'s idempotent consumer and the order state machine exist to handle.

## Use it
```java
var tpc = new TwoPhaseCommit();
Decision d = tpc.execute("txn-42", List.of(inventoryNode, paymentNode));   // prepare-all then commit/abort
// or drive the phases yourself (to reason about coordinator failure between them):
boolean allYes = tpc.prepare("txn-42", participants);
tpc.decide("txn-42", participants, allYes ? Decision.COMMITTED : Decision.ABORTED);
```

## Where it fits in shopflow
It's the road **not** taken — and interviewers love "why not 2PC?". The services use the transactional outbox
(`shopflow-outbox` / `shopflow-wal`) + Kafka + a saga precisely to avoid distributed locking; this module is
the baseline those choices are measured against. Read with comprehension 02 (saga) and 25 (correctness
models), and `shopflow-mvcc`/`shopflow-2pl` for the single-node transaction story.

## Tests
`TwoPhaseCommitTest`: all-YES commits every participant; any-NO aborts everyone (including those that had
prepared); the **blocking problem** — after phase 1 the participants sit PREPARED/in-doubt until a decision
arrives, then `decide` resolves them (recovery); null args rejected. Mirrored by a standalone JDK-17 harness.
