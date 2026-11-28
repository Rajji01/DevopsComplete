package com.shopflow.mvcc;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * A multi-version concurrency-control (MVCC) key-value store at <b>snapshot isolation</b> — the concurrency
 * model under PostgreSQL, MySQL/InnoDB, Oracle and RocksDB transactions. It sits one layer <i>above</i> a
 * storage engine ({@code shopflow-lsm} / {@code shopflow-btree}): the engine decides how versions are laid
 * out on disk, MVCC decides which version each transaction is allowed to see.
 *
 * <p><b>The two rules that define snapshot isolation.</b>
 * <ol>
 *   <li><b>Snapshot reads.</b> A transaction captures a <i>start timestamp</i> when it begins and every read
 *       returns the value <i>committed as of that timestamp</i> — never a newer committed version, never
 *       another transaction's uncommitted write. So readers are never blocked by writers and never see a
 *       torn mid-transaction state. (A transaction also sees its own buffered writes: read-your-writes.)</li>
 *   <li><b>First-committer-wins.</b> On commit, if any <i>other</i> transaction has committed a write to a
 *       key in this transaction's write-set <i>since this transaction started</i>, this one aborts. That is
 *       what prevents the <i>lost update</i> anomaly — two transactions can't both read-modify-write the same
 *       row and have one silently clobber the other.</li>
 * </ol>
 *
 * <pre>
 *   T1.begin()@0   reads x=1            writes x=2  commit@1  OK
 *   T2.begin()@0   reads x=1 (snapshot) writes x=3  commit    ABORT  (x changed since T2 started)
 * </pre>
 *
 * <p><b>What SI does NOT give you: serializability.</b> Because the conflict check only looks at the
 * <i>write-set</i>, two transactions that read overlapping data but write <i>disjoint</i> keys both commit —
 * the <b>write-skew</b> anomaly. Classic example: two on-call doctors, invariant "at least one on call". Both
 * read {A=on, B=on}, each decides it's safe to go off (the other covers), each writes only its <i>own</i>
 * row, both commit — and now nobody is on call, a state no serial order could produce. SI permits it;
 * PostgreSQL's SERIALIZABLE (SSI) layers read-dependency tracking on top to catch exactly these. This store
 * models plain SI, and {@code MvccStoreTest} demonstrates the anomaly so you can explain it.
 *
 * <p>Timestamps are a single logical counter (no wall-clock), so behaviour is deterministic. Not intended for
 * real concurrency (no internal locking around the commit check); it models the <i>semantics</i>, which is
 * what the interview is about.
 *
 * @param <K> key type
 * @param <V> value type
 */
public final class MvccStore<K, V> {

    /** A committed version's payload: a value, or a tombstone (a committed delete). */
    private static final class Entry<V> {
        final V value;
        final boolean tombstone;
        private Entry(V value, boolean tombstone) {
            this.value = value;
            this.tombstone = tombstone;
        }
        static <V> Entry<V> of(V value) {
            return new Entry<>(value, false);
        }
        static <V> Entry<V> tombstone() {
            return new Entry<>(null, true);
        }
    }

    // per key: committed versions keyed by commit timestamp (sorted)
    private final Map<K, TreeMap<Long, Entry<V>>> versions = new HashMap<>();
    private long commitClock;   // last assigned commit timestamp; also the latest snapshot available

    /** Begin a transaction; it reads a snapshot as of now (the latest committed timestamp). */
    public Transaction begin() {
        return new Transaction(commitClock);
    }

    /** A transaction: buffers its writes locally and installs them atomically at commit (if it wins). */
    public final class Transaction {
        private final long startTs;
        private final Map<K, Entry<V>> writes = new HashMap<>();   // local, uncommitted
        private boolean finished;

        private Transaction(long startTs) {
            this.startTs = startTs;
        }

        public long startTimestamp() {
            return startTs;
        }

        /** Read-your-writes, else the snapshot version committed as of {@link #startTs}. */
        public Optional<V> get(K key) {
            ensureActive();
            if (writes.containsKey(key)) {
                Entry<V> e = writes.get(key);
                return e.tombstone ? Optional.empty() : Optional.of(e.value);
            }
            return readSnapshot(key, startTs);
        }

        public void put(K key, V value) {
            ensureActive();
            if (key == null || value == null) {
                throw new IllegalArgumentException("key and value must be non-null");
            }
            writes.put(key, Entry.of(value));
        }

        public void delete(K key) {
            ensureActive();
            if (key == null) {
                throw new IllegalArgumentException("key must be non-null");
            }
            writes.put(key, Entry.tombstone());
        }

        /**
         * Commit under first-committer-wins: abort if any key we wrote has a committed version newer than our
         * start timestamp. Returns true on commit, false on abort (write-write conflict / lost-update guard).
         */
        public boolean commit() {
            ensureActive();
            finished = true;
            if (writes.isEmpty()) {
                return true;                       // read-only transactions never conflict
            }
            for (K key : writes.keySet()) {
                TreeMap<Long, Entry<V>> vs = versions.get(key);
                if (vs != null && !vs.isEmpty() && vs.lastKey() > startTs) {
                    return false;                  // someone committed this key after we started -> abort
                }
            }
            long ct = ++commitClock;               // winners get a fresh, higher commit timestamp
            for (Map.Entry<K, Entry<V>> w : writes.entrySet()) {
                versions.computeIfAbsent(w.getKey(), k -> new TreeMap<>()).put(ct, w.getValue());
            }
            return true;
        }

        /** Discard the transaction's buffered writes. */
        public void rollback() {
            finished = true;
            writes.clear();
        }

        private void ensureActive() {
            if (finished) {
                throw new IllegalStateException("transaction already committed or rolled back");
            }
        }
    }

    /** The value of {@code key} committed at or before {@code ts}, or empty (missing or committed-deleted). */
    private Optional<V> readSnapshot(K key, long ts) {
        TreeMap<Long, Entry<V>> vs = versions.get(key);
        if (vs == null) {
            return Optional.empty();
        }
        Map.Entry<Long, Entry<V>> floor = vs.floorEntry(ts);   // newest version with commitTs <= ts
        if (floor == null) {
            return Optional.empty();
        }
        Entry<V> e = floor.getValue();
        return e.tombstone ? Optional.empty() : Optional.of(e.value);
    }
}
