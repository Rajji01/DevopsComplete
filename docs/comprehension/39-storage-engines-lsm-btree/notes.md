# 39 · Storage engines — concept notes (LSM vs B-tree, WAL, compaction)

Companion to [`comprehension.md`](comprehension.md). The decision matrix, the amplification table, the diagrams, and where each piece is in ShopFlow.

---

## Kya (what)
A storage engine answers two questions: **how writes land on disk** and **how reads find a key**. Two dominant designs:
- **B-tree (update-in-place):** high-fanout, page-sized nodes; a key lives in one place; updates overwrite a page (random write); reads walk `~log_fanout(n)` pages; values in linked leaves → cheap range scans. *(Postgres, InnoDB, Oracle.)*
- **LSM-tree (append + compact):** writes go to a sorted memtable → flushed as immutable segments; reads scan newest→oldest and stop at the first hit; deletes are tombstones; compaction merges segments. *(RocksDB, Cassandra, LevelDB, Kafka.)*

## Kyu (why it matters)
The engine is a **choice driven by the access pattern**, and the wrong one doesn't just run slower — it burns the disk (write amplification) or turns a point read into a scan (read amplification). The two amplifications pull in opposite directions; you pick which one you can afford.

## Kaise (how) — the LSM pipeline
```
put/delete ─▶ [ memtable ]  sorted, RAM, mutable        (durable first via WAL append+fsync)
                   │ fills up
                   ▼ flush (ONE sequential write)
            [ seg_n ] [ seg_n-1 ] ... [ seg_0 ]          immutable segments, newest ─▶ oldest
                   │ too many segments
                   ▼ compaction (background)
            [ merged segment ]   newest version per key, tombstones purged

read(k):  memtable? ──hit─▶ return (tombstone ⇒ not-found)
          else seg_n, seg_n-1, …  (Bloom filter skips segments that can't hold k)
                   └─ stop at FIRST segment with k  (newest wins)
```

## Kaise (how) — the B+tree
```
                  [ 13 | 30 ]          internal: separator keys only (route)
                 /     |     \
         [5|9]      [13|20]     [30|41]  leaves: values, chained ───▶ (range scan walks the chain)
```
- Insert descends to a leaf; on overflow a **leaf splits (copy the separator up)**, an **internal splits (push the median up)**; a root split grows height → balanced without rotations.

## The decision matrix
| | B+tree (`shopflow-btree`) | LSM-tree (`shopflow-lsm`) |
|---|---|---|
| Write | update **in place**, **random** I/O | **append** to memtable, **sequential** flush |
| Write amplification | low per write (one page) | **high** (compaction rewrites) |
| Read (point) | **1 path**, ~log_fanout(n) | memtable + segments (Bloom-skipped) |
| Read amplification | low | **high** without Bloom filters |
| Range scan | **excellent** (linked leaves) | OK (segment-local if time-keyed) |
| Delete | in place | **tombstone** → space reclaimed at compaction |
| Space | pages ~⅔ full | compaction debt + tombstones |
| Best for | read-heavy, ranges, OLTP | write-heavy ingest, time-series, recent/point reads |
| Real | Postgres, InnoDB, Oracle | RocksDB, Cassandra, HBase, Kafka |

## Amplification — the two numbers
| | write amplification | read amplification | space amplification |
|---|---|---|---|
| what | bytes written ÷ logical bytes | places read must look | disk used ÷ live data |
| B-tree | ~1 page/write (random) | 1 (one path) | ~1.5× (⅔-full pages) |
| LSM | **high** (compaction re-writes) | **high** → tamed by Bloom filter | tombstones + pre-compaction dupes |
Rule: **append engines trade write-amp-later for write-throughput-now; in-place engines trade random-write cost for a single read path.**

## The pieces everything shares
- **WAL (`shopflow-wal`):** append the change + `fsync` **before** ack; replay on recovery, stopping at the first torn/CRC-failing frame (the crash boundary). Same shape as Postgres's WAL and the transactional **outbox** (an outbox table *is* a WAL in a DB).
- **Bloom filter (`shopflow-sketch`):** per-segment membership test on the LSM read path. **No false negatives** (never skips a segment that has the key); false positives only cost a wasted segment read. This is what keeps a missing-key lookup from scanning every segment.

## Tombstones (the delete gotcha)
```
delete x:   memtable/segment gets  x -> <tombstone>     get(x) ⇒ not-found (stops at the tombstone)
compaction: merges x=1 (old) and x=<tombstone> (new) -> both dropped, space reclaimed
```
Until compaction catches up, deletes **cost** space and read time — Cassandra's "tombstone problem"; delete-heavy LSM workloads bloat and slow until merged.

## Keys interact with the engine
- **Time-sortable (ULID/Snowflake):** B-tree → rightmost-leaf locality **but** a write hotspot; LSM → recent-segment locality **but** overlapping ranges raise compaction work.
- **Random (UUIDv4):** even spread **but** destroys locality (B-tree splits everywhere; LSM reads fan out). See topic 33 (id generation).

## Where in ShopFlow
- **Real:** the services run on **Postgres** — a **B-tree + WAL** engine — which is why orders/products/ledger get point lookups *and* range scans cheaply (topic 20's index cliff is a B-tree story; topic 31 is JPA over it). **Kafka** stores the event log as **segments** (LSM-flavoured).
- **Modelled:** `shopflow-lsm` (`LsmTree`) and `shopflow-btree` (`BPlusTree`) are the two engines end-to-end; `shopflow-wal` is the durability log both need; `shopflow-sketch`'s Bloom filter is the LSM read-path optimisation; `shopflow-search` is a read-optimised LSM (Lucene segments merge like compaction).
- **Design use (interview-notes 14):** URL-shortener / event-store / metrics pick LSM; orders/catalog stay B-tree.

## Alternate / adjacent (jaanne layak)
- **Fractal / B-ε trees:** buffer writes in internal nodes → B-tree reads with better write-amp (TokuDB).
- **Leveled vs size-tiered compaction:** leveled (LevelDB) = less space/read amp, more write amp; size-tiered (Cassandra default) = the reverse. The compaction strategy is itself a knob on the two amplifications.
- **Heap + index (Postgres):** the table is a heap; the B-tree **index** points into it — so "B-tree" in Postgres is the *index* structure, and a missing/defeated index → **Seq Scan** (topic 20).

## One-line takeaways
- Engine = **access-pattern choice**, not "fast vs slow".
- **Append (LSM)** = write-throughput now, compaction + read-amp later (Bloom-filter the reads).
- **Update-in-place (B-tree)** = one read path + great ranges, random-write cost.
- **WAL first, always** — durability is an append-and-fsync before ack, for both engines.
- **Tombstones defer, don't delete** — delete-heavy LSM needs compaction to catch up.
