# D27 · After the inventory outage, 50k orders are stuck FAILED and draining for hours

> Skill: reconciler capacity / drain-rate debugging (steady-state vs incident burst). Related mechanism: [`../comprehension/04-limbo-reconciler/`](../comprehension/) (limbo/reconciler), [`../comprehension/26-scaling-100x-bottlenecks/`](../comprehension/26-scaling-100x-bottlenecks/) (throughput ceilings). Grounded in order-service's `@Scheduled` reconciler + the order state machine (`FAILED → reconciler(grace) → CANCELLED`) and the `orders_stuck` gauge/alert.

---

## Page (symptom)

Inventory had a 20-minute outage. Orders placed during it couldn't reserve stock, so they correctly went to **`FAILED`** (money never moved — safe to auto-cancel after a grace period, per topic 04). Inventory is **back now**, and the reconciler is supposed to sweep `FAILED` orders and move them to `CANCELLED` (releasing any hold, notifying the customer).

But **three hours after** inventory recovered, there are still **tens of thousands of orders in `FAILED`**, and the backlog is draining **slowly** — the stuck-orders gauge is falling, but at a crawl. Customers whose orders failed during the outage are still seeing "processing" and opening tickets. Nothing is **broken** — no errors, the reconciler is running, orders *are* moving to `CANCELLED` — it's just **way too slow**. The outage was 20 minutes; the cleanup is taking all afternoon.

**Before details: the reconciler works correctly and throws no errors, yet can't catch up. What single ratio determines whether it ever catches up, and what are its two factors?**

---

## What you can see (signals)

<details>
<summary>Signals available</summary>

- `orders_stuck{state="FAILED"}` (gauge) spiked to ~50k during/after the outage and is now **decreasing linearly and slowly**.
- The reconciler is `@Scheduled(fixedDelay=30s)` and processes a **batch of 100** stuck orders per run (a `LIMIT 100` query), single-threaded, one pod effectively doing the work.
- Drain rate ≈ 100 orders / 30s ≈ **200/min ≈ 12k/hour**. Backlog 50k ⇒ ~4 hours. The math matches the observed crawl.
- No errors; each reconcile is a short, correct transaction. CPU/DB are **not** saturated — the reconciler is **idle most of each 30s window** (it does 100 then sleeps).
- Running more order-service pods did **not** speed it up (and briefly caused a few `OptimisticLockException`s before the per-pod race guard skipped them — Walks 53/138).
- Normal days: a handful of stuck orders, drained instantly — nobody ever noticed the reconciler's throughput.
</details>

---

## Your move

1. Give the ratio that decides whether a reconciler catches up, its two factors here, and compute the drain time.
2. Why did this never show up before, and why is an **incident** exactly when a steady-state-sized reconciler fails?
3. Adding pods didn't help and caused lock exceptions. Why — what is the reconciler's real concurrency model, and what would need to change for pods to share the work?
4. Give the fixes, cheapest-first, and the one that changes the *scaling* model (not just the constant). What's the risk of "just set batch = 50,000"?
5. A dev proposes auto-cancelling **CONFIRMED/PAID** stuck orders too, "to drain faster". Why is that a dangerous category error, and what does topic 04 say about it?

---

## Walkthrough

<details>
<summary>Diagnostic tree → root cause → fix</summary>

**The ratio (Q1).** A reconciler catches up iff its **drain rate ≥ the arrival rate of stuck work** (and to clear a backlog, drain rate must exceed it). Drain rate = **batch size × runs per unit time** = `100 × (60/30) = 200/min = 12k/hr`. Backlog 50k ⇒ `50,000 / 12,000 ≈ 4.2 hours`. The two factors are **batch size** and **frequency**; here both are tuned for a trickle, so the product is tiny relative to an incident backlog.

**Why only during an incident (Q2).** In steady state, stuck orders arrive a few at a time, far below 200/min, so the reconciler drains them **instantly** and sits idle — its throughput was never tested. An **incident** converts a 20-minute outage into a **burst** of ~50k `FAILED` orders arriving almost at once; now the backlog hugely exceeds what a trickle-sized reconciler can move, and the under-provisioned drain rate becomes visible as hours of limbo. **A reconciler sized for the steady state has no headroom for the burst the incident creates** — and incidents are precisely when you most need it to be fast (customers already had a bad experience).

**Why pods don't help (Q3).** The reconciler's query is `… WHERE state='FAILED' … LIMIT 100` with **no work-partitioning** — every pod's scheduler fires and they all try to reconcile the **same** 100 rows, colliding (the `OptimisticLockException`s), and the per-pod race guard (Walks 53/138) makes the losers **skip**, so you still get ~one pod's worth of useful work. To make pods **share** the work you need **claim-based** draining: `SELECT … FOR UPDATE SKIP LOCKED LIMIT 100` (exactly the `shopflow-outbox` relay pattern) so each pod grabs a **different** 100 rows and they drain in parallel instead of fighting over the same batch. (Or elect one pod — `shopflow-raft` — and make *it* fast; but parallel claim scales better for a big backlog.)

**Fixes, cheapest-first (Q4).**
- **Constant tweaks (fast, bounded):** raise batch (100 → 1,000) and/or shorten `fixedDelay` (30s → 5s). Drain rate `1000 × 12/min = 12k/min = 720k/hr` → 50k clears in minutes. Cheap, but still single-pod and still a *fixed* ceiling.
- **Catch-up / adaptive loop:** when a run fills its batch (backlog present), **loop immediately** instead of sleeping the full delay — the reconciler speeds up under backlog and idles when caught up (self-pacing, like CoDel/AIMD's spirit).
- **Changes the scaling model:** **`FOR UPDATE SKIP LOCKED`** claim-based draining across pods, so throughput scales with replicas — the HPA can then throw pods at a backlog. This is the one that removes the fixed ceiling.
- **Risk of `batch = 50,000`:** one giant transaction locks/updates 50k rows, holds a connection and locks for a long time (D17 pool starvation, D21 lock contention), bloats WAL, and if it fails the **whole** batch rolls back and retries — you've turned a throughput problem into a long-transaction outage. Drain in **bounded batches, more often / in parallel**, never one mega-transaction.

**The category error (Q5).** `FAILED`/`PENDING` are states where **no money moved**, so auto-cancelling them is safe (topic 04). `CONFIRMED`/`PAID` are states where money **might have / has** moved — auto-cancelling them to "drain faster" risks **cancelling an order the customer paid for** (or double-refunding), a **correctness/financial** bug, not a throughput win. Topic 04's rule: a state where money may have moved is **alerted on, never auto-cancelled** — a human (or a payment-aware saga step) resolves it. Speeding up the drain must stay **within the safe-to-auto-cancel states**; you never buy throughput with correctness on the money path.

**Root cause:** the reconciler's **drain rate** (batch × frequency = ~200/min, single-pod, no work partitioning) was provisioned for the **steady-state trickle**, so an incident's **burst** of ~50k `FAILED` orders vastly exceeded it — correct but far too slow. Adding pods didn't help because the batch query isn't claim-partitioned, so pods fought over the same rows.

**Confirm the fix:** after claim-based draining (`FOR UPDATE SKIP LOCKED`) + a larger bounded batch + catch-up looping, the 50k backlog drains in **minutes**, the `orders_stuck` gauge drops sharply, adding pods now **increases** throughput (parallel claims, no lock collisions), and steady-state behaviour is unchanged (idles when empty).
</details>

---

## Reproduce / test (apne haath se)
```bash
# Induce a backlog by failing inventory, placing orders, then restoring inventory and watching the drain:
kubectl -n shopflow scale deploy/inventory-service --replicas=0     # force reservations to FAIL
#   fire a few hundred orders (loop the POST /api/v1/orders from D06/D18) -> they go FAILED
kubectl -n shopflow scale deploy/inventory-service --replicas=2     # inventory back; reconciler starts draining
#   watch the gauge fall at ~batch/interval:
#   curl -s localhost:8081/actuator/prometheus | grep orders_stuck
# See the reconciler's batch + schedule, and the claim query it SHOULD use (the outbox pattern):
grep -rn "Scheduled\|LIMIT\|FAILED\|PESSIMISTIC\|SKIP LOCKED" shopflow/order-service/src/main/java | head
grep -n "SKIP LOCKED\|PESSIMISTIC_WRITE\|-2" shopflow/shopflow-outbox/src/main/java/com/shopflow/outbox/OutboxRepository.java
```
**Proved:** drain rate = batch × frequency; a trickle-sized reconciler can't absorb an incident burst, and only claim-partitioned (`SKIP LOCKED`) draining lets pods share the backlog. Correctness stays bounded to the money-safe states (topic 04).

## The pattern

- **A reconciler catches up iff drain rate ≥ arrival rate.** Drain rate = **batch × frequency**; size it for the **incident burst**, not the steady-state trickle.
- **Incidents create bursts; steady-state sizing has no headroom for them** — and that's exactly when the cleanup must be fast.
- **Parallelism needs claim-partitioning** (`FOR UPDATE SKIP LOCKED`), not just more pods — otherwise replicas fight over the same batch (optimistic-lock collisions, D18) and you get one pod's throughput.
- **Drain in bounded batches, faster / in parallel — never one mega-transaction** (long txn → pool/lock/WAL blowup, D17/D21).
- **Buy throughput only within money-safe states.** `FAILED`/`PENDING` auto-cancel; `CONFIRMED`/`PAID` alert-and-human (topic 04) — never speed up the drain by auto-cancelling states where money may have moved.

> Grounded in: order-service's `@Scheduled` reconciler + the order state machine (`FAILED → reconciler → CANCELLED`, STATE §1), the `orders_stuck` gauge/alert, the `shopflow-outbox` `FOR UPDATE SKIP LOCKED` claim pattern, and the per-pod race guard (Walks 53/138). Pairs with topic 04 (limbo), 26 (throughput ceilings), and D17/D18/D21 (the long-txn / lock / pool failure modes to avoid while fixing it).
