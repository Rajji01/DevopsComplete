# shopflow-quorum — tunable quorum consistency (R + W > N)

How **Cassandra, Riak and DynamoDB** let you dial consistency per operation: replicate to `N` nodes, wait for
`W` acks on a write and `R` responses on a read. It's the **middle of the consistency spectrum** this repo
covers — strong single-leader consensus (`shopflow-raft`) on one end, always-converge eventual consistency
(`shopflow-crdt`) on the other, tunable quorums in between. Pure Java, fully unit-tested.

> Plain library like `shopflow-outbox` — never boots.

---

## The one rule: R + W > N
If the read quorum and the write quorum are forced to **overlap**, a read always touches at least one replica
that saw the latest acknowledged write — so it can return it (take the highest version among the R responses).
Overlap happens exactly when `R + W > N`:

```
N=3:  write⟨0,1⟩ W=2   read⟨1,2⟩ R=2   overlap {1}  ✓  R+W=4 > 3   → read sees the latest
      write⟨0,1⟩ W=2   read⟨2⟩   R=1   overlap { }  ✗  R+W=3 ≯ 3   → read can miss it
```

## Tuning trades latency for guarantees
| (N, R, W) | Property |
|---|---|
| (3, 2, 2) | Dynamo's **balanced default** — strong, moderate read+write latency |
| (3, 1, 3) | fast reads, slow/durable writes (write-all) |
| (3, 3, 1) | fast writes, slow reads (read-all) — still strong (3+1 > 3) |
| (3, 1, 1) | fastest, **weak** (2 ≯ 3) — may read stale |

Two more rules worth knowing: **W > N/2** stops two concurrent write quorums from both committing; and
Dynamo's **sloppy quorum** (write to the first N *reachable* nodes during a partition) trades the overlap
guarantee for availability — the CAP choice made explicit.

## Read-repair
When a read sees replicas at different versions, it writes the newest value back to the stale ones in the read
set, so reads gradually heal divergence (Cassandra does this; anti-entropy / Merkle sync — `shopflow-merkle` —
heals the rest in the background).

## Use it
```java
var store = new QuorumStore(3, 2, 2);     // N, R, W — Dynamo's default
store.write("order-42:SHIPPED");          // applied to a W-quorum
String v = store.read();                  // reads an R-quorum, returns the freshest
store.isStronglyConsistent();             // true  (R + W > N)
```

## Where it fits in shopflow
It's the "how consistent do you need this read to be?" dial. Soft, high-volume state (a product's view count,
a cart) can run weak quorums for speed and let `shopflow-crdt` / read-repair converge; anything touching money
stays strongly consistent (the ledger's single-writer DB, or `R+W>N`). Completes the consistency spectrum for
interviews: **Raft** (one leader, linearizable) → **quorum** (tunable `R+W>N`) → **CRDT** (eventual, always
converges). See comprehension 25 (correctness models) and 30 (replication topology).

## Tests
`QuorumStoreTest`: `R+W>N` reads see the latest write (across successive writes); `R+W≤N` can miss a committed
write (the read quorum doesn't overlap); **read-repair** heals a stale replica in the read set; strong
consistency is the arithmetic `R+W>N` regardless of the split (read-all or write-all both qualify); bad config
and null writes rejected. Mirrored by a standalone JDK-17 harness.
