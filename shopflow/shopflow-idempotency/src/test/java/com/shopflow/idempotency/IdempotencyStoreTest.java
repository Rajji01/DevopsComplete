package com.shopflow.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

class IdempotencyStoreTest {

    @Test
    void firstCallRunsAndARetryReplaysTheCachedResultWithoutRerunning() {
        var store = new IdempotencyStore<String>(60_000, () -> 0L);
        var runs = new AtomicInteger();
        assertThat(store.execute("k", () -> "charged-" + runs.incrementAndGet())).isEqualTo("charged-1");
        assertThat(store.execute("k", () -> "charged-" + runs.incrementAndGet())).isEqualTo("charged-1"); // replay
        assertThat(runs.get()).isEqualTo(1);        // the side effect ran exactly once
    }

    @Test
    void aConcurrentDuplicateWhileInProgressIsRejected() {
        var store = new IdempotencyStore<String>(60_000, () -> 0L);
        // the operation triggers a second request for the same key before the first finished
        assertThatThrownBy(() -> store.execute("k", () -> store.execute("k", () -> "x")))
                .isInstanceOf(IdempotencyStore.ConflictException.class);
    }

    @Test
    void aFailedOperationReleasesTheKeySoAClientCanRetry() {
        var store = new IdempotencyStore<String>(60_000, () -> 0L);
        assertThatThrownBy(() -> store.execute("k", () -> {
            throw new IllegalStateException("downstream boom");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(store.execute("k", () -> "ok")).isEqualTo("ok");   // retry runs (not replayed)
        assertThat(store.size()).isEqualTo(1);
    }

    @Test
    void reusingAKeyForADifferentRequestIsFlagged() {
        var store = new IdempotencyStore<String>(60_000, () -> 0L);
        assertThat(store.execute("k", "fpA", () -> "r")).isEqualTo("r");
        assertThatThrownBy(() -> store.execute("k", "fpB", () -> "x"))
                .isInstanceOf(IdempotencyStore.MismatchException.class);
        assertThat(store.execute("k", "fpA", () -> "y")).isEqualTo("r");   // same fingerprint replays
    }

    @Test
    void anExpiredKeyRunsAgain() {
        long[] now = {1_000L};
        var store = new IdempotencyStore<String>(5_000, () -> now[0]);
        var runs = new AtomicInteger();
        assertThat(store.execute("k", () -> "v" + runs.incrementAndGet())).isEqualTo("v1");
        now[0] += 4_000;                             // within TTL
        assertThat(store.execute("k", () -> "v" + runs.incrementAndGet())).isEqualTo("v1"); // replay
        now[0] += 2_000;                             // now past the 5s TTL
        assertThat(store.execute("k", () -> "v" + runs.incrementAndGet())).isEqualTo("v2"); // ran again
        assertThat(runs.get()).isEqualTo(2);
    }

    @Test
    void peekReturnsACachedResultOrEmpty() {
        var store = new IdempotencyStore<String>(60_000, () -> 0L);
        assertThat(store.peek("k")).isEmpty();
        store.execute("k", () -> "done");
        assertThat(store.peek("k")).contains("done");
    }

    @Test
    void rejectsBadArgs() {
        assertThatThrownBy(() -> new IdempotencyStore<String>(0, () -> 0L))
                .isInstanceOf(IllegalArgumentException.class);
        var store = new IdempotencyStore<String>(1000, () -> 0L);
        assertThatThrownBy(() -> store.execute(null, () -> "x")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.execute("k", null)).isInstanceOf(IllegalArgumentException.class);
    }
}
