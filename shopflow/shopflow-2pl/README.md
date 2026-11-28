# shopflow-2pl — two-phase locking, the pessimistic foil to MVCC

A transaction lock manager implementing **two-phase locking** with shared/exclusive locks and **wait-for-graph
deadlock detection**. It's the *pessimistic* concurrency-control scheme — the counterpart to
[`shopflow-mvcc`](../shopflow-mvcc/README.md)'s *optimistic* snapshot isolation. Together they're the two ways
a database keeps concurrent transactions correct. Pure Java, fully unit-tested.

> Plain library like `shopflow-outbox` — never boots.
> Not the same as [`shopflow-lock`](../shopflow-lock/README.md): that's a *distributed* mutex across services
> (Redlock, fencing tokens). This is *transaction-local* row locking inside one store.

---

## Shared / exclusive locks
A read takes a **SHARED** lock, a write an **EXCLUSIVE** one. Many readers share; a writer is alone:

```
           held S   held X
  want S     ✓        ✗          S/S is the only compatible pair
  want X     ✗        ✗
```

A transaction that already holds S can **upgrade** to X — but only if it's the sole holder (another reader
blocks the upgrade).

## Why "two-phase" → serializable
Each transaction has a **growing** phase (acquire locks only) then a **shrinking** phase (release only).
Because every lock is taken before any is released, the instant a transaction holds all its locks (its *lock
point*) fixes an equivalent serial order — so 2PL schedules are **conflict-serializable**. This models
**strong-strict (rigorous) 2PL**: locks are held until commit/abort (`release`), which also prevents cascading
rollbacks — the variant real databases use.

## The price of pessimism: deadlock
2PL doesn't prevent deadlock: T1 holds A and wants B while T2 holds B and wants A. The manager records a
**wait-for graph** (edge `T→U` when T blocks behind a lock U holds) and detects deadlock as a **cycle**; the
fix is to abort a victim.

```
T1: X(a) ✓   X(b) BLOCKED ─┐ waits-for
T2: X(b) ✓   X(a) BLOCKED ─┘ T1→T2 and T2→T1  = cycle = deadlock -> abort one
```

## Optimistic (MVCC/SI) vs pessimistic (2PL) — the interview answer
| | 2PL (`shopflow-2pl`) | Snapshot isolation (`shopflow-mvcc`) |
|---|---|---|
| Strategy | lock **before** touch (pessimistic) | run freely, check at commit (optimistic) |
| Reads | S-lock → block writers | never block (read a snapshot) |
| Correctness | conflict-**serializable** | not serializable (**write skew**) |
| Failure mode | **deadlock** (abort a victim) | commit **abort** / lost-update guard |
| Best when | high contention (conflicts likely) | read-heavy, low contention |

The sharpest demonstration: the exact doctors interleaving that **silently write-skews under SI** (both go
off-call) turns into a **detectable deadlock under 2PL** — so 2PL is *forced* to serialize it (abort one, let
the other finish) and the invariant holds. `LockManagerTest` runs both halves of that story.

## Use it
```java
var lm = new LockManager<Integer, String>();     // <txnId, rowKey>
if (lm.lock(txn, "acct:42", Mode.SHARED) == Result.GRANTED) { /* read */ }
if (lm.lock(txn, "acct:42", Mode.EXCLUSIVE) == Result.BLOCKED) { /* wait or abort */ }
if (lm.deadlock()) { lm.release(lm.deadlockVictim().get()); }   // break a cycle
lm.release(txn);                                  // commit/abort releases all locks (strong-strict)
```

## Where it fits in shopflow
It's the internal machinery of the isolation level the services run at. The ledger's `@Version` is optimistic
(MVCC-flavoured); set a Postgres transaction to `SERIALIZABLE` or take `SELECT … FOR UPDATE` and you're in
2PL territory — a row lock held to commit, with deadlocks the DB resolves by aborting a victim (the
`deadlock detected` error you've seen). Read with `shopflow-mvcc` (the optimistic alternative) and
comprehension 28 (concurrency control) / 32 (distributed locks & fencing — the *other* kind of lock).

## Tests
`LockManagerTest`: S/S compatible but S/X and X/X conflict; S→X upgrade only when sole holder; releasing a
holder unblocks the waiter; a wait-for **cycle is detected** and clears when the victim is released; the SI
write-skew interleaving **deadlocks under 2PL** (serializable); null args rejected. Mirrored by a standalone
JDK-17 harness.
