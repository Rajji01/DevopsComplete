# D23 · Combined balance went negative — but every withdrawal checked it first

> Skill: write-skew debugging (snapshot isolation is not serializable). Related mechanism: [`../comprehension/28-concurrency-control-locks-jpa-db/`](../comprehension/28-concurrency-control-locks-jpa-db/), [`../comprehension/25-correctness-model-capstone/`](../comprehension/25-correctness-model-capstone/); primitives [`../../shopflow/shopflow-mvcc/README.md`](../../shopflow/shopflow-mvcc/README.md) (the anomaly) and [`../../shopflow/shopflow-2pl/README.md`](../../shopflow/shopflow-2pl/README.md) (the fix).

---

## Page (symptom)

A customer has two funding sources — a **wallet** and **store-credit** — and the rule is "**combined balance must stay ≥ 0**" (either one may go negative as long as the other covers it). Every purchase does the right thing: it reads both balances, checks `wallet + credit - amount >= 0`, and only then debits **one** source.

In production, a few accounts end up with **combined balance negative** — money spent that shouldn't have been. The application log shows, for each offending purchase, that the guard **passed** (`combined >= 0` was true when it checked). Each transaction, read in isolation, obeyed the rule. It only happens when a customer fires **two purchases at almost the same instant**, and the database is at its default isolation level (**Read Committed / snapshot**, not serializable). It never reproduces with a single request, and each transaction "looks correct" in the code review.

**Before details: each transaction individually checked the invariant and passed, yet the invariant is violated. What property of the isolation level allows this, and why can't a per-transaction check catch it?**

---

## What you can see (signals)

<details>
<summary>Signals available</summary>

- Each offending purchase logs: read `wallet=100, credit=100` → check `100+100-150 = 50 >= 0` ✓ → debit wallet by 150 → `wallet=-50`. In isolation, correct.
- The violations are always **pairs** fired within milliseconds: purchase P1 debits **wallet**, purchase P2 debits **store-credit**, for the **same customer**.
- DB isolation is the default (Postgres **Read Committed**; the app also runs with MVCC **snapshot** reads). No `deadlock detected`, **no error at all** — both transactions commit successfully.
- The two transactions write **different rows** (P1 → the wallet row, P2 → the credit row). They both **read** both rows.
- Adding `@Version` to each balance row did **not** fix it (no row is written twice).
- Single-threaded, or with the two purchases serialized, the invariant always holds.
</details>

---

## Your move

1. Write the interleaving of P1 and P2 that leaves `wallet + credit < 0`, showing what each read and wrote.
2. This is not a lost update and `@Version` didn't help. Why? What's structurally different about this race from the oversell/phantom-stock races (D06/D16)?
3. Name the anomaly and the exact isolation guarantee that permits it. Why does checking the invariant inside each transaction fail to prevent it?
4. Give three correct fixes at different cost/placement, and say which you'd pick for a money invariant.
5. Why is a CRDT or a weaker quorum exactly the wrong tool here, even though they'd "scale better"?

---

## Walkthrough

<details>
<summary>Diagnostic tree → root cause → fix</summary>

**The interleaving (Q1).** Both start from the same snapshot: `wallet=100, credit=100`.
- P1 (spend 150, debit wallet): reads both → `100+100-150 = 50 >= 0` ✓ → `UPDATE wallet SET bal = -50`.
- P2 (spend 150, debit credit), concurrent: reads both from the **same original snapshot** (`100,100`) → `50 >= 0` ✓ → `UPDATE credit SET bal = -50`.
- Both **commit**. Final: `wallet=-50, credit=-50`, **combined = -100 < 0**. Each guard saw a world where its own debit was safe; neither saw the other's.

**Why `@Version` / lost-update framing doesn't apply (Q2).** A lost update / oversell is a **write-write** conflict on the **same** row — two transactions overwrite one row, and `@Version` (optimistic lock) or an atomic guarded `UPDATE` catches it because the row's version changed (that's D06/D16/D18). Here the two transactions write **different rows** (wallet vs credit), so there is **no write-write conflict to detect** — `@Version` on either row sees no concurrent writer. The conflict is **read-write**: each transaction's *decision* depended on a row the other *wrote*, and nobody is watching reads.

**The anomaly and the guarantee (Q3).** This is **write skew**, and it's permitted by **snapshot isolation** (and Read Committed). SI guarantees each transaction sees a consistent snapshot and prevents *lost updates* via first-committer-wins — but its conflict check looks only at the **write set**, and these write sets are **disjoint**. SI is **not serializable**: there is no serial order (P1-then-P2 or P2-then-P1) that produces this result — in any serial order the second transaction would read the first's debit and fail its check. A per-transaction invariant check can't catch it because at check time, in each transaction's snapshot, the invariant genuinely still holds; the violation emerges only from the *combination*, which no single transaction can see. (This is exactly the `shopflow-mvcc` doctors-on-call demo, in money form.)

**Three fixes (Q4).**
- **Serializable isolation** — set the transaction to `SERIALIZABLE` (Postgres SSI). It tracks read-write dependencies and will **abort one** of the pair with a serialization failure; the app retries, the retry reads the committed debit and correctly fails the guard. Smallest code change; cost is occasional retries under contention. **The right default for a money invariant.**
- **Materialize the conflict (take a shared lock on what you read)** — `SELECT … FOR UPDATE` the **customer** row (or both balance rows) before checking, so the two purchases serialize on that lock. Turns the read-write hazard into a plain lock wait — this is **two-phase locking** (`shopflow-2pl`): because you now take a lock on the thing you *read*, the second purchase blocks until the first commits and then re-reads the truth. Pessimistic, predictable.
- **Remove the multi-row invariant** — model the combined balance as **one row** (a single account with two sub-ledgers, or a `combined_balance` column) so the two debits contend on the **same** row → it degrades to a lost-update that `@Version`/atomic `UPDATE` already handles. Best when you can change the schema.

For money, prefer **Serializable** (correctness by default, retry on conflict) or **`FOR UPDATE` on the shared parent** — never leave a cross-row money invariant on plain SI.

**Why CRDT / weak quorum is wrong (Q5).** They optimise for **availability and convergence of *independent* updates** — exactly the opposite of what an **invariant across values** needs. A PN-Counter will happily let both debits apply and "converge" to `-100`; a weak quorum (`R+W ≤ N`) lets each transaction read a stale balance and miss the other. Convergence ≠ correctness: the replicas would *agree* on a value that **violates the rule**. Invariants that must never be broken (balances, stock caps, "at least one on call") require **strong** consistency on the read-write dependency — serializable or a lock — not eventual consistency. (Money is the one place `shopflow-crdt` / `shopflow-quorum` are the wrong answer; see interview-notes 14 §5.)

**Root cause:** a correctness invariant spanning **two rows** was enforced by a per-transaction read-then-write under **snapshot isolation**, whose conflict check ignores read-write dependencies between **disjoint write sets** — the textbook **write-skew** anomaly. No row was written twice, so `@Version` saw nothing.

**Confirm the fix:** under `SERIALIZABLE` (or `SELECT … FOR UPDATE` on the customer), re-running the two concurrent purchases makes one **abort/retry** (or block), the retry reads the first debit and the guard correctly **rejects** it; combined balance never goes negative under the same concurrent load.
</details>

---

## Reproduce / test (apne haath se)
```bash
# Two psql sessions, default isolation, model wallet+credit as two rows with a combined-balance rule:
#   session 1:                                       session 2:
#     BEGIN;                                           BEGIN;
#     SELECT bal FROM acct WHERE id IN ('w','c');  -- reads 100,100
#                                                      SELECT bal FROM acct WHERE id IN ('w','c'); -- reads 100,100
#     -- app checks 100+100-150 >= 0  -> OK            -- app checks 100+100-150 >= 0  -> OK
#     UPDATE acct SET bal=-50 WHERE id='w';            UPDATE acct SET bal=-50 WHERE id='c';  -- DIFFERENT row
#     COMMIT;                                          COMMIT;   -- both succeed, combined = -100  (write skew)
# Now repeat with:  BEGIN ISOLATION LEVEL SERIALIZABLE;  -> one COMMIT fails with 40001 serialization_failure, retry fixes it.
docker compose -f shopflow/docker-compose.yml exec postgres psql -U ledger -d ledger   # run the two sessions
```
**Proved:** under snapshot/read-committed, two disjoint-row writes with a shared-read invariant both commit and break it; under `SERIALIZABLE` the dependency is detected and one retries — the invariant holds. (ShopFlow models money in `ledger-service`; the wallet+credit rule is a reasoned scenario — the write-skew lesson applies to any cross-row invariant.)

## The pattern

- **Write skew = disjoint writes + overlapping reads + an invariant across them.** Each transaction is individually correct; the *combination* breaks the rule. Snapshot isolation allows it because SI is **not serializable**.
- **`@Version` / optimistic lock only catches same-row write-write races** (lost update, oversell). A cross-row invariant has **no** write-write conflict — the hazard is **read-write**.
- **"No error, commits succeed, only under concurrency, invariant violated"** is the fingerprint of write skew — distinct from D21's `deadlock detected` and D18's 409 storm.
- **Fix by making the read matter:** `SERIALIZABLE` (detect read-write dependencies, abort+retry) or `SELECT … FOR UPDATE` on the shared parent (lock what you read, 2PL). Or collapse the invariant onto **one row**.
- **Never guard a money invariant with plain SI, and never reach for CRDT/weak-quorum for an invariant** — convergence agrees on a value, it doesn't keep it legal.

> Grounded in: `shopflow-mvcc` (the write-skew demo), `shopflow-2pl` (serialize by locking reads), ShopFlow's `ledger-service` money model and `@Version` optimistic locking (topic 28), and interview-notes 14 §5 (payment-ledger design). Pairs with D18 (same-row 409 storm) and D21 (two-row deadlock) as the cross-row member of the concurrency-anomaly family.
