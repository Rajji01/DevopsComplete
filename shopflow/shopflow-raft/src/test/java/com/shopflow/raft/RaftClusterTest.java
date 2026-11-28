package com.shopflow.raft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class RaftClusterTest {

    @Test
    void anUncontestedCandidateWinsAMajorityAndBecomesLeader() {
        var c = new RaftCluster(5);
        assertThat(c.elect(0)).contains(0);
        assertThat(c.roleOf(0)).isEqualTo(RaftCluster.Role.LEADER);
        assertThat(c.termOf(0)).isEqualTo(1);
        assertThat(c.leaderOf(1)).contains(0);
        assertThat(c.roleOf(1)).isEqualTo(RaftCluster.Role.FOLLOWER);
        assertThat(c.termOf(1)).isEqualTo(1);        // followers adopted the term
    }

    @Test
    void aNodeGrantsAtMostOneVotePerTerm() {
        var c = new RaftCluster(5);
        long term = c.becomeCandidate(0);            // term 1
        assertThat(c.requestVote(1, term, 0)).isTrue();    // node1's first vote this term
        assertThat(c.requestVote(1, term, 2)).isFalse();   // already voted for 0 -> deny node2
        assertThat(c.requestVote(1, term, 0)).isTrue();    // same candidate again is fine (idempotent)
    }

    @Test
    void oneVotePerTermGuaranteesAtMostOneLeaderPerTerm() {
        var c = new RaftCluster(3);
        c.becomeCandidate(0);                        // both campaign in term 1
        c.becomeCandidate(1);
        assertThat(c.requestVote(2, 1, 0)).isTrue(); // node2 backs 0 -> 0 has self+node2 = majority
        c.winElection(0, 1);
        assertThat(c.requestVote(2, 1, 1)).isFalse();// node2 can't also back 1
        assertThat(c.leaderOf(1)).contains(0);       // exactly one leader, safety holds
        assertThat(c.roleOf(1)).isEqualTo(RaftCluster.Role.CANDIDATE);  // node1 never won
    }

    @Test
    void aSplitVoteElectsNoOneUntilAHigherTerm() {
        var c = new RaftCluster(4);                  // even -> split possible
        c.becomeCandidate(0);
        c.becomeCandidate(2);
        c.requestVote(1, 1, 0);                      // 0 gets self + node1 = 2 (not a majority of 4)
        c.requestVote(3, 1, 2);                      // 2 gets self + node3 = 2
        assertThat(c.requestVote(2, 1, 0)).isFalse();// 0 can't poach node2 (voted self)
        assertThat(c.leaderOf(1)).isEmpty();         // nobody won term 1
        // next term: node 0 campaigns alone and sweeps (everyone adopts the higher term and re-votes)
        assertThat(c.elect(0)).contains(0);
        assertThat(c.leaderOf(2)).contains(0);
    }

    @Test
    void aHigherTermMakesALeaderStepDown() {
        var c = new RaftCluster(3);
        assertThat(c.elect(0)).contains(0);          // node0 leader of term 1
        assertThat(c.elect(1)).contains(1);          // node1 campaigns in term 2 and wins
        assertThat(c.roleOf(0)).isEqualTo(RaftCluster.Role.FOLLOWER);   // old leader stepped down
        assertThat(c.termOf(0)).isEqualTo(2);
        assertThat(c.leaderOf(1)).isEmpty();         // term-1 leader is gone
        assertThat(c.leaderOf(2)).contains(1);
    }

    @Test
    void aStaleTermRequestIsRejected() {
        var c = new RaftCluster(3);
        c.becomeCandidate(0);                        // term 1
        c.becomeCandidate(0);                        // term 2
        assertThat(c.requestVote(0, 1, 2)).isFalse();// a term-1 request to a term-2 node -> rejected
    }

    @Test
    void rejectsBadArgs() {
        assertThatThrownBy(() -> new RaftCluster(0)).isInstanceOf(IllegalArgumentException.class);
        var c = new RaftCluster(3);
        assertThatThrownBy(() -> c.becomeCandidate(9)).isInstanceOf(IllegalArgumentException.class);
    }
}
