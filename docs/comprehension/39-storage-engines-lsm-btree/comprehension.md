# 39 · A million writes a second vs a range scan: LSM-trees, B-trees, and why the engine is a choice — comprehension

> Companion notes: [`notes.md`](notes.md) (LSM-vs-B-tree matrix + amplification table + diagrams + where-in-ShopFlow).
> Grounded in ShopFlow's concept libs `shopflow-lsm` (`LsmTree`), `shopflow-btree` (`BPlusTree`), `shopflow-wal` (`WriteAheadLog`), and `shopflow-sketch` (Bloom filter), plus the **real** stores the services use: Postgres (a B-tree + WAL engine) and Kafka (log segments). Cases not in the repo are marked **[NEW]** — reasoned, not claimed.
> Pairs with topic 28 (concurrency control), 30 (replication), 31 (JPA at scale), 20 (the index cliff).

---

## Scenario (read cold)

> *A design review: "Two features — an append-heavy audit/event store taking huge write volume, and an orders table queried by range and point lookup. Pick the storage engine for each and defend the trade." Read once, then answer.*

Every durable store answers the same two questions — *how do writes land on disk* and *how do reads find a key* — and the two dominant answers trade in opposite directions.

**B-tree (update in place).** A B+tree is a shallow, high-**fanout** tree whose nodes are sized to a disk page. A key lives in exactly one place; an update **overwrites that page** (a random write). Lookups walk `~log_fanout(n)` pages — three or four for a billion keys — and because all values live in the **leaves**, which are **linked**, a range scan finds the start leaf and walks the chain. This is what Postgres, MySQL/InnoDB and Oracle use, and it's why ShopFlow's orders/products/ledger tables (on Postgres) get cheap point lookups *and* range scans (`WHERE created_at BETWEEN …`, `ORDER BY`). The cost is that every write is a **random** page write, and the page is usually only ~⅔ full.

**LSM-tree (append, compact later).** A log-structured merge-tree never updates in place. A write goes to a sorted in-memory **memtable**; when it fills, the memtable is flushed **sequentially** as a new immutable **segment** (SSTable). Reads check the memtable, then segments **newest→oldest, stopping at the first hit**. A delete writes a **tombstone** (a marker), since you can't mutate an immutable segment. Periodically **compaction** merges segments, keeping the newest version per key and **purging tombstones**. This is RocksDB, Cassandra, HBase, LevelDB — and it's how Kafka's log and Kafka-Streams' state stores work. Writes are **fast and sequential**; the bill is paid in the background by compaction, and reads may have to consult several segments.

Two numbers decide everything. **Write amplification:** how many times a byte is rewritten — low for a B-tree per write (one page) but LSM compaction rewrites data repeatedly as it merges. **Read amplification:** how many places a read must look — one path for a B-tree, but an LSM may probe every segment for a key that isn't there. LSM tames read amplification with a per-segment **Bloom filter** (`shopflow-sketch`): a point lookup checks the filter first and **skips** segments that provably can't hold the key, so it usually touches one segment. (The error direction matters: a Bloom filter has false positives, never false negatives — it may send you to a segment that doesn't have the key, but it will never make you skip one that does.)

Both engines share one more piece: durability comes from a **write-ahead log**. Before a write is acknowledged, it's appended to a WAL and `fsync`ed; on crash recovery the engine replays the WAL. ShopFlow's `shopflow-wal` models exactly this (`[len][lsn][crc32][payload]` frames, replay stops at the first torn/CRC-failing frame — the crash boundary), and it's the same shape as Postgres's WAL and as the transactional **outbox** (an outbox table *is* a WAL in a DB: the event is durable in the same transaction as the business change, a relay replays it to Kafka).

The choice, then: **range-and-point reads on moderate writes → B-tree** (orders, products); **sustained high-volume appends where reads are mostly recent/point → LSM** (an event/audit log, time-series, a metrics store). Picking the wrong one isn't "slower" — it's write amplification melting your SSDs, or read amplification turning a point lookup into a full-segment scan.

---

## Questions

### A — Literal
1. In an LSM-tree, where does a write go first, and what turns a memtable into a segment? What does a **delete** write, and why can't it just remove the key?
2. State the LSM read path precisely (what's checked, in what order, when it stops). What is a tombstone's effect on a read?
3. What is a B+tree's height in terms of fanout and key count, and why are all values kept in the **leaves**? What does that buy for range scans?

### B — Inference
4. Define write amplification and read amplification. For each engine, say which one is low and which is the problem, and *why* it follows from "append vs update-in-place".
5. A point lookup for a **non-existent** key is the LSM's worst case. Explain why, and exactly how a per-segment Bloom filter fixes it — including why a false positive is acceptable but a false negative would be a correctness bug.
6. Compaction and tombstones: why does a delete-heavy workload make an LSM **slower and bigger** for a while, and what is "Cassandra's tombstone problem" in one sentence?

### C — Trade-off
7. ShopFlow's orders table is on Postgres (a B-tree). If orders became an append-only event stream at 100× the write rate with reads mostly "recent events for this user", would you keep the B-tree or move to an LSM? Defend both the write side and the read side of the choice.
8. Sortable vs random keys (e.g. a ULID/Snowflake id vs a random UUID) interact with the storage engine. For a B-tree *and* for an LSM, what does a time-sortable key help, and what does it hurt?

### D — Transfer / extension
9. **[NEW]** You must build a "search for a product" feature. The index is itself a storage problem: Lucene stores it as immutable **segments that merge**. Map each Lucene piece to an LSM concept, and explain where a Bloom filter and the inverted index (`shopflow-search`) fit on the read path.
10. **[NEW]** A metrics store ingests 500k points/sec, is queried almost always for the **last hour**, and data older than 7 days is dropped. Which engine, which key design, and which single LSM property makes the "drop old data" operation nearly free (vs expensive on a B-tree)?

### E — Spot-the-flaw
11. To "make reads fast", a dev puts the high-write audit-event store on a **B-tree** with an index on every column, reasoning "B-trees have the fastest reads". Under real write volume it falls over — SSD write-latency climbs, p99 ingest spikes, disk fills faster than expected. Explain the chain of cause, name the amplification at fault, and give the right engine + why the "index every column" instinct made it worse.

---

## Model answers

<details>
<summary>A — Literal</summary>

1. A write goes first to the in-memory, **sorted memtable**. When the memtable reaches its size limit it is **flushed sequentially** to disk as a new **immutable segment** (SSTable), and a fresh memtable takes over. A **delete** writes a **tombstone** — a marker that this key is deleted — because segments are **immutable**: you cannot remove the key from an already-written segment, so you shadow it with a newer "deleted" marker and reclaim the space later at compaction.
2. Check the **memtable** first; if absent, scan **segments newest → oldest**, and **stop at the first segment that contains the key** (newest wins, because a newer write shadows an older one). A **tombstone** encountered first means "deleted" → the read **stops and returns not-found**, even if older segments still hold a value.
3. Height ≈ `log_fanout(n)` (fanout = children per node), so a high fanout keeps the tree **shallow** — 3–4 levels for a billion keys — and each node is a disk page, so a lookup is a handful of page reads. All values live in the **leaves** (internal nodes hold only separator keys to route); the leaves are a **linked list**, so a **range scan** finds the start leaf and walks the chain in order — cheap `ORDER BY` / `BETWEEN`.
</details>

<details>
<summary>B — Inference</summary>

4. **Write amplification** = how many times a byte is (re)written to disk per logical write; **read amplification** = how many places a read must consult. **B-tree:** write-amp is low *per write* (overwrite one page) but writes are **random**; read-amp is low (one path). **LSM:** write-amp is the problem — a byte is written once to the memtable/segment, then **rewritten repeatedly by compaction** as segments merge; read-amp is also a risk (a key may be sought across many segments). It follows directly: update-**in-place** touches one location (low read-amp, random write), while **append-then-compact** spreads a key's history across segments (reads must look in several; compaction rewrites them) — you traded write *pattern* (sequential, fast now) for write *volume* (compaction later) and read *fan-out*.
5. A **non-existent** key has no "first hit" to stop at, so the read must consult **every** segment (and the memtable) before concluding "not found" — maximum read amplification. A per-segment **Bloom filter** (`shopflow-sketch`) is checked first: if the filter says "definitely not here" the segment is **skipped** entirely, so a missing key usually touches **zero** segment bodies. A **false positive** (filter says maybe, key isn't there) only costs one wasted segment read — harmless, just slower. A **false negative** (filter says "not here" when it is) would make the engine **skip a segment that holds the key** → return not-found for a key that exists → a **correctness bug**. Bloom filters are chosen precisely because they **never** false-negative.
6. A delete doesn't free space; it **adds** a tombstone, so a delete-heavy workload makes segments **bigger** (both the old value and its tombstone persist) and reads **slower** (they wade through tombstones, and a range scan must read past deleted keys) until **compaction** finally merges the tombstone past the last older version and drops both. **Cassandra's tombstone problem** (one sentence): deletes are deferred, so until compaction catches up the table bloats with tombstones and range queries slow down (or error on tombstone thresholds) reading over deleted data.
</details>

<details>
<summary>C — Trade-off</summary>

7. **Move to an LSM.** *Write side:* 100× write volume as **appends** is exactly the LSM's sweet spot — sequential memtable flushes keep write latency flat where a B-tree would be doing 100× **random** page writes (SSD write-amp, p99 spikes). *Read side:* "recent events for a user" are **point/recent** reads — served from the memtable and the newest segments, with a Bloom filter skipping the rest; you don't need the B-tree's strength (arbitrary range scans across the whole history). If the dominant read were "scan all orders in a date range across all history", the B-tree's linked leaves would argue to stay. Match the engine to the **access pattern**, not to a blanket "reads" or "writes".
8. A **time-sortable** key (ULID/Snowflake) groups recent writes together. **B-tree:** helps — inserts hit the **rightmost** leaf (good locality, less page-split churn) and range-by-time is a contiguous leaf walk; hurts — that rightmost leaf becomes a **write hotspot** (contention on one page). **LSM:** helps — recent keys cluster in recent segments, so "recent" reads touch few segments and time-range scans are segment-local; hurts — it can create **overlapping key ranges** across segments that complicate/raise compaction work, and the hot recent range concentrates load. A **random** key spreads load evenly but destroys locality (B-tree page splits everywhere; LSM reads fan out) — the classic locality-vs-hotspot trade.
</details>

<details>
<summary>D — Transfer / extension</summary>

9. **[NEW]** Lucene → LSM mapping: an in-memory buffer of new docs = the **memtable**; a flushed **Lucene segment** = an SSTable (immutable, written once); **segment merge** = **compaction** (merge smaller segments, drop deleted docs); a **deleted doc** marked in a `.del` file = a **tombstone**; a search reads **across all segments** and merges results = the LSM multi-segment read. A per-segment **Bloom filter** (`shopflow-sketch`) skips segments that can't contain a term; the **inverted index** (`shopflow-search`) is what each segment stores (term → postings), and TF-IDF ranks the merged hits. So "full-text search" is a read-optimised LSM whose read path is term-lookup + relevance scoring — the two libraries compose exactly as in production.
10. **[NEW] Engine: LSM.** **Key design:** prefix the key with time (e.g. `metricId:timestamp` or a time-bucketed segment), so points land time-ordered and "last hour" reads are **segment-local** (newest segments only, Bloom-skip the rest). **The property that makes drop-old nearly free: segments are immutable and time-partitioned, so expiring 7-day-old data is "delete whole old segments" (a file unlink / TTL-compaction), not row-by-row deletion.** On a **B-tree** you'd issue millions of `DELETE`s scattered across the index (random writes, index bloat, vacuum pressure) — expensive; on an LSM with time-ordered segments, old data ages into old segments you simply drop.
</details>

<details>
<summary>E — Spot-the-flaw</summary>

11. "B-trees have the fastest reads" is true *for reads* but ignores the **write** side, and this is a **write-heavy** store. Chain of cause: every audit event is a **random page write** to the table; **an index on every column** means each insert also does a **random write to every one of those indexes** (write amplification multiplied by index count); under real volume that's a storm of random SSD writes → **write latency climbs**, the page cache churns, p99 **ingest** spikes, and the indexes **bloat the disk** faster than the data. The amplification at fault is **write amplification** (made far worse by indexing every column — each index is another B-tree to maintain per write). Right engine: an **LSM** (sequential appends absorb the write volume), with indexes/Bloom filters only on the few fields actually queried. The "index everything" instinct optimises the thing that wasn't the bottleneck (reads) while multiplying the thing that was (write cost) — on a write-heavy store you index **sparingly** and pick an **append** engine.
</details>

---

## Tod ke dekho — Local (dono engines ko code mein dekho)
```bash
# LSM mechanics (memtable -> segments -> compaction, tombstones, read path):
sed -n '1,60p' shopflow/shopflow-lsm/src/main/java/com/shopflow/lsm/LsmTree.java
# B+tree mechanics (high fanout, leaf-copy-up / internal-push-up splits, linked leaves, range scan):
sed -n '1,60p' shopflow/shopflow-btree/src/main/java/com/shopflow/btree/BPlusTree.java
# the WAL both engines rely on for durability (frame + CRC + replay-valid-prefix):
grep -n "force\|crc\|replay\|lsn" shopflow/shopflow-wal/src/main/java/com/shopflow/wal/WriteAheadLog.java
# the Bloom filter that tames LSM read amplification (no false negatives):
grep -n "mightContain\|falsePositive\|no false negative" shopflow/shopflow-sketch/src/main/java/com/shopflow/sketch/BloomFilter.java
# the REAL stores: Postgres is a B-tree+WAL engine (your orders/products/ledger); Kafka is log segments:
grep -rn "FOR UPDATE\|@Index\|created_at" shopflow/*/src/main/resources/db/migration/*.sql | head
# run the module tests to see the behaviour proven (needs JDK 21 / CI):
cd shopflow && ./mvnw -q -pl shopflow-lsm,shopflow-btree test
```
**Proved:** `shopflow-lsm` and `shopflow-btree` model the two engines end-to-end (flush/compaction/tombstone vs split/linked-leaves/range), `shopflow-wal` is the durability log both need, and `shopflow-sketch`'s Bloom filter is the LSM read-path optimisation. The services run on Postgres (B-tree + WAL) — this topic is *why* that's the right engine for orders and what you'd switch to for an event firehose. The `[NEW]` metrics/search cases are reasoned, not in the code.

## Tod ke dekho — Online
Stack chahiye → [`ONLINE-LABS.md`](../ONLINE-LABS.md). B-tree vs seq-scan ko Postgres `EXPLAIN (ANALYZE, BUFFERS)` se dekho (topic 20 ka index cliff); LSM compaction ko RocksDB/Cassandra ke stats (`nodetool tablestats`, SSTable count) se — write-amp aur read-amp counters wahin dikhte hain.
