package com.shopflow.twopc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;

class TwoPhaseCommitTest {

    enum State { INIT, PREPARED, COMMITTED, ABORTED }

    /** A participant that votes a fixed way and records the state the protocol drove it through. */
    static final class RecordingParticipant implements TwoPhaseCommit.Participant {
        private final TwoPhaseCommit.Vote vote;
        State state = State.INIT;

        RecordingParticipant(TwoPhaseCommit.Vote vote) {
            this.vote = vote;
        }

        @Override
        public TwoPhaseCommit.Vote prepare(String txn) {
            state = vote == TwoPhaseCommit.Vote.YES ? State.PREPARED : State.ABORTED;
            return vote;
        }

        @Override
        public void commit(String txn) {
            if (state == State.PREPARED) {   // a participant only commits what it prepared
                state = State.COMMITTED;
            }
        }

        @Override
        public void abort(String txn) {
            if (state != State.COMMITTED) {
                state = State.ABORTED;
            }
        }
    }

    @Test
    void allYesCommitsEveryone() {
        var p1 = new RecordingParticipant(TwoPhaseCommit.Vote.YES);
        var p2 = new RecordingParticipant(TwoPhaseCommit.Vote.YES);
        var p3 = new RecordingParticipant(TwoPhaseCommit.Vote.YES);
        var decision = new TwoPhaseCommit().execute("t1", List.of(p1, p2, p3));
        assertThat(decision).isEqualTo(TwoPhaseCommit.Decision.COMMITTED);
        assertThat(List.of(p1.state, p2.state, p3.state))
                .allMatch(s -> s == State.COMMITTED);
    }

    @Test
    void anyNoAbortsEveryone_includingThoseThatHadPrepared() {
        var p1 = new RecordingParticipant(TwoPhaseCommit.Vote.YES);   // prepared
        var p2 = new RecordingParticipant(TwoPhaseCommit.Vote.NO);    // the veto
        var p3 = new RecordingParticipant(TwoPhaseCommit.Vote.YES);   // prepared
        var decision = new TwoPhaseCommit().execute("t1", List.of(p1, p2, p3));
        assertThat(decision).isEqualTo(TwoPhaseCommit.Decision.ABORTED);
        assertThat(List.of(p1.state, p2.state, p3.state))
                .allMatch(s -> s == State.ABORTED);   // the prepared ones were rolled back too
    }

    @Test
    void theBlockingProblem_participantsAreInDoubtUntilTheDecisionArrives() {
        var tpc = new TwoPhaseCommit();
        var p1 = new RecordingParticipant(TwoPhaseCommit.Vote.YES);
        var p2 = new RecordingParticipant(TwoPhaseCommit.Vote.YES);
        var parts = List.of(p1, p2);

        boolean allYes = tpc.prepare("t1", parts);          // phase 1 only
        assertThat(allYes).isTrue();
        // coordinator "crashes" here — no decide() call. Both are prepared and blocked (in-doubt):
        assertThat(p1.state).isEqualTo(State.PREPARED);
        assertThat(p2.state).isEqualTo(State.PREPARED);     // neither committed nor aborted — stuck, holding locks

        tpc.decide("t1", parts, TwoPhaseCommit.Decision.COMMITTED);  // coordinator recovers, resolves
        assertThat(p1.state).isEqualTo(State.COMMITTED);
        assertThat(p2.state).isEqualTo(State.COMMITTED);
    }

    @Test
    void rejectsNullArgs() {
        var tpc = new TwoPhaseCommit();
        assertThatThrownBy(() -> tpc.prepare(null, List.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tpc.decide("t", List.of(), null)).isInstanceOf(IllegalArgumentException.class);
    }
}
