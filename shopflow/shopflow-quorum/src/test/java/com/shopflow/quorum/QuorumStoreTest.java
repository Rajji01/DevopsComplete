package com.shopflow.quorum;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class QuorumStoreTest {

    @Test
    void whenRPlusWExceedsNAReadSeesTheLatestWrite() {
        var q = new QuorumStore(3, 2, 2);             // R+W = 4 > 3
        assertThat(q.isStronglyConsistent()).isTrue();
        q.write("v1");
        assertThat(q.read()).isEqualTo("v1");
        q.write("v2");
        assertThat(q.read()).isEqualTo("v2");         // every read overlaps the write quorum
    }

    @Test
    void whenRPlusWDoesNotExceedNAReadCanMissACommittedWrite() {
        var q = new QuorumStore(3, 1, 2);             // R+W = 3, not > 3
        assertThat(q.isStronglyConsistent()).isFalse();
        q.write("v1");                                // durably on 2 of 3 replicas...
        assertThat(q.read()).isNull();                // ...but the read quorum doesn't overlap -> invisible
    }

    @Test
    void readRepairHealsAStaleReplicaInTheReadSet() {
        var q = new QuorumStore(3, 2, 2);
        q.write("v1");                                // replicas 0,1 = v1@1 ; replica 2 = empty
        assertThat(q.replicaVersion(2)).isZero();
        assertThat(q.read()).isEqualTo("v1");         // read set {1,2}: replica 1 fresh, replica 2 stale
        assertThat(q.replicaVersion(2)).isEqualTo(1); // read-repair brought replica 2 up to date
        assertThat(q.replicaValue(2)).isEqualTo("v1");
    }

    @Test
    void strongConsistencyIsAboutTheArithmeticNotTheSplit() {
        assertThat(new QuorumStore(3, 3, 1).isStronglyConsistent()).isTrue();   // read-all, write-one
        assertThat(new QuorumStore(3, 1, 3).isStronglyConsistent()).isTrue();   // read-one, write-all
        assertThat(new QuorumStore(3, 1, 1).isStronglyConsistent()).isFalse();  // fast but weak
        assertThat(new QuorumStore(5, 3, 3).isStronglyConsistent()).isTrue();   // 3+3 > 5
    }

    @Test
    void rejectsBadConfig() {
        assertThatThrownBy(() -> new QuorumStore(0, 1, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new QuorumStore(3, 0, 2)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new QuorumStore(3, 4, 2)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new QuorumStore(3, 2, 2).write(null)).isInstanceOf(IllegalArgumentException.class);
    }
}
