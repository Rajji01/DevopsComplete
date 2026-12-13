# D29 · CI is red on every image build, but all the tests are green

> Skill: reading a CI failure correctly (which *job*, which *step*) + supply-chain CVE-scan triage (fixable-vs-unfixable, LTS-vs-latest, documented accepts). Related: [`D26`](D26-terraform-drift.md) (IaC/pipeline), the repo's `.github/workflows/shopflow.yml` image jobs + `.trivyignore`. Grounded in a **real incident on this repo** (Walks 202–203, Dec 2026): a code push went red on all five `Image <service>` jobs while every test job stayed green.

---

## Page (symptom)

You push a small, well-tested change (it touched two modules; you added unit tests; they pass locally). CI comes back **red**. The PR check list shows:

- ✅ `Unit + integration tests` — green
- ✅ `Schema vs real Postgres` — green
- ✅ `Lint`, `Validate K8s`, `Terraform`, `k6 compiles` — all green
- ❌ `Image order-service` — **failure**
- ❌ `Image inventory-service`, `Image payment-service`, `Image notification-service`, `Image ledger-service` — **all failure**

So: **every image build failed, identically, but the code compiles and every test passes.** Your change only touched two of the five services' code. Panic says "my change broke the build." Is it?

**Before details: your tests pass but all 5 image jobs fail. What is the single most useful question to answer first, and does the evidence point at your change?**

---

## What you can see (signals)

<details>
<summary>Signals available</summary>

- All **5** `Image <service>` jobs fail; **all** non-image jobs (tests, schema, lint, validate, terraform) pass.
- Your change touched only 2 of the 5 services' source — yet all 5 images fail, including services you never touched.
- The GitHub **Actions jobs API** (`/actions/runs/{id}/jobs`) shows per-step conclusions **without needing log access**: 4/5 failed at step **"Scan image (fail on fixable HIGH/CRITICAL CVEs)"**; 1 failed at the **"Build (load locally for scanning)"** step.
- The scan step is Trivy: `severity: HIGH,CRITICAL`, `ignore-unfixed: true`, `exit-code: 1`, with a `trivyignores: .trivyignore` list of triaged accepts.
- All 5 services share **one Dockerfile** and **one runtime base image** (`eclipse-temurin:21-jre-alpine`).
- The job logs themselves need auth (HTTP 403 unauthenticated), so you cannot read the exact CVE id without a token / `gh` / running Trivy locally.
- A Dependabot branch already exists proposing to bump the base image **21-jre-alpine → 24-jre-alpine**.
</details>

---

## Your move

1. "My tests pass but all images fail" — what does the *combination* rule in and out about your code?
2. The jobs API gives step conclusions without log auth. Which step failed, and what does that single fact tell you?
3. The gate says "fail on **fixable** HIGH/CRITICAL." What does "fixable" (`ignore-unfixed: true`) imply about where the fix lives?
4. Dependabot offers 21 LTS → 24 (non-LTS). Is taking it the right fix? How do you decide between bumping the base, pinning it, and suppressing the CVE?
5. You can't read the exact CVE id from your environment. What do you do — and what do you *not* do?

---

## Walkthrough

<details>
<summary>Diagnostic tree → root cause → fix</summary>

**The combination (Q1).** A compile/test regression fails the **`test`** job first, and it would hit only the service(s) you changed — not all five images while tests stay green. "All 5 images fail + all tests pass + 4 of the 5 services are code you never touched" is the signature of a **shared-infrastructure** failure, not your diff. The five images share one Dockerfile and one base image; that shared thing is the suspect. **Your change is exonerated by the shape of the failure**, before you read a single log.

**Which step (Q2).** Don't start with logs — start with the **jobs API**, which returns each step's conclusion without log-download auth. Here 4/5 failed at **"Scan image (fail on fixable HIGH/CRITICAL CVEs)"**. That one fact reframes everything: this is not "the build broke," it's "the image **scanner** rejected the base image." The 1 job that failed at the *build* step is a **transient** (a parallel base-image pull flaking under rate-limit/network) — a red herring; the persistent signal is the scan.

**"Fixable" (Q3).** `ignore-unfixed: true` means Trivy only fails on CVEs that have a **fix available upstream** — it won't fail you for a vuln nobody has patched yet. So the gate firing means: *a newly-published HIGH/CRITICAL in the base image, and a patched version exists somewhere.* The only question is **where** the fix is — a newer patch of your current major line, or only a newer major.

**Bump vs pin vs suppress (Q4).** Check the **authoritative source** (the registry's tags API), not a search engine:
- If your rolling base tag is **behind** the newest patch of your line → bump/pin to the newest patch (fix stays in your LTS line). Also beware a **stale layer cache** serving an old base (an explicit tag changes the cache key and forces the patched pull).
- If you are **already on the newest** patch of your line and it *still* fails → the fix exists only in a **newer major** (here: the CVE is fixed in Java 24, no backport to the Java 21 line — which is exactly why Dependabot proposed 21→24).
- In that last case, jumping to the newer major **just to pass a scanner** is usually the *wrong* fix: you'd ship a **non-LTS runtime** (shorter support, more churn) for a demo/portfolio app. The right fix is a **documented, time-boxed suppression** (`.trivyignore`) with the CVE id, severity, *why there is no fix in your line*, the bounded-risk rationale, and a *remove-when* (next LTS / a backport). That is a conscious accept, not a blanket mute — new CVEs still fail.

In the real incident: the Docker Hub tags API showed `21-jre-alpine` was **already** the newest (`21.0.13.1_2`), and it still failed → JDK-level CVE, no 21 fix → the LTS-clean resolution is a `.trivyignore` accept, **not** the non-LTS bump. (An earlier attempt to pin `21-jre-alpine-3.24` was *disproven and reverted* once the API showed the base was already newest — re-verify a fix the moment it doesn't take.)

**Can't read the CVE id (Q5).** The suppression needs the **exact** CVE id, and you can only get it from the scanner's output (the Actions log — auth-walled — a token/`gh`, or `trivy image <ref>` locally). What you do: get the id from one of those, then write the documented accept. What you **do not** do: **guess a CVE id into `.trivyignore`** to make CI green. A suppression file is a security control; a fabricated or wrong id either suppresses nothing (still red) or silently mutes the wrong thing. **Leave the gate red and honest — with the precise unblock written down — rather than green it on a guess.**

**Root cause:** a newly-published, upstream-fixable HIGH/CRITICAL CVE in the shared runtime base image `eclipse-temurin:21-jre-alpine`, fixed only in a newer Java major (24) with no backport to the Java 21 LTS line — so the image CVE gate fails every service's image regardless of application code. Not the pushed change (proven by: tests green + all 5 images fail + 4 are untouched services + the failing step is the scanner, not build/test).

**Confirm the fix:** with the CVE id, add the `.trivyignore` accept (id + severity + no-21-fix rationale + bounded-risk note + remove-when); the scan passes it (while still failing any *new* CVE), images go green, Java stays on 21 LTS. If/when a 21 backport ships (the rolling base rebuilds) or you move to the next LTS, delete the line.
</details>

---

## Reproduce / test (apne haath se)
```bash
# See which STEP failed, without log-download auth (the key move):
#   GET /repos/{owner}/{repo}/actions/runs/{run_id}/jobs  -> each job's steps[].conclusion
# Confirm you're already on the newest base patch (authoritative, not a web search):
#   GET https://hub.docker.com/v2/repositories/library/eclipse-temurin/tags?name=21-jre-alpine
#   -> if the rolling tag's last_updated == the newest patch, a still-failing scan = no fix in your line
# Read the actual CVE (needs auth OR local Docker):
trivy image --severity HIGH,CRITICAL --ignore-unfixed eclipse-temurin:21-jre-alpine
# Then the LTS-clean accept (NEVER a guessed id):
#   echo "CVE-XXXX-NNNNN  # HIGH; fixed only in Java 24, no 21 backport; bounded risk; remove at next LTS" >> .trivyignore
```
**Proved:** the failing *step* (scan, not build/test) + the registry tags API together tell you it's an environmental base-image CVE with no fix in your major line — a triage decision, not a code fix — and the suppression must carry the *real* CVE id.

## The pattern

- **Read the failure shape before the logs.** "All N images fail + tests green + services you didn't touch also fail" ⇒ shared infrastructure (base image / registry / scanner), not your diff. The jobs API gives per-step conclusions *without* log auth — use it to find *which step* first.
- **"Fixable" CVE = a patch exists somewhere; your job is to find *where*.** Newer patch of your line (bump/pin, beware stale layer cache) vs only a newer major (don't ship non-LTS to dodge a scanner → documented `.trivyignore` accept instead).
- **Verify a base-image fix against the registry's tags API, not a search engine** — and tear down your own hypothesis the moment the re-run doesn't go green (a pin that changes nothing means you were already on that content).
- **A `.trivyignore` entry is a security control, not a mute button.** It names the *real* CVE (from the scanner's output), says *why there's no fix in your line*, bounds the risk, and has a remove-when. **Never guess an id to get green** — a red-but-honest gate beats a green-but-fabricated one.
- **One transient in a batch is a red herring.** 4/5 failing at the scan and 1 at the build step = the scan is the real cause; the lone build failure is a flaky parallel pull.

> Grounded in: the real Walk 202–203 incident on this repo — `.github/workflows/shopflow.yml` image jobs (Trivy `ignore-unfixed` gate), `.trivyignore` (Walk-12 triaged accepts), the single shared `shopflow/Dockerfile` base `eclipse-temurin:21-jre-alpine`, and the Docker Hub tags API check that proved the base was already newest. Pairs with D26 (IaC/pipeline state) as the supply-chain/CI member of the drill set.
