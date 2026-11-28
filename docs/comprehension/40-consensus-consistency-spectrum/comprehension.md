# 40 · How do distributed nodes agree? Consensus, quorums, and the consistency spectrum — comprehension

> Companion notes: [`notes.md`](notes.md) (the spectrum diagram + quorum-intersection proof + decision table + where-in-ShopFlow).
> Grounded in ShopFlow's concept libs `shopflow-raft` (`RaftCluster` leader election), `shopflow-quorum` (`QuorumStore` R+W>N), `shopflow-crdt` (G/PN-Counter, OR-Set), `shopflow-clock` (Lamport/Vector/HLC). Complements topic 30 (replication *topology*) and 25 (correctness model); this topic is about **agreement and consistency choice**. Cases not in the repo are marked **[NEW]**.

---

## Scenario (read cold)

> *A system-design round: "You have several replicas of some state. Decide how they agree — pick a point on the strong-to-eventual spectrum for each of three features, and justify the mechanism." Read once, then answer.*

When state lives on more than one node, you must choose **how much they agree before a client sees an answer**. The choices form a spectrum.

**Strong, single-leader (consensus).** One elected **leader** orders all writes; followers replicate its log. Reads/writes go through the leader, so everyone sees one linear history — **linearizable**. The hard part is *electing exactly one leader* despite crashes and partitions, which is what **Raft** does: time is divided into numbered **terms** (≤1 leader each); a candidate bumps the term, votes for itself, and needs a **majority**; each node votes **at most once per term**; anyone seeing a higher term steps down. The safety property — **at most one leader per term** — falls out of a counting argument: two leaders would need two majorities, which must share a voter, who only voted once. A minority partition therefore **can't** elect a leader (no majority) — that's how Raft avoids split-brain. Cost: writes need a round-trip to a majority, and during an election (a leader crash) the system is briefly unavailable.

**Tunable, quorum (leaderless).** Instead of a leader, replicate to **N** nodes and require **W** acks on a write and **R** responses on a read. If you force the read and write quorums to **overlap** — **R + W > N** — then every read touches at least one replica that saw the latest acknowledged write, so it can return it (take the highest version). Dial R/W per operation: `(N,R,W) = (3,2,2)` is Dynamo's balanced default; `(3,3,1)` = fast write / read-all; `(3,1,1)` = fastest but **weak** (`2 ≯ 3`, may read stale). A separate rule, `W > N/2`, stops two concurrent write quorums both succeeding. **Read-repair** heals stale replicas it notices during a read. (Cassandra, Riak, DynamoDB.) Note the same **quorum-intersection** idea as Raft — any two majorities share a member — reused for reads instead of elections.

**Eventual, conflict-free (no coordination).** Let every replica accept writes locally with **no** coordination, even during a partition, and guarantee they **converge** by making the merge a **join** — commutative, associative, idempotent. That's a **CRDT**: a G-Counter merges per-slot by `max` (idempotent, so re-gossiping the same state changes nothing); an OR-Set makes a concurrent add win over a remove via unique tags. Replicas never block and always converge — but they give up a single order and can show **intermediate** states; they're for **soft** state (counts, carts, presence), never money.

Underneath all three is the problem of **ordering events across machines** without trusting wall-clocks (which drift/jump): **logical clocks**. A **Lamport** clock gives *a* total order consistent with causality but can't detect concurrency; a **vector** clock detects `BEFORE`/`AFTER`/`CONCURRENT` exactly; a **hybrid logical clock (HLC)** keeps a compact, wall-clock-close timestamp that's also causal — what CockroachDB uses for MVCC ordering.

The choice per feature: a config/leadership decision that must be **one value** (who's the primary, a cluster-membership change) → **consensus/Raft**; a high-volume store where you want to **trade latency for freshness per call** → **quorum**; soft counters/sets that must stay **available under partition and just converge** → **CRDT**. And money — anything with an invariant that must never break — stays **strongly consistent** (single-writer DB or consensus), never eventual.

---

## Questions

### A — Literal
1. In Raft, what are the three rules that make leader election safe, and what is the resulting safety property?
2. State the quorum rule for strong reads and give three `(N,R,W)` tunings with their trade. What does `W > N/2` prevent?
3. What three algebraic properties must a CRDT merge have, and why does a G-Counter merge by per-slot `max` instead of `sum`?

### B — Inference
4. Raft's "at most one leader per term" and quorum's "R+W>N read sees the latest write" are the *same* underlying argument. State it once and show it applies to both.
5. Why can a **minority** partition not elect a Raft leader, and why is that a feature, not a bug? What does the majority side do meanwhile?
6. A Lamport timestamp satisfies `a → b ⇒ L(a) < L(b)` but **not** the converse. Give a concrete case where `L(a) < L(b)` yet `a` and `b` are concurrent, and say which clock detects it.

### C — Trade-off
7. Leader-based consensus (Raft) vs leaderless quorum (Dynamo) for the **same** replicated key-value store. Give the latency, availability-under-partition, and operational differences, and a workload that prefers each.
8. Snapshot-isolation/quorum reads can be stale; Raft reads are linearizable; CRDTs can show intermediate state. For a **shopping cart**, a **bank balance**, and a **"who is the primary for this shard"** flag, pick a point on the spectrum for each and defend it.

### D — Transfer / extension
9. **[NEW]** A feature counts "likes" on a post across 3 datacenters, must stay writable during a cross-DC partition, and exact counts aren't critical. Design it: which mechanism, which data type, and what's the one thing you must *not* claim about the count? Then: how would you let a user **un-like** (and why is a naive counter wrong)?
10. **[NEW]** You run a quorum store at `(N,R,W)=(3,1,1)` for speed and users complain they "don't see their own writes". Explain precisely why, give two ways to restore read-your-writes **without** making every read strong, and the cost of each.

### E — Spot-the-flaw
11. To make a `@Scheduled` settlement job run on exactly one pod, a dev uses "whichever pod holds this one Redis key is leader", with a 10s TTL and no fencing. In a partition (or a long GC pause) it runs on **two** pods and double-settles. Explain the split-brain, why a single lock key is **not** consensus, and what the Raft/quorum approach guarantees that the Redis key doesn't. (Tie to D22 and `shopflow-raft`.)

---

## Model answers

<details>
<summary>A — Literal</summary>

1. (i) **One vote per term** (`votedFor`, grant at most once); (ii) **majority wins** (a candidate needs votes from a strict majority); (iii) **higher term steps you down** (any node seeing a larger term becomes follower, adopts it, clears its vote); stale (lower-term) requests are rejected. Resulting safety property: **at most one leader per term** (election safety).
2. **R + W > N** ⇒ read and write quorums overlap ⇒ a read sees the latest acknowledged write. Tunings: **(3,2,2)** balanced default (strong, moderate latency both sides); **(3,3,1)** fast write, read-all (strong, slow reads); **(3,1,1)** fastest but **weak** (`2 ≯ 3`, may read stale). **`W > N/2`** prevents **two concurrent write quorums** from both committing (they'd have to overlap, so one sees the other) — i.e. stops conflicting concurrent writes going unnoticed.
3. **Commutative, associative, idempotent** (the merge is a join / least-upper-bound on a lattice). A G-Counter merges per **slot** (per-replica sub-count) by **`max`** because each slot only grows on its owning replica, so `max` = "the latest that slot reached anywhere"; **`sum`** would **double-count** the portion a replica already saw on a previous gossip — breaking **idempotency** (re-merging the same state must change nothing).
</details>

<details>
<summary>B — Inference</summary>

4. **Quorum intersection:** any two subsets of N nodes that are each "big enough" must **share at least one member**. In Raft, "big enough" = a majority, so two leaders in one term would need two majorities that share a voter — but a voter grants only **one** vote per term → impossible → ≤1 leader/term. In a quorum store, a write touches W nodes and a read touches R; if `R + W > N` the two sets must share a node, and that node holds the latest write → the read sees it. Same theorem (overlapping quorums force a shared witness), used for *agreement* in one case and *freshness* in the other.
5. A minority partition has **< a majority** of nodes, so a candidate there can never collect majority votes → **no leader elected** on the minority side. That's a **feature**: it prevents **split-brain** (two leaders accepting divergent writes). Meanwhile the **majority** side still has a quorum, so it elects/retains a leader and **stays available** for writes; the minority side can serve stale reads at best (or refuse), and rejoins/catches up when the partition heals. (This is CAP in action: under partition, consistency is preserved by sacrificing availability **on the minority side**.)
6. Two nodes, no communication: node A does event `a` at Lamport time 1→2; independently node B does event `b` at Lamport time 1→2→3. Now `L(a)=2 < L(b)=3`, but there was **no message** between them, so `a` and `b` are **concurrent** (neither caused the other) — Lamport's `<` here is just a tie-broken total order, not causality. A **vector clock** detects it: `VC(a)` and `VC(b)` are **incomparable** (each has a component the other doesn't dominate) → `CONCURRENT`.
</details>

<details>
<summary>C — Trade-off</summary>

7. **Raft (leader):** writes cost a round-trip to a **majority** via the leader (one extra hop, linearizable reads if served by the leader/lease); **availability** — a leader crash means a brief unavailability during re-election, and only the majority partition serves writes; **operationally** one leader is a simpler mental model and gives a total order, but the leader is a throughput funnel and a failover event. **Dynamo (leaderless quorum):** no election — any node coordinates; **availability** higher (any R/W-reachable set works, tunable, sloppy quorums can even accept during partition) but you get **tunable/eventual** consistency and must handle conflicts (versions/read-repair). Prefers: **Raft** for a config store / metadata / anything needing a single linear truth; **Dynamo-quorum** for a high-write, always-on store (carts, sessions, telemetry) where you tune freshness per call.
8. **Shopping cart → eventual/CRDT (or weak quorum):** must stay available, merges across devices/sessions are fine, intermediate state acceptable — converge, don't block. **Bank balance → strong (single-writer DB or consensus):** an invariant that must never break; staleness or divergence = lost/duplicated money, so **no** eventual, **no** weak quorum (topic 25, D23). **"Who is primary for this shard" → consensus/Raft:** it must be **exactly one** value cluster-wide; a quorum/CRDT could briefly show two, which is split-brain. So: cart left (eventual), balance right (strong), primary-flag far right (consensus).
</details>

<details>
<summary>D — Transfer / extension</summary>

9. **[NEW] Likes across 3 DCs, writable under partition, exactness not critical → CRDT.** Data type: a **PN-Counter** (two G-Counters, P−N) so it can go up and down; each DC increments its own slot locally, gossip merges by per-slot `max`, converges with no coordination and stays writable during a cross-DC partition. The one thing you must **not** claim: a **real-time exact** count — between gossips, DCs see different (eventually-convergent) values, so it's an *approximate, eventually-consistent* count, never "exactly N right now". **Un-like:** a naive single integer counter can't safely decrement under concurrency (lost updates / can't tell a re-like from a double-count); a **PN-Counter** handles it (increment the N side), or an **OR-Set** of (user→like) with add-wins tags if you must dedupe per-user likes and allow re-like after un-like.
10. **[NEW] `(3,1,1)`:** a write lands on **1** replica (W=1) and a read hits **1** replica (R=1); `R+W=2 ≯ 3`, so the read replica often **isn't** the one that took your write → you don't see your own write (stale). Restore read-your-writes **without** full strong reads: **(a)** route a user's reads to the **same replica/coordinator** that took their writes (session stickiness) — cheap, but breaks if that replica is down/rebalanced; **(b)** track the **version/timestamp** of the user's last write (a "write token") and have reads **wait for or pick** a replica at least that fresh (monotonic reads / read-your-writes consistency) — stronger, costs a version check and possibly a slightly slower read. Both are cheaper than making *every* read `R=2+` (global strong), because they only pay for the one session's causal consistency.
</details>

<details>
<summary>E — Spot-the-flaw</summary>

11. **Split-brain:** "holds the Redis key = leader" with a **10s TTL and no fencing** fails when pod A acquires the key, then suffers a **GC pause (or partition) longer than the TTL** — the key **expires**, pod B acquires it and also becomes "leader", and when A resumes it still *thinks* it holds the lock → **two leaders**, both run the settlement job → **double-settle** (a money bug). A **single lock key is not consensus**: it's a lease on **one** node (Redis) with **no quorum and no fencing token**, so it can't prevent two holders across a pause/partition, and if that one Redis is itself partitioned you've just moved the split-brain. **Raft/quorum guarantees** what the key can't: leadership is decided by a **majority** (a minority — including a paused/partitioned node — **cannot** hold it), and a leader carries a **monotonic term** (a fence) so a stale old leader's actions are **rejected** by followers that have moved to a higher term. The correct fix (D22): use a real leader-election / lease **with a fencing token** that the protected resource checks, or elect via consensus (`shopflow-raft`) — never an unfenced single-key lock for a money-critical singleton.
</details>

---

## Tod ke dekho — Local (teeno mechanisms ko code mein dekho)
```bash
# Raft election safety (one vote/term, majority, step-down, ≤1 leader/term):
sed -n '1,60p' shopflow/shopflow-raft/src/main/java/com/shopflow/raft/RaftCluster.java
# Quorum R+W>N + read-repair:
grep -n "isStronglyConsistent\|R + W\|read.*repair\|floorEntry\|version" shopflow/shopflow-quorum/src/main/java/com/shopflow/quorum/QuorumStore.java
# CRDT merge is a join (per-slot max, add-wins tags):
grep -n "merge\|Math.max\|tag\|tombstone" shopflow/shopflow-crdt/src/main/java/com/shopflow/crdt/*.java
# Logical clocks (Lamport total order; vector CONCURRENT; HLC):
grep -n "CONCURRENT\|compareTo\|max\|counter" shopflow/shopflow-clock/src/main/java/com/shopflow/clock/*.java
# run the tests to see election safety / quorum overlap / CRDT convergence proven (JDK 21 / CI):
cd shopflow && ./mvnw -q -pl shopflow-raft,shopflow-quorum,shopflow-crdt,shopflow-clock test
```
**Proved:** all four are real, tested modules — Raft election safety, quorum R+W>N overlap + read-repair, CRDT join-convergence, logical-clock causality/concurrency. The spectrum (strong → tunable → eventual) is the system-design vocabulary; the `[NEW]` likes/`(3,1,1)` cases are reasoned extensions.

## Tod ke dekho — Online
Stack chahiye → [`ONLINE-LABS.md`](../ONLINE-LABS.md). Consensus live dekhne ke liye a 3-node etcd/Consul cluster (leader kill karke re-election), quorum ke liye a 3-node Cassandra (`CONSISTENCY ONE` vs `QUORUM` se stale-read vs strong farq); CRDT ke liye Redis CRDT / Riak. Split-brain ko a partition inject karke (`iptables`/`tc`) dekho — minority side writes refuse karti.
