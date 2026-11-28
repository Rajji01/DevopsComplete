# shopflow-mvcc — snapshot isolation, built small

Multi-version concurrency control at **snapshot isolation** — the model under PostgreSQL, MySQL/InnoDB,
Oracle and RocksDB transactions. It's the concurrency layer that sits *above* a storage engine
([`shopflow-lsm`](../shopflow-lsm/README.md) / [`shopflow-btree`](../shopflow-btree/README.md)): the engine
decides how versions are stored, MVCC decides which version each transaction may see. Pure Java, unit-tested.

> Plain library like `shopflow-outbox` — never boots.

---

## The idea: readers and writers never block each other
A lock-based store makes a reader wait for a writer (and vice versa). MVCC keeps **multiple versions** of each
key, so a reader just reads an *older* version while a writer makes a newer one. Two rules define snapshot
isolation:

1. **Snapshot reads.** A transaction grabs a **start timestamp** at `begin()`, and every read returns the
   value *committed as of that timestamp* — never a newer commit, never another txn's uncommitted write. So a
   long-running read sees one consistent instant of the whole database and is never blocked. (It also sees its
   own buffered writes — read-your-writes.)
2. **First-committer-wins.** At `commit()`, if any *other* transaction committed a write to a key in this
   txn's write-set *since it started*, this one **aborts**. That prevents the **lost update** anomaly.

```
T1.begin()@0   read x=1              write x=2   commit@1   OK
T2.begin()@0   read x=1 (snapshot)   write x=3   commit     ABORT   (x changed since T2 started)
```

## What SI does NOT give you: serializability (write skew)
The conflict check only looks at the **write-set**. Two transactions that read overlapping data but write
**disjoint** keys both pass it — so SI allows **write skew**, a state no serial order could produce.

```
Invariant: at least one doctor on call.  A and B both on.
  TA: read B=on -> "safe to go off" -> write A=off     commit OK
  TB: read A=on -> "safe to go off" -> write B=off      commit OK   (disjoint keys -> not caught)
  result: nobody on call.  ← write skew
```

This isn't a bug in the implementation — it's the definition of SI, and the reason PostgreSQL's
`SERIALIZABLE` level (SSI) adds read-dependency tracking *on top* to catch these "dangerous" triplets.
`MvccStoreTest` demonstrates the anomaly so you can explain the difference in an interview.

## Use it
```java
var db = new MvccStore<String, String>();
var tx = db.begin();                    // snapshot as of now
Optional<String> v = tx.get("acct:42"); // reads the committed snapshot (or its own writes)
tx.put("acct:42", "...");               // buffered locally
boolean ok = tx.commit();               // true, or false if someone else committed that key first
// ok == false -> retry the transaction (read the new snapshot and reapply)
```

## Where it fits in shopflow
It's the model behind the patterns the services already use: `ledger-service` guards concurrent updates with
JPA optimistic locking (`@Version`) — which is **exactly first-committer-wins** at the row level ("commit
fails if the version changed since you read"). The order/inventory races (Walks 2, 45, 55) are lost-update
and write-skew problems in disguise. This module makes the model you're relying on explicit and runnable, and
pairs with `shopflow-lsm`/`shopflow-btree` (storage) to reason top-to-bottom about a transactional store. See
also comprehension 28 (concurrency control) and 25 (correctness models).

## Tests
`MvccStoreTest`: a transaction reads a stable snapshot as of its start (doesn't see a later commit); read-
your-own-uncommitted-writes (others don't); **first-committer-wins** aborts a concurrent same-key write (lost
update prevented); concurrent **disjoint-key** writes both commit; snapshot isolation **permits write skew**
(the on-call-doctors invariant is broken); delete is a snapshot tombstone (gone for new txns, visible in an
older snapshot) and rollback discards buffered writes. Mirrored by a standalone JDK-17 harness.
