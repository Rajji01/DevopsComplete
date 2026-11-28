package com.shopflow.twopl;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * A transaction lock manager implementing <b>two-phase locking (2PL)</b> — the <i>pessimistic</i>
 * concurrency-control scheme, and the counterpart to {@code shopflow-mvcc}'s <i>optimistic</i> snapshot
 * isolation. Where MVCC lets everyone run and checks for conflicts at commit, 2PL makes a transaction
 * <i>acquire a lock before it touches a row</i> and blocks anyone who'd conflict.
 *
 * <p><b>Why "two-phase".</b> Each transaction has a growing phase (it only acquires locks) followed by a
 * shrinking phase (it only releases them). Because every lock is taken before any is released, the moment a
 * transaction holds all its locks (its "lock point") defines an equivalent serial order — which is why 2PL
 * produces <b>conflict-serializable</b> schedules. This class models <b>strong-strict (rigorous) 2PL</b>: a
 * transaction holds <i>all</i> its locks until it commits or aborts ({@link #release}), which also avoids
 * cascading rollbacks — the variant real databases actually use.
 *
 * <p><b>Shared / exclusive locks.</b> Reads take a SHARED lock, writes an EXCLUSIVE one. The compatibility
 * matrix: two SHARED locks coexist (many readers), but anything involving EXCLUSIVE conflicts (a writer is
 * alone).
 * <pre>
 *            held S   held X
 *   want S     ✓        ✗
 *   want X     ✗        ✗
 * </pre>
 *
 * <p><b>The price of pessimism: deadlock.</b> 2PL doesn't prevent deadlock — T1 holds A and wants B while T2
 * holds B and wants A. This manager records a <b>wait-for graph</b> (an edge T→U when T is blocked by a lock
 * U holds) and detects deadlock as a <i>cycle</i> in that graph; the resolution is to abort a victim. This is
 * the exact trade against MVCC: SI never blocks or deadlocks but allows write skew (not serializable); 2PL is
 * serializable but blocks and can deadlock. (See {@code shopflow-mvcc}: the interleaving that silently
 * write-skews under SI <i>deadlocks</i> here, so 2PL is forced to serialize it.)
 *
 * <p>Non-blocking model for determinism: {@link #lock} returns {@link Result#GRANTED} or
 * {@link Result#BLOCKED} rather than parking a thread, and the caller inspects {@link #deadlock()} and
 * retries after a {@link #release}. The <i>semantics</i> are the point — real managers park/notify threads.
 *
 * @param <T> transaction id type
 * @param <K> lockable key / row id type
 */
public final class LockManager<T, K> {

    public enum Mode { SHARED, EXCLUSIVE }

    public enum Result { GRANTED, BLOCKED }

    // key -> (txn -> mode it holds). A txn holds at most one mode per key (upgrade replaces).
    private final Map<K, Map<T, Mode>> holders = new HashMap<>();
    // wait-for graph: waitsFor.get(t) = transactions t is currently blocked behind.
    private final Map<T, Set<T>> waitsFor = new HashMap<>();

    /**
     * Request {@code mode} on {@code key} for {@code txn}. Grants if compatible (updating the wait-for graph
     * to show {@code txn} no longer waits); otherwise records the wait-for edges and returns BLOCKED.
     */
    public Result lock(T txn, K key, Mode mode) {
        if (txn == null || key == null || mode == null) {
            throw new IllegalArgumentException("txn, key and mode must be non-null");
        }
        Map<T, Mode> h = holders.computeIfAbsent(key, k -> new LinkedHashMap<>());
        Mode current = h.get(txn);
        if (current != null) {                       // txn already holds this key
            if (current == Mode.EXCLUSIVE || current == mode) {
                clearWaits(txn);
                return Result.GRANTED;               // already holds an equal-or-stronger lock
            }
            // current == SHARED, requesting EXCLUSIVE -> upgrade (only if no other holder)
            List<T> others = otherHolders(h, txn);
            if (!others.isEmpty()) {
                recordWaits(txn, others);
                return Result.BLOCKED;
            }
            h.put(txn, Mode.EXCLUSIVE);
            clearWaits(txn);
            return Result.GRANTED;
        }
        // fresh request: conflict if any OTHER txn holds an incompatible mode
        List<T> conflicts = new ArrayList<>();
        for (Map.Entry<T, Mode> e : h.entrySet()) {
            if (!e.getKey().equals(txn) && conflicts(mode, e.getValue())) {
                conflicts.add(e.getKey());
            }
        }
        if (!conflicts.isEmpty()) {
            recordWaits(txn, conflicts);
            return Result.BLOCKED;
        }
        h.put(txn, mode);
        clearWaits(txn);
        return Result.GRANTED;
    }

    /** Release every lock held by {@code txn} (commit/abort) and drop it from the wait-for graph. */
    public void release(T txn) {
        for (Map<T, Mode> h : holders.values()) {
            h.remove(txn);
        }
        holders.values().removeIf(Map::isEmpty);
        waitsFor.remove(txn);
        for (Set<T> waiters : waitsFor.values()) {
            waiters.remove(txn);
        }
    }

    /** True if the wait-for graph currently has a cycle (a deadlock). */
    public boolean deadlock() {
        return deadlockVictim().isPresent();
    }

    /**
     * A transaction on a wait-for cycle, to abort to break the deadlock, or empty if there is no cycle. The
     * victim is chosen deterministically (the cycle member found first by the DFS).
     */
    public Optional<T> deadlockVictim() {
        Set<T> visited = new HashSet<>();
        for (T start : waitsFor.keySet()) {
            List<T> cycle = findCycle(start, visited, new LinkedHashMap<>());
            if (cycle != null) {
                return Optional.of(cycle.get(0));
            }
        }
        return Optional.empty();
    }

    /** The mode {@code txn} holds on {@code key}, or empty if it holds no lock there. */
    public Optional<Mode> heldMode(T txn, K key) {
        Map<T, Mode> h = holders.get(key);
        return h == null ? Optional.empty() : Optional.ofNullable(h.get(txn));
    }

    // --- internals ---------------------------------------------------------

    private static boolean conflicts(Mode want, Mode held) {
        return want == Mode.EXCLUSIVE || held == Mode.EXCLUSIVE;   // only S/S is compatible
    }

    private List<T> otherHolders(Map<T, Mode> h, T txn) {
        List<T> out = new ArrayList<>();
        for (T t : h.keySet()) {
            if (!t.equals(txn)) {
                out.add(t);
            }
        }
        return out;
    }

    private void recordWaits(T txn, List<T> blockers) {
        Set<T> edges = waitsFor.computeIfAbsent(txn, t -> new HashSet<>());
        edges.addAll(blockers);
        edges.remove(txn);          // never wait on self (e.g. an upgrade listing self is filtered out already)
    }

    private void clearWaits(T txn) {
        waitsFor.remove(txn);
    }

    /** DFS for a back-edge; returns the cycle's nodes (first = the node the cycle closes on) or null. */
    private List<T> findCycle(T node, Set<T> done, LinkedHashMap<T, Boolean> onStack) {
        if (onStack.containsKey(node)) {
            return new ArrayList<>(List.of(node));   // found a node already on the DFS stack -> cycle
        }
        if (done.contains(node)) {
            return null;
        }
        onStack.put(node, Boolean.TRUE);
        for (T next : waitsFor.getOrDefault(node, Set.of())) {
            List<T> cycle = findCycle(next, done, onStack);
            if (cycle != null) {
                return cycle;
            }
        }
        onStack.remove(node);
        done.add(node);
        return null;
    }
}
