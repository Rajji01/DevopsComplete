# System design: composing the primitives

Topic 13 maps each `shopflow-*` library to the question it answers *in isolation*. The design round asks the
opposite: given a product, **which primitives do you combine, and what do you trade off?** This file walks
five classic design questions and answers each by composing the modules in this repo — so you can say "I'd
use X for this part, here's the file, and here's the knob I'd turn" instead of hand-waving.

> Tip: design round ka asli test "kaunsa primitive, kyun, aur trade-off kya" hai — na ki ratta. Har jagah ek
> module ka naam + ek trade-off bolo. Numbers maango (QPS, read:write, latency SLO) **pehle**, phir design.

Always start by asking: **scale** (QPS, data size), **read:write ratio**, **consistency need** (money vs
soft state), **latency SLO**. The design falls out of those four.

---

## 1. Design a distributed rate limiter
"Limit each user to 100 req/s across a fleet of API pods."

**Compose:**
- **Algorithm** — `shopflow-ratelimit` **GCRA** (or token bucket): O(1) state (one timestamp), exact
  `Retry-After`, bursts to capacity. Token bucket if you want burst, leaky bucket to smooth a fragile
  downstream.
- **Global, not per-pod** — the per-pod resilience4j limiter silently allows `N×limit` across N pods. Put the
  counter in **Redis** (the module's Lua backend) keyed by user, so all pods share one allowance.
- **Shard the keyspace** — route each key to a Redis shard with **consistent hashing** (`shopflow-balance`
  ring/Maglev) so adding a shard moves ~1/N keys, not all.
- **Overload** — when the limiter itself is the bottleneck, shed by delay with **CoDel**
  (`shopflow-resilience`) and fail fast (429/503) rather than queueing.

**Trade-offs / follow-ups:** fail-**open** (allow on Redis outage — availability) vs fail-**closed** (deny —
protection); the module makes this a policy. Per-key hot shard → bounded-load hashing. "Why not a fixed
window?" → boundary bursts (2× at the edge); sliding window / GCRA fix it.

---

## 2. Design a URL shortener (or any "unique id at scale")
"Shorten billions of URLs; redirect in <10ms."

**Compose:**
- **ID generation** — `shopflow-id` **Snowflake** (time-ordered 64-bit, coordination-free per node) or
  **ULID/UUIDv7** if you want lexicographic sort without a node-id registry. Base62-encode it → the short code.
- **Storage** — write-mostly at creation, read-heavy on redirect. Code→URL is a key-value lookup:
  a **B+tree** (`shopflow-btree`) primary index for point lookups, or an **LSM** (`shopflow-lsm`) if ingest
  dominates. Shard by code hash.
- **Read path** — redirects are 99% reads of a small hot set → **cache** (`shopflow-cache`, LRU + TTL) in
  front; guard against **stampede** (the module's single-flight) when a hot code expires.
- **Analytics** — "unique visitors per link" without storing every visitor → **HyperLogLog**
  (`shopflow-sketch`), mergeable across shards.

**Trade-offs / follow-ups:** sortable ids (ULID) help B-tree/LSM locality but leak creation time; random ids
spread load but hurt index locality. Why not an auto-increment? → single point of coordination, doesn't shard.

---

## 3. Design a news feed / "what's trending"
"Show each user a timeline; surface trending items; handle a celebrity with 10M followers."

**Compose:**
- **Fan-out** — fan-out-on-write (push to each follower's cached feed) for normal users; fan-out-on-read
  (pull at query time) for celebrities — the hybrid avoids the 10M-write storm. Feeds live in
  **cache** (`shopflow-cache`).
- **Trending (heavy hitters)** — don't sort all items by count. **Space-Saving / Misra-Gries**
  (`shopflow-stream`) gives top-K in O(K) memory; **Count-Min** (`shopflow-sketch`) for approximate counts
  that never underestimate.
- **Dedup "seen"** — a **Cuckoo filter** (`shopflow-sketch`, deletable) per user to skip already-seen items.
- **Soft counters** (likes/views) — **CRDTs** (`shopflow-crdt` PN-Counter) + **tunable quorum**
  (`shopflow-quorum`, weak R/W) — speed over exactness; `shopflow-merkle` anti-entropy reconciles.

**Trade-offs / follow-ups:** push = fast reads, expensive writes + wasted work for inactive users; pull =
cheap writes, slow reads. Counts are approximate on purpose (error direction matters — Count-Min over-counts,
safe for "is this trending?").

---

## 4. Design product search with autocomplete
"Search-as-you-type suggestions, then relevance-ranked results, over a big catalog."

**Compose:**
- **Typeahead** — `shopflow-search` `Autocomplete` (a **trie**): O(prefix) suggestions ranked by a
  popularity weight (top-k), not alphabetical.
- **Full results** — `shopflow-search` **inverted index** + **TF-IDF** ranking (BM25 in production).
- **Index storage** — the index is immutable **segments that merge** = an **LSM** (`shopflow-lsm`) compaction;
  a per-segment **Bloom filter** (`shopflow-sketch`) skips segments that can't hold a term.
- **Serving** — stateless search nodes behind **PeakEWMA** latency-aware balancing (`shopflow-balance`) so a
  slow (GC-paused) node is avoided, not just a busy one.

**Trade-offs / follow-ups:** near-real-time index (buffer + periodic segment flush) vs instant (expensive);
why not `LIKE '%x%'`? (full scan, no ranking). IDF makes common words self-cancel — no stop-word list needed.

---

## 5. Design a payment ledger / money movement
"Move money between accounts, exactly once, auditable — never lose or double a rupee."

**Compose (strong consistency everywhere — the opposite of the feed):**
- **Correctness model** — double-entry in `ledger-service` (every move = balanced debit+credit); the invariant
  is checked, not assumed.
- **Concurrency** — `shopflow-mvcc` (snapshot isolation) or `shopflow-2pl` (serializable) per row; the ledger's
  `@Version` optimistic lock **is** first-committer-wins. Watch **write skew** (SI) on cross-row invariants
  (a balance check across two rows) → serializable or an explicit lock.
- **Cross-service atomicity** — **not 2PC** (`shopflow-2pc` shows why: blocking coordinator). Use the
  **transactional outbox** + Kafka **saga** (order→payment→ledger) with **compensations** (refund, release).
- **Durability** — the outbox **is a WAL** (`shopflow-wal`): write the event in the same tx as the business
  change, replay on recovery.
- **Exactly-once effect** — Kafka is at-least-once; the idempotent consumer + per-operation idempotency keys
  (Walk 161) dedup so a redelivery doesn't double-charge.
- **Run reconcilers on one pod** — **Raft leader election** (`shopflow-raft`) / a k8s Lease, so the
  `@Scheduled` settlement job doesn't run on every replica.

**Trade-offs / follow-ups:** why give up isolation in the saga? (availability across services; compensations
are the price). Where's the strong line? (inside a service: DB + MVCC/2PL; across services: saga + idempotency).
Money is the one place you **don't** reach for a CRDT or a weak quorum.

---

## The meta-pattern
Three questions decide most of the design:
1. **Money or soft state?** Money → strong (DB, MVCC/2PL, saga, single-writer). Soft → eventual (CRDT, weak
   quorum, approximate sketches).
2. **Read-heavy or write-heavy?** Reads → cache + B-tree + fan-out-on-write. Writes → LSM + fan-out-on-read +
   append/outbox.
3. **Exact or approximate OK?** Approximate buys memory/latency — sketches (HLL, Count-Min, DDSketch) when a
   bounded error is acceptable, and the error *direction* matches the decision.

Every box in a design diagram is one of these primitives with a knob turned. Name the module, name the knob,
name the trade-off — that's the senior answer.
