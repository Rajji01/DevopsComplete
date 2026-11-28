package com.shopflow.twopl;

import static com.shopflow.twopl.LockManager.Mode.EXCLUSIVE;
import static com.shopflow.twopl.LockManager.Mode.SHARED;
import static com.shopflow.twopl.LockManager.Result.BLOCKED;
import static com.shopflow.twopl.LockManager.Result.GRANTED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class LockManagerTest {

    @Test
    void sharedLocksAreCompatibleButExclusiveConflicts() {
        var lm = new LockManager<Integer, String>();
        assertThat(lm.lock(1, "a", SHARED)).isEqualTo(GRANTED);
        assertThat(lm.lock(2, "a", SHARED)).isEqualTo(GRANTED);   // many readers
        assertThat(lm.lock(3, "a", EXCLUSIVE)).isEqualTo(BLOCKED); // writer must wait for readers
        assertThat(lm.lock(1, "b", EXCLUSIVE)).isEqualTo(GRANTED);
        assertThat(lm.lock(2, "b", SHARED)).isEqualTo(BLOCKED);    // reader waits for the writer
    }

    @Test
    void sharedUpgradesToExclusiveOnlyWhenAlone() {
        var lm = new LockManager<Integer, String>();
        assertThat(lm.lock(1, "a", SHARED)).isEqualTo(GRANTED);
        assertThat(lm.lock(1, "a", EXCLUSIVE)).isEqualTo(GRANTED); // sole holder upgrades
        assertThat(lm.heldMode(1, "a")).contains(EXCLUSIVE);

        var lm2 = new LockManager<Integer, String>();
        lm2.lock(1, "a", SHARED);
        lm2.lock(2, "a", SHARED);
        assertThat(lm2.lock(1, "a", EXCLUSIVE)).isEqualTo(BLOCKED); // another reader present -> wait
    }

    @Test
    void releasingAHolderUnblocksTheWaiter() {
        var lm = new LockManager<Integer, String>();
        assertThat(lm.lock(1, "a", EXCLUSIVE)).isEqualTo(GRANTED);
        assertThat(lm.lock(2, "a", SHARED)).isEqualTo(BLOCKED);
        lm.release(1);                                             // commit/abort of t1
        assertThat(lm.lock(2, "a", SHARED)).isEqualTo(GRANTED);    // t2 can now proceed
        assertThat(lm.deadlock()).isFalse();
    }

    @Test
    void detectsADeadlockCycleAndClearsItOnVictimRelease() {
        var lm = new LockManager<Integer, String>();
        lm.lock(1, "a", EXCLUSIVE);
        lm.lock(2, "b", EXCLUSIVE);
        assertThat(lm.lock(1, "b", EXCLUSIVE)).isEqualTo(BLOCKED); // t1 waits for t2
        assertThat(lm.lock(2, "a", EXCLUSIVE)).isEqualTo(BLOCKED); // t2 waits for t1  -> cycle
        assertThat(lm.deadlock()).isTrue();
        int victim = lm.deadlockVictim().orElseThrow();
        assertThat(victim).isIn(1, 2);
        lm.release(victim);                                        // abort the victim
        assertThat(lm.deadlock()).isFalse();                       // cycle broken
    }

    @Test
    void twoPhaseLockingRefusesTheInterleavingThatWriteSkewsUnderSnapshotIsolation() {
        // The shopflow-mvcc doctors anomaly under 2PL: TA reads B then writes A; TB reads A then writes B.
        var lm = new LockManager<Integer, String>();
        assertThat(lm.lock(10, "onCallB", SHARED)).isEqualTo(GRANTED);   // TA reads B
        assertThat(lm.lock(20, "onCallA", SHARED)).isEqualTo(GRANTED);   // TB reads A
        assertThat(lm.lock(10, "onCallA", EXCLUSIVE)).isEqualTo(BLOCKED); // TA writes A -> blocked by TB's S
        assertThat(lm.lock(20, "onCallB", EXCLUSIVE)).isEqualTo(BLOCKED); // TB writes B -> blocked by TA's S
        // SI let both commit (write skew); 2PL turns the same schedule into a detectable deadlock -> it is
        // forced to serialize (abort one, let the other finish) instead of producing a non-serializable state.
        assertThat(lm.deadlock()).isTrue();
    }

    @Test
    void rejectsNullArgs() {
        var lm = new LockManager<Integer, String>();
        assertThatThrownBy(() -> lm.lock(null, "a", SHARED)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> lm.lock(1, null, SHARED)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> lm.lock(1, "a", null)).isInstanceOf(IllegalArgumentException.class);
    }
}
