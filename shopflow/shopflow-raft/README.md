# shopflow-raft — Raft leader election

The part of the **Raft consensus** algorithm that makes a cluster agree on a single leader — the answer to
"how does exactly one node (or pod) become the leader?". It's the model behind a Kubernetes **lease**, an
etcd/Consul leader, and the "run this scheduled job on only one pod" problem the ShopFlow reconcilers hit
across pods (Walks 53/138). This module covers the **election-safety core**; log replication is Raft's other
half and is out of scope. Pure Java, deterministic, fully unit-tested.

> Plain library like `shopflow-outbox` — never boots.

---

## Terms = a logical clock with ≤ 1 leader each
Time is divided into numbered **terms**. A node that thinks the leader is gone becomes a **candidate**,
bumps the term, votes for itself, and asks everyone for a vote (RequestVote). Three rules make it safe:

- **One vote per term.** A node remembers `votedFor` for the term and grants **at most one** vote in it.
- **Majority wins.** A candidate becomes leader only with a strict majority (`votes*2 > size`).
- **Higher term wins.** Any node — even a leader — that sees a higher term **steps down** to follower, adopts
  the term, and clears its vote. Stale (lower-term) requests are rejected.

```
term 1:  n0 ──RequestVote(term=1)──▶ n1 ✓   n2 ✓      n0 gets 3/5 votes → LEADER(term 1)
         (n0 votes for itself; n1,n2 had not voted this term)
later:   n3 times out → becomes candidate, term=2 → everyone adopts term 2, old leader steps down
```

## Election safety (the property that matters)
**At most one leader per term.** It falls directly out of the two rules: a leader needs a majority, and each
node votes once per term — so two leaders in the same term would need two overlapping majorities, which must
share at least one node, who only voted once. Contradiction. `leaderOf(term)` enforces this (it throws if two
ever appear).

## Split votes
If two candidates tie and neither reaches a majority, the term elects **no one**. Real Raft breaks the tie
with a **randomized election timeout**: next time, one node almost always starts alone and wins before the
others wake. This model has no timers — *the caller decides who campaigns* — so a test can stage a split vote
and then a clean win in the next term.

## Use it
```java
var cluster = new RaftCluster(5);
Optional<Integer> leader = cluster.elect(0);     // uncontested: node 0 campaigns and wins term 1
// or drive the RPCs by hand to model contention / failures:
long term = cluster.becomeCandidate(3);
boolean granted = cluster.requestVote(/*voter*/1, term, /*candidate*/3);
if (cluster.isMajority(votes)) cluster.winElection(3, term);
```

## Where it fits in shopflow
Several ShopFlow components must run on **exactly one** pod — the ledger/order reconcilers (`@Scheduled`) that
fire on every replica and race (fixed defensively with per-row optimistic locking in Walks 53/138). The
production pattern is a **leader lease** (Kubernetes `Lease` / etcd), and Raft election is how that lease is
decided safely. It complements `shopflow-lock` (a distributed *mutex* — efficiency) and `shopflow-clock`
(logical time): leader election is *who decides*, locks are *who holds*, clocks are *what order*. See
comprehension 32 (distributed locks & fencing) and 25 (correctness models).

## Tests
`RaftClusterTest`: an uncontested candidate wins a majority and becomes leader (followers adopt the term); a
node grants **at most one vote per term** (same candidate idempotent, different candidate denied); one-vote +
majority ⇒ **at most one leader per term** (safety); a **split vote** elects no one until a higher term; a
**higher term makes a leader step down**; a stale (lower-term) request is rejected; bad args rejected.
Mirrored by a standalone JDK-17 harness.
