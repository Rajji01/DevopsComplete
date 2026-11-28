package com.shopflow.idempotency;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * An idempotency-key store — the "exactly-once effect" pattern behind Stripe's {@code Idempotency-Key} header
 * and the dedupe the ShopFlow services rely on (the order placement idempotency of Walk 45 and the
 * per-operation payment keys of Walk 161). It turns an at-least-once, retryable request into one whose
 * <i>side effect</i> happens at most once.
 *
 * <p><b>The problem.</b> A client sends "charge ₹500", the response is lost to a timeout, the client retries.
 * Without a guard the customer is charged twice. The fix: the client attaches a unique <b>idempotency key</b>;
 * the server runs the operation once per key and <i>replays the stored result</i> for any retry of the same
 * key.
 *
 * <p><b>The three states of a key.</b>
 * <ul>
 *   <li><b>New</b> (or expired) → run the operation, cache the result.</li>
 *   <li><b>In-progress</b> → a concurrent request with the same key is still running. Reject it
 *       ({@link ConflictException}, Stripe returns 409) rather than run the side effect twice.</li>
 *   <li><b>Done</b> → return the cached result <i>without</i> re-running the operation (the replay).</li>
 * </ul>
 *
 * <p><b>Key reuse guard.</b> A key is a promise that the request is the same. Reusing one key for a
 * <i>different</i> request (different fingerprint) is a client bug and is rejected
 * ({@link MismatchException}) — the subtlety Walk 161 fixed by scoping keys per operation
 * ({@code orderRef:authorize} vs {@code :capture}).
 *
 * <p><b>TTL.</b> Entries expire after a configurable window so keys can eventually be reused and memory is
 * bounded (Stripe keeps keys ~24h). Time is injected ({@link LongSupplier} of millis) for deterministic tests.
 *
 * @param <R> the operation's result type (the cached response)
 */
public final class IdempotencyStore<R> {

    /** Thrown when a request arrives for a key whose operation is still in progress. */
    public static final class ConflictException extends RuntimeException {
        public ConflictException(String key) {
            super("idempotency key in progress: " + key);
        }
    }

    /** Thrown when a key is reused for a request whose fingerprint differs from the original. */
    public static final class MismatchException extends RuntimeException {
        public MismatchException(String key) {
            super("idempotency key reused with a different request: " + key);
        }
    }

    private enum State { IN_PROGRESS, DONE }

    private final class Entry {
        State state = State.IN_PROGRESS;
        String fingerprint;     // the request signature this key was first used with
        R result;               // set when DONE
        long expiresAt;         // millis
    }

    private final long ttlMillis;
    private final LongSupplier clock;
    private final Map<String, Entry> entries = new HashMap<>();

    public IdempotencyStore(long ttlMillis, LongSupplier clock) {
        if (ttlMillis <= 0) {
            throw new IllegalArgumentException("ttlMillis must be positive");
        }
        this.ttlMillis = ttlMillis;
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** Run {@code operation} at most once per {@code key}; a retry of the same key replays the cached result. */
    public R execute(String key, Supplier<R> operation) {
        return execute(key, null, operation);
    }

    /**
     * As {@link #execute(String, Supplier)}, but also verifies the request {@code fingerprint}: reusing the
     * key with a different fingerprint throws {@link MismatchException}.
     */
    public R execute(String key, String fingerprint, Supplier<R> operation) {
        if (key == null || operation == null) {
            throw new IllegalArgumentException("key and operation must be non-null");
        }
        long now = clock.getAsLong();
        Entry e = entries.get(key);
        if (e != null && e.expiresAt <= now) {   // expired -> treat as new
            entries.remove(key);
            e = null;
        }
        if (e != null) {
            if (fingerprint != null && !Objects.equals(fingerprint, e.fingerprint)) {
                throw new MismatchException(key);
            }
            if (e.state == State.DONE) {
                return e.result;                  // replay — do NOT run the operation again
            }
            throw new ConflictException(key);     // IN_PROGRESS — a concurrent duplicate
        }
        // new key: reserve it IN_PROGRESS, then run
        Entry fresh = new Entry();
        fresh.fingerprint = fingerprint;
        fresh.expiresAt = now + ttlMillis;
        entries.put(key, fresh);
        try {
            R result = operation.get();
            fresh.result = result;
            fresh.state = State.DONE;
            return result;
        } catch (RuntimeException ex) {
            entries.remove(key);                  // failed -> release the key so the client can retry
            throw ex;
        }
    }

    /** The cached result for a completed key, if present and not expired. */
    public Optional<R> peek(String key) {
        Entry e = entries.get(key);
        if (e == null || e.expiresAt <= clock.getAsLong() || e.state != State.DONE) {
            return Optional.empty();
        }
        return Optional.ofNullable(e.result);
    }

    public int size() {
        return entries.size();
    }
}
