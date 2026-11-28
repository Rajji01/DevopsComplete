package com.shopflow.twopc;

import java.util.List;

/**
 * Two-phase commit (2PC) — the classic <b>atomic commit</b> protocol that makes several independent
 * participants (databases, services) agree to commit a single distributed transaction all-or-nothing. It is
 * the <i>distributed-transaction</i> counterpart to this repo's Kafka <b>saga</b> (order → inventory →
 * payment): 2PC keeps real ACID atomicity and isolation across nodes, a saga gives those up for availability.
 *
 * <p><b>The two phases.</b>
 * <ol>
 *   <li><b>Prepare / vote.</b> The coordinator asks every participant to {@code prepare}. Each does all the
 *       work, makes it durable, and votes {@code YES} (I can commit — I'm now <i>prepared</i> and will honour
 *       whatever you decide) or {@code NO} (I can't). A participant that voted YES is <b>in-doubt</b>: it has
 *       given up the right to decide for itself and must wait for the coordinator.</li>
 *   <li><b>Global decision.</b> If <i>every</i> participant voted YES the coordinator decides COMMIT and tells
 *       all to {@code commit}; if <i>any</i> voted NO (or timed out) it decides ABORT and tells all to
 *       {@code abort}. One unanimous decision, applied everywhere → atomicity.</li>
 * </ol>
 *
 * <pre>
 *   coordinator        p1        p2        p3
 *       │──prepare────▶│         │         │
 *       │◀────YES──────│──YES────│──YES────│     all yes
 *       │──commit─────▶│ commit  │ commit  │     → COMMITTED everywhere
 * </pre>
 *
 * <p><b>The blocking problem (2PC's fatal flaw).</b> Suppose the coordinator crashes <i>after</i> participants
 * voted YES but <i>before</i> it sent the decision. Every prepared participant is now in-doubt: it may not
 * unilaterally commit (maybe someone voted NO) nor abort (maybe everyone voted YES), so it <b>blocks</b> —
 * holding its locks — until the coordinator recovers. 2PC is therefore a <i>blocking</i> protocol; 3PC adds a
 * pre-commit phase to avoid it (but assumes reliable timeouts, so it's mostly theoretical), and real systems
 * lean on coordinator recovery logs + manual "heuristic" resolution. This class exposes {@link #prepare} and
 * {@link #decide} separately so a test can stop between them and observe the in-doubt state.
 *
 * <p>No real network — participants are objects and the protocol is synchronous — so behaviour is
 * deterministic; the <i>protocol semantics</i> are the point.
 */
public final class TwoPhaseCommit {

    /** A participant's vote in phase 1. */
    public enum Vote { YES, NO }

    /** The coordinator's global decision. */
    public enum Decision { COMMITTED, ABORTED }

    /** A node that takes part in the transaction. Implementations persist in {@code prepare} before voting. */
    public interface Participant {
        Vote prepare(String txn);
        void commit(String txn);
        void abort(String txn);
    }

    /** Run the whole protocol: prepare everyone, then commit iff all voted YES, else abort. */
    public Decision execute(String txn, List<? extends Participant> participants) {
        boolean allYes = prepare(txn, participants);
        Decision decision = allYes ? Decision.COMMITTED : Decision.ABORTED;
        decide(txn, participants, decision);
        return decision;
    }

    /**
     * Phase 1 only: ask every participant to prepare and collect the votes. Returns true iff all voted YES.
     * After this returns, YES-voters are prepared and <b>in-doubt</b> until {@link #decide} is called — if the
     * coordinator is lost here, they block.
     */
    public boolean prepare(String txn, List<? extends Participant> participants) {
        if (txn == null || participants == null) {
            throw new IllegalArgumentException("txn and participants must be non-null");
        }
        boolean allYes = true;
        for (Participant p : participants) {
            if (p.prepare(txn) == Vote.NO) {
                allYes = false;         // keep asking the rest; the decision is made after all votes are in
            }
        }
        return allYes;
    }

    /** Phase 2 only: deliver the global decision to every participant (idempotent per participant). */
    public void decide(String txn, List<? extends Participant> participants, Decision decision) {
        if (txn == null || participants == null || decision == null) {
            throw new IllegalArgumentException("txn, participants and decision must be non-null");
        }
        for (Participant p : participants) {
            if (decision == Decision.COMMITTED) {
                p.commit(txn);
            } else {
                p.abort(txn);
            }
        }
    }
}
