# D28 · A flash sale on one sold-out SKU makes ALL checkouts fail fast

> Skill: circuit-breaker **failure classification** (what counts as a "failure" vs an expected business outcome). Related mechanism: [`../comprehension/09-resilience4j-circuit-breaker-retry/`](../comprehension/) (resilience); primitive [`../../shopflow/shopflow-resilience/README.md`](../../shopflow/shopflow-resilience/README.md). Grounded in order-service's `InventoryClient` resilience4j config (`application.yml` `resilience4j.circuitbreaker.instances.inventory` + `retry.instances.inventory`) and `InventoryRejectedException` (Walks 2/39/56). Sibling of [D25](D25-breaker-stuck-open.md) — there the breaker *couldn't close*; here it **should never have opened**.

---

## Page (symptom)

A popular item (`SKU-APPLE-15`) goes on a **flash sale** and sells out in 90 seconds. That's expected — inventory-service returns **409 CONFLICT** ("insufficient stock") for every order of that SKU once it's gone, and order-service maps 409 → a clean `REJECTED` order. Fine so far.

Then the pager goes off: `InventoryCircuitOpen` is firing, and **`POST /orders` for *every* SKU** — including items with thousands in stock — starts failing fast with `CallNotPermittedException`. Customers who tried to buy a completely different, well-stocked product get a 503. Inventory-service itself is **perfectly healthy**: its RED dashboards are green, p99 is flat, a direct `curl` to its reservation endpoint is fast and returns a normal 409 for the sold-out SKU and 201 for others.

So: the downstream is up, it's answering correctly, and yet order-service's breaker has tripped and is rejecting healthy traffic. The breaker opened during a **successful** business event (a sellout), not an outage.

**Before details: a breaker tripped while its dependency was healthy the whole time. What is the single most likely cause, and why does a sellout of *one* SKU take down checkout for *all* SKUs?**

---

## What you can see (signals)

<details>
<summary>Signals available</summary>

- `resilience4j_circuitbreaker_state{name="inventory"}` went `closed → open` **exactly** when the flash-sale SKU sold out; `not_permitted` calls then climb for all SKUs.
- `resilience4j_circuitbreaker_calls{name="inventory",kind="failed"}` spiked right before it opened — and the count of "failed" calls matches the count of **409 out-of-stock rejections**, not any 5xx/timeout.
- Inventory-service RED: Rate normal/high, **Errors (5xx) ~0**, Duration flat. It returned a storm of **409s** (a 4xx — a deliberate business answer), zero 5xx.
- order-service logs: many `InventoryRejectedException: Insufficient stock for SKU-APPLE-15`, then `CallNotPermittedException` for orders of *other* SKUs.
- The breaker instance is **one per dependency** (`name = "inventory"`), **not** per SKU — every reserve call for every product flows through the same breaker.
- The sliding window is `COUNT_BASED`, size 10, `failureRateThreshold: 50%`, `minimumNumberOfCalls: 5` — so 3+ "failures" in the last 10 calls can open it.
</details>

---

## Your move

1. The breaker counts "failures." During a sellout, what is order-service's `InventoryClient` call doing — and does resilience4j, by default, consider that a failure?
2. Why does a sellout of **one** SKU open the breaker for **all** SKUs? (What is the breaker keyed on?)
3. Which two resilience4j settings decide whether a thrown exception counts as a breaker failure, and what must they say for an out-of-stock 409 to be *excluded*?
4. Does the same misclassification also hurt the **Retry**? What would a retry of an out-of-stock reserve achieve?
5. Give the fix, and the one-line test that proves a storm of 409s no longer opens the breaker.

---

## Walkthrough

<details>
<summary>Diagnostic tree → root cause → fix</summary>

**What the call does on a sellout (Q1).** `InventoryClient.reserve` turns a 409 into a **thrown** `InventoryRejectedException` (see its `.onStatus(CONFLICT, …)` handler). To resilience4j, a method that **throws** is a failed call *unless you tell it otherwise*. So out of the box, every sold-out 409 is recorded as a circuit-breaker failure — and a flash-sale sellout generates a burst of them. Once ≥50% of the last 10 recorded calls are "failures" (and ≥ `minimumNumberOfCalls`), the breaker **opens**. The dependency never had a problem; the breaker was fed business rejections as if they were outages.

**Why one SKU kills all SKUs (Q2).** The breaker is scoped to the **dependency**, not the resource: `@CircuitBreaker(name = "inventory")` is a single instance shared by every reserve call regardless of SKU. So the failure-rate window mixes *all* products. A single hot sold-out SKU can fill that window with "failures" and open the breaker, after which **every** reserve — even for a fully-stocked product — is rejected with `CallNotPermittedException`. Blast radius: a normal, even desirable, business event (a sellout) becomes a **full checkout outage**. This is the trap — the breaker's job is to protect you from a *sick dependency*, and here it's firing on a *healthy* one answering correctly.

**The two settings (Q3).** Whether a thrown exception counts as a breaker failure is decided by:
- `recordExceptions` — a **whitelist**: if set, *only* these (and subclasses) count as failures; everything else is treated as success.
- `ignoreExceptions` — a **blacklist**: these never count as failure *or* success (the call is excluded from the window entirely).

For an out-of-stock 409 to be excluded, either the record-whitelist must contain only genuine technical failures (timeouts, 5xx) — so `InventoryRejectedException` isn't on it — **or** `InventoryRejectedException` must be on the ignore-list. This repo does **both** (belt-and-suspenders):
```yaml
resilience4j.circuitbreaker.instances.inventory:
  record-exceptions:
    - org.springframework.web.client.ResourceAccessException   # connect/read timeout
    - org.springframework.web.client.HttpServerErrorException  # 5xx
  ignore-exceptions:
    - com.shopflow.order.inventory.InventoryRejectedException  # 409/404 = business answer, NOT a fault
```
With this, a sellout storm of 409s simply isn't in the breaker's window, so the breaker stays **closed** and keeps protecting against the thing that matters — inventory actually being down or slow.

**Retry too (Q4).** Same misclassification bites Retry: if `InventoryRejectedException` were retryable, order-service would retry an out-of-stock reserve 3× — pointless (the answer is deterministic; the stock won't reappear in 200ms), adding load and latency to a request that's already decided. The repo's retry uses a **whitelist** of only transient technical errors:
```yaml
resilience4j.retry.instances.inventory:
  retry-exceptions:
    - org.springframework.web.client.ResourceAccessException
    - org.springframework.web.client.HttpServerErrorException
```
so a 409/404 is thrown straight through on the first attempt — no retry, no breaker hit. **Rule: retry and the breaker should react to *faults*, never to *valid negative answers*.**

**Fix (Q5).** Classify failures correctly: exclude the business-rejection exception from both the breaker (`ignoreExceptions` / keep it off `recordExceptions`) and Retry (keep it off `retryExceptions`). (The repo already ships this correct config — the drill exists to make the *failure mode* legible: if someone later "simplifies" the config by dropping `ignore-exceptions`/the whitelist, this incident returns.) Secondary hardening: if a single hot SKU's behaviour must not affect others at all, scope resources differently (e.g. a bulkhead or per-shard breaker) — but the primary bug is classification, not scoping.

**Root cause:** the circuit breaker was opened by a storm of **business rejections** (out-of-stock 409s → `InventoryRejectedException`) during a flash-sale sellout, because a thrown exception counts as a breaker failure by default. Since the breaker is one-per-dependency (not per-SKU), one sold-out item's rejections filled the failure window and tripped checkout for every product — while inventory-service was healthy the entire time. The fix is **failure classification**: a 4xx business "no" must be excluded from both the breaker window and retries; only timeouts/5xx are faults.

**Confirm the fix:** drive a burst of out-of-stock orders for one SKU and watch `resilience4j_circuitbreaker_calls{kind="failed"}` stay flat and the state gauge stay `closed`, while orders for stocked SKUs keep returning 201 — then separately kill inventory (timeouts) and confirm the breaker *does* still open on real faults.
</details>

---

## Reproduce / test (apne haath se)
```bash
# 1) Drive a flash-sale sellout: order a low-stock SKU past its stock, in a tight loop.
#    Each post-sellout order is a 409 -> REJECTED order (expected business outcome).
for i in $(seq 1 30); do
  curl -s -o /dev/null -w "%{http_code}\n" -X POST localhost:8080/api/v1/orders \
    -H 'Content-Type: application/json' -H "Idempotency-Key: sellout-$i" \
    -d '{"sku":"SKU-LOW","quantity":1}'
done
# 2) With CORRECT config (this repo): 409s don't count as breaker failures ->
#    now order a well-stocked SKU and it still succeeds (201), breaker stays closed:
curl -s -o /dev/null -w "%{http_code}\n" -X POST localhost:8080/api/v1/orders \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: other-sku' \
  -d '{"sku":"SKU-PLENTY","quantity":1}'                       # -> 201
# 3) Prove the breaker still works on REAL faults (not business answers):
kubectl -n shopflow set env deploy/inventory-service BREAK=timeout   # or scale to 0
#    drive a few orders -> timeouts recorded -> breaker opens (this is the behaviour we DO want)
# Metrics: resilience4j_circuitbreaker_calls{name="inventory",kind="failed"} stays ~0 in step 1,
#          climbs in step 3; state gauge 'closed' in 1-2, 'open' in 3.
```
**Proved:** a storm of **business rejections** must not open the breaker (step 1→2 stay healthy), while **genuine faults** still must (step 3 opens it) — the difference is `ignore-exceptions` / `record-exceptions` classification, not the breaker thresholds.

## The pattern

- **A circuit breaker (and retry) must react to *faults*, never to *valid negative answers*.** A 409/404/422 "no" is the dependency working correctly — excluding it is the whole game. By default a thrown exception = a failure, so you must configure `ignoreExceptions` (blacklist) or a `recordExceptions` whitelist of only technical faults.
- **A breaker is scoped to a dependency, not a resource.** One hot/bad *key* (a sold-out SKU, one abusive tenant) can fill the shared failure window and fail-fast *everyone*. If per-key isolation matters, add a bulkhead or per-shard instance — but fix classification first.
- **"Downstream healthy but breaker open" has two families:** it *opened on the wrong signal* (this drill — business rejections miscounted) or it *can't close* (D25 — half-open trials failing on a real path bug). Distinguish by **what the breaker counted as failures**: 4xx business answers vs 5xx/timeouts.
- **A correct config is a load-bearing line.** Dropping `ignore-exceptions` to "simplify" silently re-arms this outage — treat failure-classification config as behaviour, not boilerplate (worth an ArchUnit/config test or a comment that says *why*).

> Grounded in: order-service's `InventoryClient` (`@Retry` + `@CircuitBreaker(name="inventory")`, the `.onStatus(409/404)` → `InventoryRejectedException` handlers) and its `application.yml` resilience4j `record-exceptions`/`ignore-exceptions`/`retry-exceptions` (Walks 2/39/56), plus `shopflow-resilience`'s hand-built breaker (same state machine, inspectable). Sibling of D25 (breaker stuck open) and D18 (the 409-storm, from inventory's side). Pairs with comprehension 09 (resilience).
