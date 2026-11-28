# 40 · Consensus & the consistency spectrum — concept notes

Companion to [`comprehension.md`](comprehension.md). The spectrum, the one proof that powers it, the decision table, and where each piece is in ShopFlow.

---

## Kya (what)
When state is replicated, you choose **how much the nodes agree before a client sees an answer**. Three points on a spectrum:
- **Strong / single-leader (consensus — Raft):** one elected leader orders all writes → linearizable, one history.
- **Tunable / leaderless (quorum — Dynamo):** N replicas, W acks per write, R per read; `R+W>N` ⇒ reads see the latest write; dial per operation.
- **Eventual / coordination-free (CRDT):** every replica writes locally, converges via a join (commutative/associative/idempotent); always available, no single order.
- **Underneath all:** **logical clocks** (Lamport/Vector/HLC) order events without trusting wall-clocks.

## Kyu (why)
The spectrum *is* the system-design vocabulary. An interviewer asking "how do your replicas stay consistent?" wants you to **place the feature on this axis** and name the mechanism + cost — not recite one algorithm. Money sits at the strong end; soft counters at the eventual end; "who is primary" needs true consensus.

## The one proof: quorum intersection
```
Any two "big enough" subsets of N nodes share ≥ 1 member.
  Raft : "big enough" = majority  → two leaders need two majorities → shared voter → but 1 vote/term → ≤1 leader/term
  Quorum: write=W, read=R, R+W>N  → read set ∩ write set ≠ ∅ → the shared node has the latest write → read sees it
  W > N/2                          → two write quorums overlap → concurrent conflicting writes can't both pass unseen
```
Same theorem, three uses. Memorise it — it's the backbone of consensus, quorum reads, and split-brain prevention.

## The spectrum (left = available/eventual, right = consistent/strong)
```
  CRDT (shopflow-crdt)      Quorum (shopflow-quorum)         Raft / consensus (shopflow-raft)
  ├───────────────────────────────┼───────────────────────────────────┤
  always writable, converges   dial R/W per call (R+W>N = strong)   one leader, linearizable
  no order, intermediate state  read-repair heals; sloppy = AP      majority write, brief unavailability on failover
  carts, likes, presence        carts/sessions/telemetry            config, metadata, "who is primary"
                       [ money lives here → strong only ]──────────────▶
```

## Decision table
| Need | Point | Mechanism | ShopFlow module | Cost |
|---|---|---|---|---|
| Exactly one value cluster-wide (leader, membership) | strong | Raft leader election | `shopflow-raft` | majority round-trip; failover unavailability |
| Tunable freshness per op, high write volume | tunable | quorum `R+W>N` | `shopflow-quorum` | stale if `R+W≤N`; conflict handling |
| Available under partition, soft counts/sets | eventual | CRDT join-merge | `shopflow-crdt` | no single order; intermediate state |
| Order events without wall-clocks | — | Lamport / Vector / HLC | `shopflow-clock` | vector = O(nodes) state |
| Money / invariant that must never break | strong | single-writer DB / consensus | `ledger-service` / Raft | throughput funnel; no eventual |

## CAP, concretely
Under a **partition** you must choose: **CP** (Raft, strong quorum) keeps consistency by refusing writes on the **minority** side (unavailable there); **AP** (CRDT, sloppy quorum) stays writable everywhere and reconciles later (eventually consistent). There is no "neither" during a partition — the only question is which you sacrifice, and *where*.

## Logical clocks (the ordering layer)
| Clock | Gives | Can't | Use |
|---|---|---|---|
| **Lamport** | a total order consistent with causality (`a→b ⇒ L(a)<L(b)`) | detect concurrency (converse false) | deterministic tie-break |
| **Vector** | exact `BEFORE/AFTER/EQUAL/CONCURRENT` | cheap (O(nodes) state) | conflict detection (Dynamo siblings) |
| **HLC** | compact wall-clock-close **and** causal timestamp | — | MVCC / LWW ordering (CockroachDB) |

## Split-brain (the classic trap — E-tier / D22)
A **single lock key with a TTL and no fencing** is **not** consensus: a GC pause/partition longer than the TTL yields **two holders**. Consensus guarantees (a) a **minority can't** win (majority vote), and (b) a **monotonic term/fence** so a stale old leader's writes are **rejected**. Fix: real leader election (`shopflow-raft`) or a lease **with a fencing token** the resource checks (`shopflow-lock`), never an unfenced key for a money-critical singleton.

## Where in ShopFlow
- **Modelled:** `shopflow-raft` (election safety), `shopflow-quorum` (R+W>N + read-repair), `shopflow-crdt` (G/PN-Counter, OR-Set), `shopflow-clock` (Lamport/Vector/HLC).
- **Real:** the services keep **money strong** (`ledger-service` single-writer DB + `@Version`); Kafka/outbox give effectively-once via idempotency (topic 25), not distributed consensus in the app; run-on-one-pod needs leader election (the D22 lesson).
- **Design (interview-notes 14 §5):** money → strong; feed counters → eventual; "primary for shard" → consensus.

## One-line takeaways
- Place the feature on the **strong ↔ eventual** axis first; then name the mechanism and its cost.
- **Quorum intersection** powers consensus, quorum reads, and split-brain prevention — one argument.
- **Minority can't decide** — that's how both Raft and strong quorums avoid split-brain (CAP: sacrifice availability on the minority side).
- **Lamport orders, vector detects concurrency, HLC does both compactly.**
- **Money never goes eventual**; a single lock key is never consensus.
