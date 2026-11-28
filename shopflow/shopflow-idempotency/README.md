# shopflow-idempotency — exactly-once effect via idempotency keys

The pattern behind **Stripe's `Idempotency-Key` header** and the dedupe the ShopFlow services rely on — the
order-placement idempotency of Walk 45 and the per-operation payment keys of Walk 161, isolated as one small,
testable library. It turns an **at-least-once, retryable** request into one whose **side effect happens at
most once**. Pure Java, fully unit-tested.

> Plain library like `shopflow-outbox` — never boots.

---

## The problem
A client sends "charge ₹500". The response is lost to a timeout. The client retries. Without a guard, the
customer is charged twice. The fix: the client attaches a unique **idempotency key**; the server runs the
operation once per key and **replays the stored result** for any retry of that key.

```
POST /charge  Idempotency-Key: abc   → run, cache result, return
POST /charge  Idempotency-Key: abc   → (retry) return the CACHED result, do NOT charge again
```

## The three states of a key
```
          new / expired ──▶ run operation ──▶ DONE (cache result)
                                 │
          in-progress ◀──────────┘   another request with the same key, still running → REJECT (409)
          done ─────────────────────▶ replay the cached result (no re-run)
```
- **New** (or expired) → run the operation and cache the result.
- **In-progress** → a concurrent duplicate is still running → reject (`ConflictException`, Stripe's 409) so
  the side effect can't run twice.
- **Done** → return the cached result **without** re-running.

## Two subtleties that bite in interviews
- **Key reuse guard.** A key is a promise "this is the same request". Reusing one key for a *different*
  request (different fingerprint) is a client bug → `MismatchException`. This is exactly why Walk 161 scoped
  keys **per operation** (`orderRef:authorize` vs `orderRef:capture`) — Stripe rejects one key reused across
  endpoints.
- **Failure releases the key.** If the operation throws, the key is cleared so a genuine retry can run — a key
  stuck forever on a transient failure would wedge the client out. (A real system may instead cache the error;
  the choice is a policy.)
- **TTL.** Keys expire (Stripe keeps them ~24h) so memory is bounded and keys are eventually reusable.

## Use it
```java
var store = new IdempotencyStore<ChargeResult>(Duration.ofHours(24).toMillis(), System::currentTimeMillis);
ChargeResult r = store.execute(idempotencyKey, requestFingerprint, () -> gateway.charge(amount));
// first call charges; any retry of the same key returns the same ChargeResult without charging again
```

## Where it fits in shopflow
It's the exactly-once-**effect** layer that complements Kafka's exactly-once-*delivery* story: Kafka is
at-least-once, the transactional outbox (`shopflow-wal`/`shopflow-outbox`) gets the event out reliably, and
*this* stops a redelivery from doing the side effect twice — the `PaymentGateway` idempotency contract and the
`notification-service` idempotent consumer are this pattern in the real services. It also pairs with
`shopflow-ratelimit` (both are per-key request guards) and underpins the payment-ledger design in
interview-notes 14. See comprehension 03 (idempotency) and topic 10 (Kafka exactly-once).

## Tests
`IdempotencyStoreTest`: first call runs and a retry replays without re-running (side effect exactly once); a
concurrent duplicate while in-progress is rejected (`ConflictException`, exercised via a reentrant call); a
failed operation releases the key so a retry can run; reusing a key with a different fingerprint throws
`MismatchException` (same fingerprint replays); an expired key runs again; `peek` returns a cached result or
empty; bad args rejected. Mirrored by a standalone JDK-17 harness.
