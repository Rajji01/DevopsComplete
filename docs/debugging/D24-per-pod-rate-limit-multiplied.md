# D24 · The per-user rate limit lets ~5× through — and it got worse every time we scaled

> Skill: distributed rate-limiting debugging (per-instance vs global state). Related mechanism: [`../comprehension/34-rate-limiting/`](../comprehension/34-rate-limiting/); primitive [`../../shopflow/shopflow-ratelimit/README.md`](../../shopflow/shopflow-ratelimit/README.md). Grounded in the real Walk-146 change (order-service's limiter moved to a Redis backend).

---

## Page (symptom)

You configured "**100 requests/second per customer**" on `POST /api/v1/orders` and shipped it. In load tests on a single pod it worked perfectly — a customer hammering the endpoint got `429 Too Many Requests` right at 100 r/s.

In production, abuse reports say a single customer is pushing **~500 r/s** and sailing through. Nobody changed the limit. The only thing that changed: order-service runs **5 replicas** now (HPA scaled it up under load). Worse, the overshoot **tracks the replica count** — when the HPA scaled to 8 during a sale, the effective limit was ~800 r/s. The limiter "works" (you can see it return 429s), it's just letting **N× the configured limit** through, where **N = number of pods**.

**Before details: the limit is enforced correctly on one pod but multiplied by the pod count across the fleet. What does that tell you about where the limiter's counter lives?**

---

## What you can see (signals)

<details>
<summary>Signals available</summary>

- Single pod: a customer is correctly capped at 100 r/s (429 at the boundary). The algorithm is fine.
- Fleet of 5 pods: the same customer gets ~500 r/s before being throttled; effective limit ≈ `100 × replicas`.
- The load balancer spreads a customer's requests across **all** pods (round-robin / least-conn) — each pod sees ~1/5 of them.
- The limiter is an **in-memory** token bucket per pod (e.g. a resilience4j `RateLimiter` or a local `Map<customerId, bucket>`); there is **no shared store** (no Redis).
- Restarting a pod resets its counters; counters are **not** consistent across pods.
- No limit for a customer who happens to be pinned to one pod (sticky sessions) — only spread-out customers overshoot.
</details>

---

## Your move

1. Explain precisely why the effective limit is `configured × pod_count`, using where the counter is stored.
2. Why did it pass the single-pod load test and only break in production — and why does the overshoot grow when the HPA scales up?
3. Give the correct fix and the one property it must have. What does it cost (latency, a new dependency, failure mode)?
4. When the shared store is down, should the limiter **fail open** or **fail closed**? Argue both; which for `POST /orders`?
5. A dev proposes "just divide the limit by the pod count" (set each pod to `100/5 = 20`). Why is that fragile, and when does it break?

---

## Walkthrough

<details>
<summary>Diagnostic tree → root cause → fix</summary>

**Why N× (Q1).** The limiter's **counter lives in each pod's own memory**. The load balancer spreads a customer's requests across all N pods, so each pod sees only ~1/N of them and each enforces the full "100 r/s" against *its slice*. N independent buckets, each allowing 100 → the customer's total allowance is `100 × N`. The limit is enforced **per pod**, not **per customer-across-the-fleet**, because there is no shared view of "how many has this customer done *anywhere*".

**Why single-pod passed, why it grows (Q2).** With one pod, per-pod and global are the same thing, so the test was blind to the bug — a classic "works until you scale horizontally" trap (same family as the per-pod cache or per-pod scheduler). In production the HPA runs 5–8 replicas, so the multiplier appears and **tracks the replica count** — scaling *out* (the thing you do under load, exactly when you most want the limit) makes the breach **worse**. The limit is loosest precisely at peak.

**The fix (Q3).** Move the counter to a **shared store** so all pods decrement one allowance per customer: a **Redis**-backed limiter where check-and-decrement is **atomic** (a Lua script / `INCR`+`EXPIRE`, or GCRA's single compare-and-set on one timestamp). The essential property is a **single source of truth for the count, updated atomically** — otherwise two pods race and you leak again. Cost: every limited request now makes a Redis round-trip (latency + a dependency on Redis's availability), and you must decide the outage policy (Q4). This is exactly what order-service did in **Walk 146**: `OrderRateLimitFilter` with `RL_BACKEND=REDIS` in prod (`shopflow-ratelimit`'s Redis backend), per-customer key; dev stays `LOCAL`. The old per-pod resilience4j limiter was kept only as a coarse per-pod flood cap, layered beneath.

**Fail open vs closed (Q4).** If Redis is down, the limiter can't read the count.
- **Fail open** (allow): availability-first — a limiter outage doesn't take down ordering, but you lose protection (a flood during the Redis outage gets through).
- **Fail closed** (deny/429): protection-first — the limit holds, but a Redis blip now **rejects legitimate orders** (the limiter became a new SPOF in the critical path).
For `POST /orders` (a revenue path), **fail open** is usually right — the rate limiter is a guard rail, not the thing that must be correct for money; a brief loss of throttling is less bad than refusing paying customers. (`shopflow-ratelimit` has a `FailOpenRateLimiter` for exactly this policy; the backstop per-pod cap still limits the worst case.)

**Why "divide by pod count" is fragile (Q5).** Setting each pod to `100/N` only works if (a) you know N, (b) N never changes, and (c) traffic is **evenly** spread. All three fail: the HPA changes N continuously (so the per-pod number is stale the moment it scales), the division doesn't divide evenly (100/3), and load balancers don't spread one customer's bursts perfectly — a customer whose requests briefly favor one pod gets throttled at 20 r/s (false limit) while another slips extra through. You'd be approximating a global counter with a guess that's wrong on every scale event. The counter has to actually be **shared**, not **divided**.

**Root cause:** the rate limiter kept its counter in **per-pod memory**, so horizontal scaling multiplied the effective limit by the replica count — a per-instance-state bug that only manifests at >1 replica and worsens as you scale out.

**Confirm the fix:** with the Redis-backed per-customer limiter, a single customer is capped at 100 r/s **regardless** of replica count (test at 1, 5, 8 pods — same ceiling); scaling out no longer changes the limit; Redis-down exercises the chosen fail-open path (orders still flow, backstop cap engaged).
</details>

---

## Reproduce / test (apne haath se)
```bash
# Show the multiplication, then the fix, with the shopflow stack:
# 1) LOCAL backend (per-pod) + 2 replicas -> one customer exceeds the configured limit:
kubectl -n shopflow scale deploy/order-service --replicas=2
#    hammer POST /api/v1/orders as ONE customer (same JWT sub) and count 2xx before 429s -> ~2x the limit
# 2) Flip to the shared backend (prod overlay already does this): RL_BACKEND=REDIS, REDIS_HOST set
#    repeat the hammer at replicas=2 and replicas=5 -> the 2xx-before-429 ceiling stays flat (global limit)
docker compose -f shopflow/docker-compose.yml up -d redis   # local: point RL_BACKEND=REDIS at it
```
**Proved:** per-pod counters give `limit × replicas`; a Redis-backed atomic counter gives one global limit independent of replica count. (This is the Walk-146 change; the limiter algorithm — token bucket / GCRA — is unchanged, only *where the count lives*.)

## The pattern

- **Per-instance state + horizontal scaling = the limit (or cache, or schedule) is multiplied by the replica count.** The fingerprint: "correct on one pod, N× wrong on N pods, worse when you scale out."
- **A distributed rate limit needs one shared, atomically-updated counter** (Redis Lua / `INCR`+TTL / GCRA on one timestamp) — not a per-pod bucket and not a per-pod bucket divided by N.
- **Scaling out loosens a per-pod limit exactly at peak** — the worst possible time for the guard to weaken.
- **Decide the store-down policy deliberately:** fail-open (availability, lose protection) vs fail-closed (protection, new SPOF). Revenue paths usually fail open with a coarse per-pod backstop.
- **"Divide by pod count" is not a fix** — it's wrong on every HPA event and assumes perfectly even spread.

> Grounded in: ShopFlow's `OrderRateLimitFilter` + `shopflow-ratelimit` Redis backend (Walk 146), comprehension 34 (rate limiting: per-pod vs Redis-global, fail-open vs closed). Same "per-instance state breaks when you scale" family as the per-pod cache and the run-on-every-pod scheduler (D22) — the horizontal-scaling trap.
