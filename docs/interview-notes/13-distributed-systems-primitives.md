# Distributed-systems primitives (the `shopflow-*` technique libraries)

The repo ships a set of small, standalone, fully-tested Java libraries — each one *a technique an interviewer
asks about*, built so you can point at real code instead of reciting a definition. They're not wired into the
services (zero blast radius); they're a reference you can read, run the tests of, and defend. This file maps
each to the question it answers.

> Tip: har ek ka apna README hai (`shopflow/<module>/README.md`) with a diagram + the trade-off. Yahan sirf
> interview Q&A + kaunsa real problem solve karta hai. Jab bhi "how would you scale/coordinate X?" aaye, in
> primitives mein se ek naam lo aur file path do.

Format as always: **concept → where in ShopFlow → Q&A → common mistake.**

---

## 1. Mergeable state without coordination — CRDTs (`shopflow-crdt`)

**Concept.** Conflict-free replicated data types: every replica mutates its own copy with no lock and no
leader, even during a partition, and they converge because the `merge` is a **join** — commutative,
associative, idempotent. So gossip order, re-delivery and offline replicas don't change the result.

**Where in ShopFlow.** `shopflow/shopflow-crdt`: `GCounter` (grow-only, merge = per-slot max), `PNCounter`
(P−N, can decrement), `ORSet` (observed-remove, add-wins).

**Q: Why per-slot `max` on a G-Counter merge, not `sum`?** Because a slot only grows on its owning replica, so
`max` is "the latest that slot reached anywhere". `sum` would double-count the part a replica already saw on
a previous gossip — the merge must be **idempotent** (re-merging the same state changes nothing).

**Q: How does an OR-Set let a concurrent add win over a remove?** Each `add` carries a unique tag; `remove`
only tombstones the tags it has *observed*. A concurrent add on another replica has a new tag the remover
never saw, so it survives the merge — and a removed element can be re-added (the bug a naive 2P-Set can't fix).

**Q: Would you store a bank balance as a PN-Counter?** No — a CRDT counter can oversell / go temporarily
negative under concurrency. Money stays strongly consistent in `ledger-service` (DB + double-entry). CRDTs
are for *soft* state: carts, presence, like-counts, collaborative sets.

**Common mistake.** Picking a merge that works on the happy path but double-counts on replay, or using a CRDT
where you actually need linearizability (money, inventory oversell).

---

## 2. Ordering time across machines — logical clocks (`shopflow-clock`)

**Concept.** Wall-clocks drift and jump (NTP), so they can order two causally-related events wrong. Logical
clocks order by causality instead.

**Where in ShopFlow.** `shopflow/shopflow-clock`: `LamportClock`, `VectorClock`, `HybridLogicalClock`.

**Q: Lamport vs vector vs HLC — when each?**
- **Lamport** (one counter): gives *a* total order consistent with causality (`a→b ⇒ L(a)<L(b)`), good for a
  deterministic tie-break. Limit: `L(a)<L(b)` does NOT imply `a→b` — it **can't detect concurrency**.
- **Vector** (counter per node): detects causality exactly — `BEFORE`/`AFTER`/`EQUAL`/**`CONCURRENT`**. Use
  when you must know "conflict or stale duplicate?" Cost: O(nodes) state.
- **HLC** (physical + logical): a compact total order that stays within clock-skew of wall time AND is
  causal — what CockroachDB/YugabyteDB use for MVCC / last-writer-wins.

**Q: Why not just timestamp with `System.currentTimeMillis()`?** Skew/NTP-jump can make a later causal event
get an earlier stamp, so a last-writer-wins store picks the wrong winner. HLC keeps wall-clock meaning *and*
causal monotonicity.

**Common mistake.** Using a Lamport timestamp to decide "did these two events conflict?" — it can't; that's a
vector-clock question (`CONCURRENT`).

---

## 3. Answers over a stream in tiny space — sketches (`shopflow-sketch`, `shopflow-histogram`)

**Concept.** Trade a little accuracy for a lot of memory; the error's *direction/shape* is the design choice.

**Where in ShopFlow.** `shopflow/shopflow-sketch`: Bloom (membership, no false negatives), Counting-Bloom
(deletable), **Cuckoo** (membership *with delete*, two-bucket O(1) lookup), Count-Min (frequency, never
underestimates), **HyperLogLog** (distinct count, ±~1.04/√m, **mergeable** across shards).
`shopflow/shopflow-histogram`: **DDSketch** (quantiles p50/p99/p999 with a *relative*-error guarantee,
mergeable).

**Q: Count distinct users across 10 shards without shipping all the ids?** Each shard keeps a HyperLogLog;
merge them by element-wise max of registers → the union's distinct count, in a few KB, no id transfer.

**Q: Why DDSketch over a fixed-bucket histogram for latency?** Latency spans orders of magnitude and SLOs are
written as percentages ("p99 < 200 ms"). DDSketch's geometric buckets give the *same % accuracy* at 8 ms and
at 8 s; fixed-width buckets are too coarse for the fast path or waste resolution on the tail.

**Q: Cuckoo vs Counting-Bloom for a "seen recently, then expire" set?** Both delete, but the cuckoo filter
uses less space at the same false-positive rate and does two cache-local bucket reads per lookup.

**Common mistake.** Forgetting *which way* a sketch errs — Count-Min only over-counts (safe for "is this a
heavy hitter?"), Bloom only false-positives (safe as a pre-filter). Using one where the error direction is
wrong for the decision.

---

## 4. Which node owns this key? — consistent hashing & balancing (`shopflow-balance`)

**Concept.** `hash % N` reshuffles ~everything when N changes (cache avalanche). Consistent hashing moves
~1/N. Different variants trade movement vs load-evenness vs lookup cost vs statefulness.

**Where in ShopFlow.** `shopflow/shopflow-balance`: `HashRing` (vnodes), `RendezvousHash` (HRW),
**`BoundedLoadHashRing`** (fairness cap `(1+ε)·avg`), **`MaglevHash`** (even load + O(1) lookup table), plus
LB policies (round-robin, weighted, least-conn, P2C).

**Q: Four consistent-hash variants — why so many?** Different guarantees: ring = minimal movement but uneven
(needs vnodes), O(log n); rendezvous = minimal movement, naturally even, O(n); bounded-load = hard fairness
cap, stateful; Maglev = even + O(1) from an immutable table, slightly-above-minimal movement. A sharded cache
wants minimal movement; a stateless L4 balancer wants even load + O(1) — picking the wrong one is the mistake.

**Q: A hot key is overloading one cache node — fix without reshuffling everything?** Bounded-load consistent
hashing: cap each node at `(1+ε)·average`, overflow the hot key's requests clockwise to the next node with
room. Keeps ~1/N movement, adds a fairness bound.

**Common mistake.** Reaching for `hash % N` (avalanche on scale) or plain consistent hashing when the real
problem is *load skew* (needs bounded-load or Maglev), not movement.

---

## 5. How many requests may this key do? — rate limiting (`shopflow-ratelimit`)

**Concept.** Six algorithms, two backends (local / Redis-Lua), one config knob.

**Where in ShopFlow.** `shopflow/shopflow-ratelimit`: fixed/sliding-window (log & counter), token bucket,
leaky bucket, and **GCRA**. Wired into order-service's `OrderRateLimitFilter` (per-customer, Redis-shared).

**Q: What is GCRA and why does Redis-cell use it?** The token bucket computed from one timestamp (the
Theoretical Arrival Time) instead of a refilling token count. Same burst-to-capacity behaviour, but the state
is **one value** and "decide + update" is a single compare-and-set — ideal for a single-key *distributed*
limiter, and it yields an exact `Retry-After` for free.

**Q: Token bucket vs leaky bucket?** Token bucket lets you save up and burst to capacity (APIs); leaky bucket
forces a smooth output rate (protect a fragile downstream). Same `RateLimitRule`, different shape.

**Common mistake.** Per-pod limiters that silently allow `N × limit` across N pods — the whole reason the
order-service limiter can use the Redis backend for a global allowance.

---

## 6. Durability — write-ahead log (`shopflow-wal`)

**Concept.** Append the change to a log and `fsync` it *before* acknowledging; recover by replaying. The
pattern under databases, Kafka, and this repo's transactional outbox.

**Where in ShopFlow.** `shopflow/shopflow-wal`: `WriteAheadLog` — `[len][lsn][crc32][payload]` frames,
`FileChannel.force`, replay **stops at the first torn/CRC-failing frame** (the crash boundary), open
truncates the torn tail.

**Q: How does replay avoid half-applying the record that was being written at the crash?** Each frame has a
CRC over `lsn`+payload; replay reads the *valid prefix* and stops at the first frame that's truncated or whose
CRC fails — that point is where the crash happened. A short-read check alone would miss a *torn* write (right
length, wrong bytes); the CRC catches it.

**Q: How does the outbox relate to a WAL?** The outbox table **is** a WAL in a database: the event is written
in the same transaction as the business change (durable before anyone sees the result), then a relay replays
it to Kafka. Same shape as a DB redo log.

**Common mistake.** Trusting whatever bytes are on disk on recovery (feeding a half-written tail into replay)
instead of validating per-record and stopping at the first bad frame.

---

## 7. Self-tuning backpressure — adaptive concurrency (`shopflow-resilience`)

**Concept.** A fixed concurrency cap is a guess that's wrong twice (too low wastes a healthy dependency, too
high melts a sick one). AIMD finds it: Additive-Increase while healthy, Multiplicative-Decrease on stress —
TCP's congestion control for your thread pool.

**Where in ShopFlow.** `shopflow/shopflow-resilience`: `AimdConcurrencyLimiter` (alongside the fixed
`Bulkhead`, `CircuitBreaker`, `Retry`).

**Q: Why additive-up but multiplicative-down?** The cost of overshooting (cause the overload you're avoiding)
is far worse than under-probing, so you probe gently (+1) and retreat hard (×0.9) — same asymmetry as TCP.

**Q: How does it avoid inflating the limit to max while idle?** It only increases when the limit is actually
being *pressed* (inflight near the limit) at sample time — otherwise an under-used service would ratchet to
max and then admit a stampede the moment load arrived.

**Common mistake.** Treating adaptive concurrency as "a bigger fixed limit". The value is that it *tracks*
capacity and backs off on the first sign of latency/drops.

---

## 8. Pick the *healthiest* backend — latency-aware balancing (`shopflow-balance`)

**Concept.** Round-robin and least-connections balance by *count*; they can't see that one backend is slow.
PeakEWMA scores each backend by `ewmaRtt · (pending+1)` and sends the request to the cheaper of two random
samples (P2C) — so a slow backend is as repellent as a busy one.

**Where in ShopFlow.** `shopflow/shopflow-balance`: `PeakEwmaBalancer` (alongside round-robin, weighted,
least-connections, plain P2C).

**Q: Two backends both have 3 in-flight requests but one is mid-GC-pause — what does least-connections do?**
It sees a tie and keeps feeding the slow one. PeakEWMA multiplies the in-flight count by the backend's recent
RTT, so the slow node's cost is ~10× higher and it's avoided — latency and load are different failure signals.

**Q: Why a "peak" EWMA (snap up on a higher sample, decay down slowly)?** You want to flee a latency spike
*immediately* but re-trust a recovery *cautiously*. Symmetric smoothing would average a spike away over
several samples — too slow to react when the spike means a degrading node. (Finagle/Linkerd/Envoy `peak_ewma`.)

**Common mistake.** Balancing by connection count and assuming equal backends — one slow replica silently
collects a full share of traffic and tail latency blows up.

---

## 9. Is that peer still alive? — φ accrual failure detection (`shopflow-resilience`)

**Concept.** A fixed "no heartbeat for T ms ⇒ dead" timeout is wrong twice: too small convicts a healthy node
mid-GC (costly churn), too large hides a real crash. The φ accrual detector outputs a *continuous* suspicion
level that scales to each peer's own heartbeat regularity.

**Where in ShopFlow.** `shopflow/shopflow-resilience`: `PhiAccrualFailureDetector` (Cassandra/Akka). It's the
gossip-world mirror of the `CircuitBreaker` (breaker judges *your calls*; this judges a *peer's heartbeats*).

**Q: What is φ?** `φ = −log10(1 − F(Δt))`, F = normal CDF of the heartbeat inter-arrival window. φ=1 ≈ 10%
chance you're wrong to suspect, φ=2 ≈ 1%, φ=3 ≈ 0.1%. The app convicts at a threshold (e.g. 8), which cleanly
separates *measuring* doubt from *tolerating* it.

**Q: Same 0.5s of silence — why convict a steady node but not a jittery one?** Because the yardstick is the
peer's *own* variance (σ). A metronome-regular node 0.5s late is far outside its distribution (high φ); a
jittery node routinely varies that much (low φ). A global timeout can't express that.

**Common mistake.** No σ-floor (a perfectly-regular peer has σ→0, so one slightly-late beat reads as φ=∞ —
false death from noise) and no `acceptableHeartbeatPause` (an expected GC pause gets charged against the node).

---

## 10. Shed overload by *delay*, not queue length — CoDel (`shopflow-resilience`)

**Concept.** Under overload you must drop some queued work. Queue *length* lies (a deep queue draining fast is
fine; a short stuck one is a disaster). CoDel keys off **sojourn time** — how long the request actually waited.

**Where in ShopFlow.** `shopflow/shopflow-resilience`: `CodelQueue` — completing the overload trio with
`Bulkhead` (cap concurrency) and `AimdConcurrencyLimiter` (tune the cap).

**Q: When does CoDel start shedding?** Only once sojourn time stays ≥ `target` (e.g. 5ms) for a full
`interval` (e.g. 100ms) — a transient burst is *absorbed*, a *standing* queue is attacked. Then it drops on
`dropNext = t + interval/√count`, so pressure accelerates while the backlog persists and releases the instant
it recovers.

**Q: Why shed fast (503) instead of letting requests queue?** A request that will wait past its own timeout
behind a standing queue is going to fail anyway — having consumed capacity for nothing. Failing it fast frees
that capacity for requests that can still succeed.

**Common mistake.** Shedding on queue length (or RAM), which punishes a healthy burst and misses a short-but-
stuck queue; and dumping the *whole* backlog at once, which just moves the overload into a retry storm.

---

## 11. Storage engines — LSM vs B-tree (`shopflow-lsm`, `shopflow-btree`)

**Concept.** Both are ordered key-value indexes with the same API; they differ in *which path they optimise*,
and the entire design of each falls out of that one choice. This is the most common storage-interview question.

**Where in ShopFlow.** `shopflow/shopflow-lsm`: `LsmTree` (memtable → immutable sorted segments → compaction).
`shopflow/shopflow-btree`: `BPlusTree` (high-fanout, update-in-place, leaves chained for range scans).

**Q: LSM or B-tree — how do you choose?** Map it to the *workload*:
- **B-tree** — update in place (random write), one short read path (~log_fanout n), great range scans → read-
  heavy OLTP (PostgreSQL, InnoDB, Oracle).
- **LSM** — append to a memtable, sequential flush, compaction later → write-heavy ingest / time-series
  (RocksDB, Cassandra, HBase). The cost is *read amplification* (a key may be sought in every segment) and
  *compaction debt*.

**Q: Why are deletes "tombstones" in an LSM, and what breaks?** You can't mutate an immutable segment, so a
delete writes a marker that shadows older values; the space is reclaimed only at compaction. Delete-heavy
workloads bloat and range scans slow down wading through tombstones (Cassandra's "tombstone problem").

**Q: How do LSM reads stay affordable, and which of my other modules helps?** A per-segment **Bloom filter**
(`shopflow-sketch`) skips segments that can't hold the key, so a point lookup usually touches one segment.
The memtable's durability comes from a **WAL** (`shopflow-wal`) written before the write is acked.

**Common mistake.** Treating "LSM vs B-tree" as two definitions to recite instead of a workload decision; or
forgetting that an LSM trades write throughput now for compaction work (and read amp) later.

---

## 12. Transactions without blocking reads — MVCC / snapshot isolation (`shopflow-mvcc`)

**Concept.** Keep multiple versions per key so readers never block writers. Each transaction reads a
consistent snapshot as of its start timestamp; writes commit under first-committer-wins. This is the model
under PostgreSQL/InnoDB/Oracle/RocksDB — and the layer *above* the storage engine.

**Where in ShopFlow.** `shopflow/shopflow-mvcc`: `MvccStore` (begin → snapshot `get` / buffered `put` →
`commit`). It's `ledger-service`'s `@Version` optimistic locking generalised: `@Version` *is*
first-committer-wins at row granularity.

**Q: What are the two rules of snapshot isolation?** (1) A txn reads the version committed as of its start
timestamp — never a newer commit, never anyone's uncommitted write (reads never block). (2) First-committer-
wins: on commit, abort if another txn committed a write to a key in your write-set since you started — which
prevents *lost updates*.

**Q: Is snapshot isolation serializable? Give the counterexample.** No. The conflict check only looks at the
*write-set*, so two txns that read overlapping data but write *disjoint* keys both commit — **write skew**
(two on-call doctors each go off-duty seeing the other is on; nobody's left). PostgreSQL's SERIALIZABLE (SSI)
adds read-dependency tracking on top of SI to catch exactly these.

**Q: A `commit()` returned false — what do you do?** Retry: begin a fresh transaction (new snapshot), re-read,
reapply, commit again. That's the optimistic-concurrency loop (same shape as catching
`OptimisticLockingFailureException` around a `@Version` entity in the services).

**Common mistake.** Assuming SI = serializable (write skew bites: approval limits, double-booking, balance
invariants across rows); or holding a read lock "to be safe" and destroying the no-blocking-reads property MVCC
exists for.

---

## 13. Serializable concurrency by locking — two-phase locking (`shopflow-2pl`)

**Concept.** The *pessimistic* alternative to MVCC: acquire a lock before you touch a row and block anyone who
conflicts. Two phases (acquire-only, then release-only) make schedules conflict-**serializable**. The cost is
blocking and deadlock.

**Where in ShopFlow.** `shopflow/shopflow-2pl`: `LockManager` (shared/exclusive locks + S/X compatibility,
strong-strict: hold to commit, + wait-for-graph deadlock detection). The machinery behind Postgres
`SERIALIZABLE` / `SELECT … FOR UPDATE`. (Not `shopflow-lock` — that's a *distributed* mutex across services.)

**Q: 2PL vs snapshot isolation — which and when?** 2PL = pessimistic, serializable, but blocks and can
deadlock → good under high contention. SI (`shopflow-mvcc`) = optimistic, never blocks reads, but allows write
skew → good for read-heavy/low-contention. Same read-modify-write under contention: 2PL blocks the second txn;
SI lets both run and aborts one at commit.

**Q: Why is 2PL serializable but SI isn't?** 2PL takes a *read* (shared) lock too, so a read-write conflict
blocks — the dependency SI's write-set-only check misses. The doctors write-skew that SI permits becomes a
**deadlock** under 2PL (both block on each other's read lock), forcing a serial outcome.

**Q: How do you detect a deadlock?** Build a wait-for graph (edge T→U when T blocks behind U) and look for a
**cycle**; abort a victim to break it. (Alternatives: Wait-Die / Wound-Wait timestamp schemes prevent cycles.)

**Common mistake.** Releasing a lock early "to improve throughput" — that breaks the two-phase rule and loses
serializability; or ignoring deadlock (2PL does not prevent it, you must detect + abort or use a prevention
scheme).

---

## 14. Distributed atomic commit — 2PC (and why ShopFlow uses a saga) (`shopflow-2pc`)

**Concept.** Make several nodes commit one transaction all-or-nothing. Phase 1: everyone prepares and votes
YES/NO. Phase 2: commit iff all YES, else abort. Simple and correct — but *blocking*.

**Where in ShopFlow.** `shopflow/shopflow-2pc`: `TwoPhaseCommit` (prepare/decide, with the in-doubt blocking
problem demonstrated). It's the road **not** taken — the services run a Kafka **saga** (order → inventory →
payment) instead.

**Q: What's the blocking problem?** If the coordinator crashes after participants vote YES but before it sends
the decision, each prepared participant is *in-doubt* — can't commit (someone might've voted NO), can't abort
(all might've voted YES) — so it blocks, **holding locks**, until the coordinator recovers. That's why 2PC
across services is dangerous.

**Q: Why does ShopFlow use a saga instead of 2PC?** Microservices own separate databases; a cross-service 2PC
would hold a DB lock on one service while waiting on another (the blocking SPOF). A saga commits each step
locally and publishes an event; a later failure triggers a **compensating** action (refund, release stock).
Trade: you lose isolation (half-done orders are observable) and must write/idempotently-handle every
compensation — exactly what the order state machine + notification idempotent consumer do.

**Q: 2PC vs saga in one line?** 2PC = atomic + isolated but blocking, for short txns in one trust domain; saga
= non-blocking + available but eventually-consistent with no isolation, for long-running cross-service flows.

**Common mistake.** Reaching for a distributed transaction (2PC/XA) across microservices — it reintroduces the
coupling and blocking that microservices exist to avoid; or writing a saga without idempotent, actually-tested
compensations.

---

## 15. Full-text search — inverted index + TF-IDF (`shopflow-search`)

**Concept.** To find which documents contain a word without scanning them all, invert the mapping: each
**term → postings list** of the documents that contain it. Boolean queries intersect lists; ranked queries
score with TF-IDF.

**Where in ShopFlow.** `shopflow/shopflow-search`: `InvertedIndex` (`search` ranked, `searchAll` boolean AND).
The product-catalog search box; the structure behind Lucene/Elasticsearch.

**Q: How does a search box return the *best* matches, not just matches?** TF-IDF: `tf·log(N/df)` summed over
query terms. TF rewards repetition within a doc; IDF discounts words common across the corpus — a word in
every doc gets `log(N/N)=0`, so "the"/"sale" can't dominate without a stop-word list. Production uses **BM25**
(tf saturation + length normalisation); plain tf·idf is its `k=∞,b=0` case.

**Q: Why an inverted index instead of scanning or a B-tree on the text column?** A B-tree indexes whole values
for exact/prefix match; it can't answer "contains word X" across free text. The inverted index is built *for*
term membership, and intersecting two short postings lists is far cheaper than scanning the catalog.

**Q: How does search relate to the storage engines?** A Lucene index is immutable **segments that merge** —
the same compaction as `shopflow-lsm`; postings are kept sorted for fast intersection (`shopflow-skiplist`).
Search is a read-optimised LSM with a relevance-scoring read path.

**Q: How would you build the autocomplete / typeahead box?** A **trie** (prefix tree): `shopflow-search`'s
`Autocomplete`. Walking to the prefix node is O(prefix length), and completions hang beneath it independent of
dictionary size (a hash map can't do prefixes; scanning is O(terms)/keystroke). Rank completions by a
**weight** (popularity/sales) and return top-k — production precomputes the top-k *at each node* so a
keystroke is O(prefix + k) with no subtree walk.

**Common mistake.** `LIKE '%word%'` on a SQL column for real search (full scan, no ranking, no relevance);
forgetting IDF, so common words drown the signal; or using `LIKE 'pre%'` for typeahead instead of a trie.

---

## 16. Who's the leader? — Raft leader election (`shopflow-raft`)

**Concept.** A cluster agrees on a single leader via **terms** (a logical clock, ≤1 leader each): a candidate
bumps the term, votes for itself, and needs a **majority**; each node votes **once per term**; a higher term
makes anyone step down. That combination gives **election safety** — at most one leader per term.

**Where in ShopFlow.** `shopflow/shopflow-raft`: `RaftCluster` (election-safety core — terms, RequestVote,
majority, step-down; log replication out of scope). The model behind a k8s `Lease` / etcd leader, and the
"run this `@Scheduled` job on exactly one pod" problem the reconcilers hit (Walks 53/138).

**Q: Why can't two nodes become leader in the same term?** A leader needs a majority and each node votes once
per term, so two leaders would need two overlapping majorities — which must share a voter who only voted once.
Contradiction. That's the whole safety argument.

**Q: What stops an election from looping forever on split votes?** A **randomized** election timeout: on a
tie, one node almost always times out first next round and wins alone before the others wake. Fixed timeouts
would keep colliding.

**Q: Election vs lock vs clock?** Leader election = *who decides* (one leader), distributed lock
(`shopflow-lock`) = *who holds* a resource now, logical clock (`shopflow-clock`) = *what order* events
happened. Different questions; interviewers conflate them.

**Common mistake.** Rolling your own leader election with a timestamp or a single lock key (split-brain when
the network partitions); the point of quorum/terms is that a minority partition *can't* elect a leader.

---

## 17. Tunable consistency — quorums (R + W > N) (`shopflow-quorum`)

**Concept.** Replicate to N nodes; a write waits for W acks, a read for R responses. Force the quorums to
overlap (`R + W > N`) and every read sees the latest acknowledged write — dial R/W to trade latency for
consistency per operation (Cassandra/Riak/DynamoDB).

**Where in ShopFlow.** `shopflow/shopflow-quorum`: `QuorumStore` (`R+W>N` check + read-repair). The middle of
the consistency spectrum: `shopflow-raft` (strong, one leader) → quorum (tunable) → `shopflow-crdt` (eventual).

**Q: Why does R + W > N give strong reads?** Quorum intersection again: a read quorum of R and a write quorum
of W out of N must share ≥1 replica when R+W>N, and that replica has the latest write (take the max version).
It's the same counting argument as Raft's one-leader-per-term.

**Q: Give three useful (N,R,W) tunings.** (3,2,2) balanced default; (3,3,1) fast writes / read-all; (3,1,3)
fast reads / write-all. (3,1,1) is fastest but weak (2 ≯ 3) — may read stale. Also `W>N/2` prevents two
concurrent write quorums.

**Q: What's a sloppy quorum?** Writing to the first N *reachable* nodes during a partition — trades the
overlap guarantee for availability (the CAP choice made explicit). Read-repair + anti-entropy
(`shopflow-merkle`) reconcile afterwards.

**Common mistake.** Assuming "quorum" means strong — only `R+W>N` does; partial/sloppy quorums are eventually
consistent. And thinking higher N alone helps consistency (it's the R+W relationship that matters).

---

## 18. Exactly-once effect — idempotency keys (`shopflow-idempotency`)

**Concept.** Networks retry, so a request can arrive twice. An **idempotency key** makes the *side effect*
happen at most once: run the operation on the first request for a key, cache the result, and **replay** it for
any retry — never re-running.

**Where in ShopFlow.** `shopflow/shopflow-idempotency`: `IdempotencyStore` (new/in-progress/done states, key
reuse guard, TTL). The pattern the services already use — order-placement idempotency (Walk 45), the
`PaymentGateway` per-operation keys (Walk 161), the notification idempotent consumer.

**Q: Client times out on a charge and retries — how do you avoid double-charging?** Idempotency key: the
server runs once per key and returns the cached result on the retry. The three states — new (run), in-progress
(reject the concurrent duplicate, 409), done (replay) — are the whole mechanism.

**Q: Exactly-once delivery vs exactly-once effect?** Kafka can't give exactly-once *delivery* across a network
(it's at-least-once); you get exactly-once *effect* by making the consumer idempotent — dedupe by key so a
redelivery doesn't repeat the side effect. The outbox (`shopflow-wal`) gets the message out reliably; this
stops it acting twice.

**Q: Why scope the key per operation?** One key per logical operation (`orderRef:authorize` vs `:capture`) —
reusing one key across different requests is a bug; Stripe rejects it, and the store flags a fingerprint
mismatch. (Walk 161 fixed exactly this.)

**Common mistake.** Deduping on a natural id that isn't unique per attempt; or never expiring/releasing a key
(a transient failure wedges the client out forever).

---

## The one-line map (for the rapid-fire round)

| "How would you…" | Primitive | Module |
|---|---|---|
| …let replicas edit offline and converge | CRDT (G/PN-Counter, OR-Set) | `shopflow-crdt` |
| …order events without trusting wall-clocks | Lamport / Vector / HLC | `shopflow-clock` |
| …count distinct across shards cheaply | HyperLogLog (mergeable) | `shopflow-sketch` |
| …track p99 latency in bounded memory | DDSketch (relative error) | `shopflow-histogram` |
| …shard without reshuffling / without hot nodes | consistent hashing / bounded-load / Maglev | `shopflow-balance` |
| …rate-limit globally across pods | GCRA / token bucket on Redis | `shopflow-ratelimit` |
| …survive a crash mid-write | write-ahead log (CRC, replay valid prefix) | `shopflow-wal` |
| …stop guessing a concurrency cap | AIMD adaptive limiter | `shopflow-resilience` |
| …route around a *slow* (not just busy) backend | PeakEWMA latency-aware P2C | `shopflow-balance` |
| …decide a peer is dead without a brittle timeout | φ accrual failure detector | `shopflow-resilience` |
| …shed overload by delay, not queue length | CoDel (sojourn-time AQM) | `shopflow-resilience` |
| …absorb a million writes/sec | LSM-tree (memtable + compaction) | `shopflow-lsm` |
| …serve read-heavy OLTP + range scans | B+tree (high-fanout, in-place) | `shopflow-btree` |
| …let reads not block writes + prevent lost updates | MVCC / snapshot isolation | `shopflow-mvcc` |
| …get full serializability under high contention | two-phase locking (+ deadlock detect) | `shopflow-2pl` |
| …commit a transaction atomically across nodes | two-phase commit (vs saga) | `shopflow-2pc` |
| …build a product search box with relevance | inverted index + TF-IDF | `shopflow-search` |
| …suggest completions as the user types | trie autocomplete (top-k by weight) | `shopflow-search` |
| …elect one leader / run on exactly one pod | Raft leader election (terms + quorum) | `shopflow-raft` |
| …dial read/write consistency per operation | tunable quorum (R + W > N) | `shopflow-quorum` |
| …stop a retry from charging twice | idempotency keys (exactly-once effect) | `shopflow-idempotency` |

Every row is real, tested code with a README — say "in my repo, `<module>`…" and give the path.
