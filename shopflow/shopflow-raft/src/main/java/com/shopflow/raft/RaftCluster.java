package com.shopflow.raft;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Raft <b>leader election</b> — the part of the Raft consensus algorithm that makes a cluster agree on a
 * single leader, and the answer to "how does only one node/pod become the leader?" (a Kubernetes lease, a
 * run-on-exactly-one-pod scheduler — the very race the ShopFlow reconcilers hit across pods in Walks 53/138).
 * This models the <b>election-safety core</b> only (terms, votes, majority); log replication is Raft's other
 * half and is out of scope here.
 *
 * <p><b>Terms are a logical clock.</b> Time is divided into numbered <b>terms</b>, each with at most one
 * leader. A node that suspects the leader is gone starts an election: it becomes a <b>candidate</b>,
 * increments the term, votes for itself, and asks everyone else for a vote (RequestVote). The rules that make
 * it safe:
 * <ul>
 *   <li><b>One vote per term.</b> A node records {@code votedFor} for the current term and grants at most one
 *       vote in it — so two candidates can't both collect a majority.</li>
 *   <li><b>Majority wins.</b> A candidate becomes leader only with votes from a strict majority
 *       ({@code votes*2 > size}). Combined with one-vote-per-term, this guarantees <b>at most one leader per
 *       term</b> (election safety) — two majorities in the same term would have to share a voter, who only
 *       voted once.</li>
 *   <li><b>Higher term wins.</b> Any node (even a leader) that sees a term higher than its own steps down to
 *       follower, adopts the term, and clears its vote. Stale requests (lower term) are rejected.</li>
 * </ul>
 *
 * <p><b>Split votes</b> (two candidates tie, neither reaching a majority) resolve because real Raft uses a
 * <i>randomized</i> election timeout, so next time one node almost always starts alone and wins. This model
 * has no timers — the caller decides who starts an election (who "timed out") — so a test can drive a split
 * vote deterministically and then a clean win in the next term.
 *
 * <p>No real network: an election is synchronous method calls over in-memory node state. The protocol
 * <i>semantics</i> are the point.
 */
public final class RaftCluster {

    public enum Role { FOLLOWER, CANDIDATE, LEADER }

    private static final class Node {
        final int id;
        long currentTerm;
        Integer votedFor;       // candidate voted for in currentTerm, or null
        Role role = Role.FOLLOWER;
        Node(int id) {
            this.id = id;
        }
    }

    private final List<Node> nodes = new ArrayList<>();

    /** A cluster of {@code size} nodes with ids 0..size-1, all followers at term 0. */
    public RaftCluster(int size) {
        if (size < 1) {
            throw new IllegalArgumentException("cluster size must be >= 1");
        }
        for (int i = 0; i < size; i++) {
            nodes.add(new Node(i));
        }
    }

    public int size() {
        return nodes.size();
    }

    /** Transition a node to candidate for a new term: term++, vote for self. Returns the new term. */
    public long becomeCandidate(int nodeId) {
        Node n = node(nodeId);
        n.currentTerm++;
        n.role = Role.CANDIDATE;
        n.votedFor = n.id;
        return n.currentTerm;
    }

    /**
     * The RequestVote RPC: {@code voterId} decides whether to vote for {@code candidateId} in {@code term}.
     * Grants iff the term isn't stale and the voter hasn't already voted for someone else this term.
     */
    public boolean requestVote(int voterId, long term, int candidateId) {
        Node v = node(voterId);
        if (term < v.currentTerm) {
            return false;                       // stale candidate -> reject
        }
        if (term > v.currentTerm) {             // newer term -> step down and reset the per-term vote
            v.currentTerm = term;
            v.votedFor = null;
            v.role = Role.FOLLOWER;
        }
        if (v.votedFor == null || v.votedFor == candidateId) {
            v.votedFor = candidateId;           // first (or same) candidate this term -> grant
            return true;
        }
        return false;                           // already voted for someone else this term
    }

    public boolean isMajority(int votes) {
        return votes * 2 > nodes.size();
    }

    /** Declare {@code nodeId} leader of {@code term} if it is still a candidate in that term. */
    public void winElection(int nodeId, long term) {
        Node n = node(nodeId);
        if (n.role == Role.CANDIDATE && n.currentTerm == term) {
            n.role = Role.LEADER;
        }
    }

    /**
     * Convenience: run a complete, uncontested election for {@code candidateId} — become candidate, collect
     * votes from everyone, and win if a majority grants. Returns the leader id, or empty on no majority.
     */
    public Optional<Integer> elect(int candidateId) {
        long term = becomeCandidate(candidateId);
        int votes = 1;                          // the self-vote
        for (Node other : nodes) {
            if (other.id != candidateId && requestVote(other.id, term, candidateId)) {
                votes++;
            }
        }
        if (isMajority(votes)) {
            winElection(candidateId, term);
            return Optional.of(candidateId);
        }
        return Optional.empty();
    }

    public Role roleOf(int nodeId) {
        return node(nodeId).role;
    }

    public long termOf(int nodeId) {
        return node(nodeId).currentTerm;
    }

    /** The one leader of the given term, if any (there can be at most one — election safety). */
    public Optional<Integer> leaderOf(long term) {
        Integer leader = null;
        for (Node n : nodes) {
            if (n.role == Role.LEADER && n.currentTerm == term) {
                if (leader != null) {
                    throw new IllegalStateException("two leaders in term " + term + " — safety violated");
                }
                leader = n.id;
            }
        }
        return Optional.ofNullable(leader);
    }

    private Node node(int id) {
        if (id < 0 || id >= nodes.size()) {
            throw new IllegalArgumentException("no such node: " + id);
        }
        return nodes.get(id);
    }
}
