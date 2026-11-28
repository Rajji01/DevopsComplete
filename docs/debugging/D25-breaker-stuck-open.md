# D25 · Orders fail fast long after inventory recovered — the breaker won't close

> Skill: circuit-breaker tuning (open/half-open/closed state machine). Related mechanism: [`../comprehension/09-resilience4j-circuit-breaker-retry/`](../comprehension/) (resilience); primitive [`../../shopflow/shopflow-resilience/README.md`](../../shopflow/shopflow-resilience/README.md). Grounded in order-service's `InventoryClient` resilience4j config (Walks 39/56) and the `InventoryCircuitOpen` alert (Walks 2/91).

---

## Page (symptom)

Inventory had a **90-second blip** (a slow deploy). The circuit breaker in order-service correctly tripped **OPEN** and `POST /orders` started failing fast with `CallNotPermittedException` instead of hanging — good. Inventory has now been **healthy for 10+ minutes** (its own dashboards are green, direct `curl` to inventory is fast and 200).

But order-service is **still** failing fast — new orders keep getting `CallNotPermittedException`, the `InventoryCircuitOpen` alert is still firing, and the breaker's state gauge still reads `open` (or flips `open → half_open → open` every few seconds). Restarting order-service pods clears it for a bit, then it trips again. The downstream is fine; the breaker just **won't settle closed**.

**Before details: the dependency is healthy but the breaker won't close. What are the two distinct ways that can happen, and what single signal distinguishes them?**

---

## What you can see (signals)

<details>
<summary>Signals available</summary>

- `resilience4j_circuitbreaker_state{name="inventory"}` reads `open`, or oscillates `open ↔ half_open` on a ~`waitDurationInOpenState` period.
- `resilience4j_circuitbreaker_calls{kind="not_permitted"}` is still incrementing (calls rejected without being attempted).
- Inventory's own RED metrics are healthy; a direct call from a debug pod to inventory succeeds fast.
- The breaker config: `slidingWindowType: COUNT_BASED`, `slidingWindowSize: 10`, `failureRateThreshold: 50%`, `waitDurationInOpenState: 60s`, `permittedNumberOfCallsInHalfOpenState: 5`, `minimumNumberOfCalls: 10`.
- When it goes half-open, the trial calls **fail** — and the trace shows they fail on a **timeout to a DNS name that no longer resolves** (inventory's Service was renamed in the same deploy), *not* on inventory being slow.
- Order volume is **low** right now (post-incident), so few calls flow through the breaker.
</details>

---

## Your move

1. Walk the breaker state machine: what must happen for OPEN → HALF_OPEN → CLOSED, and where is it getting stuck?
2. Two root-cause families fit "downstream healthy but breaker open." Name both; which does the half-open trace point to?
3. Why does **low traffic** after the incident make this worse / slower to recover?
4. Give the fix for the actual root cause here, and separately the config changes that make the breaker recover gracefully in general.
5. A dev sets `waitDurationInOpenState: 5s` and `failureRateThreshold: 90%` to "make it recover faster." What does that break?

---

## Walkthrough

<details>
<summary>Diagnostic tree → root cause → fix</summary>

**State machine (Q1).** CLOSED → (failure rate ≥ threshold over the window) → **OPEN** (fail fast, no calls) → (after `waitDurationInOpenState`) → **HALF_OPEN** (allow `permittedNumberOfCallsInHalfOpenState` trial calls) → if those trials **succeed** → CLOSED; if any/enough **fail** → back to **OPEN**. It's stuck at the **HALF_OPEN → CLOSED** edge: it keeps reaching half-open but the **trial calls fail**, so it re-opens forever.

**Two families, which one (Q2).**
- **(a) The breaker can't *see* recovery** — half-open trials keep failing because they're hitting a **genuinely still-broken path**. Here the half-open trace shows the trials fail on a **stale DNS name / renamed Service**, not on inventory being slow. So "inventory recovered" is true of inventory, but order-service is calling the **wrong address** — the breaker is correctly reporting that *its* calls still fail. The breaker isn't the bug; it's the messenger.
- **(b) The breaker is mis-tuned** so it can't gather enough evidence to close (see Q3). The distinguishing signal is **what the half-open trial calls fail on**: a real downstream error (tune the breaker / fix downstream) vs an error in *how order-service calls it* (DNS, URL, auth, TLS). The trace says **(a)** — a config/addressing bug the breaker is faithfully surfacing.

**Why low traffic hurts (Q3).** `minimumNumberOfCalls: 10` means the breaker won't compute a failure rate (to close *or* to make an informed decision) until it has seen 10 calls in the window; `permittedNumberOfCallsInHalfOpenState: 5` needs 5 trial calls to evaluate half-open. Post-incident traffic is low, so it can take a long time to accumulate those calls — the breaker sits half-open with too few samples, and a single failing trial (on the DNS issue) re-opens it before healthy calls can prove recovery. Sparse traffic = slow, noisy breaker decisions.

**Fix (Q4).**
- **Root cause here:** fix the **addressing** — point `InventoryClient` at the correct Service DNS (the renamed Service / updated `INVENTORY_URL`). The breaker then sees half-open trials **succeed** and closes on its own. (This is a deploy/config bug, like D09's blanket-401-after-IdP-change and D48/Walk-48 main-vs-master — the breaker just made it loud.)
- **Graceful recovery in general:** keep `waitDurationInOpenState` modest (e.g. 10–30s, not 60s) so it probes sooner; consider **TIME_BASED** sliding window for steady low traffic; ensure the **half-open trial** itself has a sane timeout so a hung trial doesn't wedge the evaluation; and alert on `not_permitted_total` **rate** (Walk 40/91 pattern), not just the state gauge, so "breaker stuck open" pages with its blast radius.

**Why 5s / 90% is wrong (Q5).** `waitDurationInOpenState: 5s` makes the breaker **hammer a still-sick dependency** every 5 seconds — it barely gives the downstream room to recover and can keep it down (the breaker exists to *stop* pounding a failing service). `failureRateThreshold: 90%` means it only opens when **9 of 10 calls fail** — so a dependency that's failing 70% of calls (badly degraded, causing cascading latency) never trips the breaker at all, and threads pile up waiting on it. You've made the breaker both **too eager to retry** and **too reluctant to trip** — the opposite of its job. The right values balance *detect fast enough to protect* against *don't flap / don't pound*.

**Root cause:** the breaker was stuck in an OPEN ⇄ HALF_OPEN cycle because its half-open **trial calls genuinely kept failing** — not because inventory was down, but because a Service rename in the same deploy left order-service calling a **stale DNS name**. The breaker correctly refused to close on calls that really were failing; the bug was the addressing, which the breaker surfaced.

**Confirm the fix:** after correcting the Service DNS, the next half-open window's trial calls succeed, the breaker transitions HALF_OPEN → CLOSED, `not_permitted` stops incrementing, the state gauge reads `closed`, and `InventoryCircuitOpen` resolves — without restarting pods.
</details>

---

## Reproduce / test (apne haath se)
```bash
# Trip the breaker, then show it only closes when the trial calls actually succeed:
# 1) Break the address order-service calls (simulate the renamed Service):
kubectl -n shopflow set env deploy/order-service INVENTORY_URL=http://inventory-WRONG:8080
#    drive a little order traffic -> breaker opens, then flaps open<->half_open (trials fail on DNS)
kubectl -n shopflow logs deploy/order-service | grep -i "CallNotPermitted\|half_open\|UnknownHost"
# 2) Fix the address:
kubectl -n shopflow set env deploy/order-service INVENTORY_URL=http://inventory:8080
#    next half-open window -> trials 200 -> state gauge goes 'closed', not_permitted stops, alert clears
```
**Proved:** a breaker won't close while its *own* calls keep failing; it closes only when half-open trials succeed — so "breaker stuck open, downstream healthy" is almost always a **how-we-call-it** bug (DNS/URL/auth/TLS), with the breaker as the honest messenger.

## The pattern

- **Breaker stuck OPEN ⇄ HALF_OPEN = the half-open trial calls are still failing.** Read *what they fail on*: a real downstream error (fix/tune downstream) vs an error in how you call it (DNS, URL, auth, TLS — a deploy/config bug).
- **The breaker is usually the messenger, not the culprit.** "Downstream is healthy but the breaker is open" → check *your* path to it, not the breaker first.
- **Low traffic makes a breaker slow and noisy** (`minimumNumberOfCalls` / half-open trials starve for samples); consider TIME_BASED windows and modest wait durations.
- **Mis-tuning cuts both ways:** too-short `waitDurationInOpenState` pounds a sick dependency; too-high `failureRateThreshold` never trips on a partial failure. Balance detect-fast against don't-flap/don't-pound.
- **Alert on the `not_permitted` *rate*, not just the state gauge** (Walk 40/91) so a stuck breaker pages with its blast radius.

> Grounded in: order-service's `InventoryClient` resilience4j breaker (Walks 39/56), the `InventoryCircuitOpen` alert + `not_permitted` metric (Walks 2/91/40), and `shopflow-resilience`'s hand-built breaker (the same state machine, inspectable). Pairs with D09 (config-change-after-deploy surfaced downstream) and the resilience stack.
