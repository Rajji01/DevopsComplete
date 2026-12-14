# Self-walk log: reviewing my own project like a senior engineer

A *self-walk* is walking through your own project the way a reviewer or interviewer would: read every file, ask "why is this here, what breaks it, what would production do differently", and then **fix what you find**. This log records the walks done on this repo, what they found, and what changed. Read it before an interview: these findings are exactly the follow-up questions you will get, and every one has a story now.

> Tip: Khud ka code todna sabse sasta learning hai. Jo bug tum khud pakadte ho, woh interview mein "war story" ban jaata hai.

## How to do your own self-walk (checklist)

1. **Run everything first.** Tests, the compose stack, one real request flow. A walk over code that doesn't run is fiction.
2. **Read in request order**, not file order: entry point → controller → service → repository → DB → downstream call. Write down every assumption the code makes.
3. **Ask the five production questions** at every step: What if this is slow? What if this fails halfway? What if two of these run at once? What if this is called twice? What does an attacker do here?
4. **Check the boring files**: Dockerfile, manifests, CI, alert rules. Most production incidents hide there, not in Java.
5. **Verify claims against reality.** A comment that says "atomic" is a claim. Prove it with a test or a query plan.
6. **Fix or write it down.** Every finding becomes either a commit or an honest line in the notes ("known gap: ..."). Never a silent TODO.
7. **Re-run everything.** Then re-read the diff adversarially: what would make CI reject this?

---

## Walk 1: the first ShopFlow build (Oct 1, 2026)

Scope: the original two services, learning manifests in `Devops/` and `microservice01/`.

| Found | Why it mattered | Fix |
|---|---|---|
| Tests were commented out; `${TESTING_PROPERTY}` had no default so the app could not start outside Docker | A service you cannot run locally never gets tested | Property defaults, MockMvc tests restored |
| Helper service ClusterIP hard-coded in Java (`10.100.13.14`) | IPs change on every redeploy; config belongs outside the code | Env var with service-DNS default |
| `/api/m4` returned `"null host port is …"` | Sloppy string building reaches users | Fixed |
| Downstream call had no timeout, returned `null` on failure | A hung dependency hangs every request thread → cascading failure | 2s/5s timeouts, 503 with a problem body |
| `containerPort: 80` on a service listening on 8081 | Probes and Services target the wrong port | Corrected |
| emptyDir demo ran `sleep` instead of the app | The endpoint it was meant to demonstrate could never work | `exec java -jar` after writing the file |
| `openjdk:17-jdk-alpine` base image (never a real GA tag), root user, JAR copied from host | Unreproducible, insecure image | Multi-stage build on Temurin, non-root |
| 128Mi memory limit for Spring Boot | Guaranteed OOMKilled | 256Mi request / 512Mi limit + probes |
| No CI at all | Nothing stops a broken push | GitHub Actions: tests, docker build, kubeconform |

## Walk 2: production review of ShopFlow (Oct 4, 2026)

Scope: `shopflow/` after the first production-style version. Two independent review passes over code and notes, then fixes.

| Found | Why it mattered | Fix |
|---|---|---|
| Optimistic-lock conflict (`@Version`) surfaced as **500** | A client double-clicking "cancel" saw a server error for a normal race | `OptimisticLockingFailureException` → 409 "Concurrent modification"; `@WebMvcTest` slice proves it |
| Two retries of the same `orderRef` racing in inventory: loser got 409, and order-service mapped every 409 to "insufficient stock" → order **REJECTED although stock was reserved** | Status codes must mean exactly one thing per endpoint; a retry must never change the outcome | Loser now returns the winner's reservation (201); 8-thread test, stock moves once |
| Deployments set `spec.replicas` while an HPA also managed it | Every `kubectl apply`/GitOps sync reset the count → scale-down on each deploy | Removed `replicas`; HPA `minReplicas` is the floor |
| Dev overlay: 1 replica + PDB `minAvailable: 1` | `kubectl drain` can never evict the pod | Dev patches PDB to `maxUnavailable: 1` |
| NetworkPolicies restricted ingress only | A compromised pod could call anything, including the internet | Default-deny egress + DNS, explicit egress per service |
| `DB_POOL_SIZE` 10 × HPA max 10 pods × 2 services = 200 > Postgres `max_connections` 100 | Autoscaling would have taken the database down at peak | Pool 5 per pod, `max_connections=200` (300 on RDS) |
| `InventoryCircuitOpen` alert on the `state="open"` gauge with `for: 1m` | The breaker cycles open → half_open every 10s, so the alert could never fire | Alert on `rate(not_permitted_calls_total) > 0 for 2m` (metric name verified in the Resilience4j jar) |
| Prod overlay used `:latest` | Not traceable, not rollback-able | CI `deploy-manifests` job pins the git SHA into the overlay |
| Validation docs named the wrong exception (`MethodArgumentNotValidException`) | With `@Size` on a header parameter, Spring 6.1+ throws `HandlerMethodValidationException` for the whole method | Notes corrected; both handlers exist |
| Notes' kubectl/Terraform snippets that would fail if pasted | Wrong commands in revision material teach wrong habits | Every snippet re-checked |

## Walk 3: adding the "real production" layer (Oct 4, 2026)

Scope: what a senior would ask next: "how do other services learn about an order?", "who can call this?", "how do you run it on AWS?". Added, then walked:

| Added | Self-walk question it answers | Where |
|---|---|---|
| Transactional outbox + Kafka relay | "You save the order and then call Kafka. What if Kafka is down between the two?" (dual-write problem) | `order-service/.../outbox`, `V2__outbox.sql` |
| `notification-service` idempotent consumer + DLT | "Kafka is at-least-once. How do you avoid two emails? What about a poison message?" | `notification-service/` |
| JWT resource server (Keycloak / Cognito) | "Who is allowed to call POST /orders?" | `order-service/.../security` |
| Redis cache-aside with eviction on every stock change | "Products are read 1000× more than written. Why hit Postgres every time? And how do you avoid serving stale stock?" | `inventory-service` `@Cacheable` / `@CacheEvict` |
| Rate limiter → 429 | "What protects the DB from a flash-sale burst before the HPA reacts?" | `OrderController.create` |
| OpenTelemetry tracing, Tempo/Loki/Alloy, traces ↔ logs | "An order is slow. Which of the three services is the problem?" | parent `pom.xml`, `monitoring/` |
| Virtual threads | "Blocking IO everywhere. Why not reactive?" (Java 21 answer) | `spring.threads.virtual.enabled` |
| Terraform for AWS (VPC, EKS, ECR, RDS, ElastiCache, MSK, Cognito, IRSA, GitHub OIDC) | "Where does prod run, and how does a pod get AWS credentials without keys?" | `infra/terraform/aws/` |
| Prod overlay on managed services, External Secrets, ALB | "Why run Postgres/Kafka in the cluster in prod?" | `k8s/overlays/prod/` |
| Jenkinsfile, Argo CD Applications | "We use Jenkins / Argo here, not GitHub Actions." | `shopflow/Jenkinsfile`, `shopflow/argocd/` |

Walk 3 findings while building (fixed before commit):
- `TransactionTemplate` instead of a `@Transactional` helper: calling an annotated method from the same class bypasses the proxy and would silently run **without** a transaction, defeating the outbox.
- A PostgreSQL partial index (`... where published_at is null`) does not parse in H2 → portable composite index instead. Lesson: test DB ≠ prod DB; Testcontainers is the real fix (on the roadmap).
- Kustomize refused a ConfigMap file outside its directory (`security; file ... is not in or below`) → the Keycloak realm now lives under `k8s/base/keycloak/` and compose mounts it from there.
- `KafkaTestUtils.consumerProps` changed signature in recent spring-kafka → compile error caught by the build, not by me.
- Kafka's `KAFKA_ADVERTISED_LISTENERS` must be a name clients can resolve (`kafka:9092`), otherwise producers connect and then fail on metadata. Classic.

Walk 3 findings from the AWS review (fixed in the same session):
- The prod overlay's Kafka placeholder used port 9092, but MSK with IAM auth listens on **9098**; fixed, and the services still need the `aws-msk-iam-auth` client library before they can authenticate.
- No ServiceAccounts for IRSA: the kafka-clients IAM role existed in Terraform but no pod ran as a ServiceAccount carrying it → `service-accounts.yaml` + `serviceAccountName` patches in the prod overlay.
- The `*-ingress` NetworkPolicies allowed only the `ingress-nginx` namespace; on AWS the ALB (target-type `ip`) connects from ENIs inside the VPC → prod patches allow the VPC CIDR on 8081/8082.
- ACM certificate and Route 53 validation were referenced by the Ingress but not created → `dns.tf` (optional, `hosted_zone_id`).
- CI pushed only to GHCR while EKS would pull from ECR → OIDC-assumed role + ECR mirror step, enabled by the `AWS_ROLE_ARN` repository variable.

Walk 3 findings from the notes review (fixed in the same session):
- **Redis cache would have crashed on the first put**: `RedisCacheManager` defaults to JDK serialization and `ProductResponse` is a plain record. Tests passed only because they use the `simple` cache. Fix: JSON values via `RedisCacheManagerBuilderCustomizer` + a round-trip test. Lesson: a config switch that tests never flip (`CACHE_TYPE=redis`) is untested code.
- `KafkaConsumerLagHigh` alerted on a metric name that does not exist (`spring_kafka_listener_records_lag_max`); the real one is Micrometer's `kafka_consumer_fetch_manager_records_lag_max`, now asserted in a notification-service test so the alert's dependency is pinned.
- Still open: the rate limiter is per pod (shared limit needs Redis/gateway); `@EnableMethodSecurity` is on but no `@PreAuthorize` is used yet; the refund gateway is faked (always succeeds, so no `RefundFailed` path); genuinely orphaned CONFIRMED orders are alert-only (no orchestrated timeout). See `docs/STATE.md` §4.

## Walk 4: security and "limbo" review (Oct 4, 2026)

Scope: re-read the order API as an attacker and as an on-call engineer. Question asked at every endpoint: *who* may call this, and *what state can an order get stuck in?*

| Found | Why it mattered | Fix |
|---|---|---|
| **IDOR**: any `customer` could `GET`/`DELETE` *any* order by id. Authentication was there, authorization was only "has the role" | OWASP API #1 (Broken Object Level Authorization). A customer could cancel other people's orders by counting ids | Orders carry the JWT `sub` (`customer_id`); reads/cancels are filtered by owner (**404**, not 403, so ids don't leak); list is scoped; `support` reads everything. Test `customersOnlySeeTheirOwnOrders` |
| Idempotency-Key was global: another user sending the same key got *your* order replayed to them | Information leak + a way to hijack someone's order flow | Key is checked against the owner → **422 "Idempotency-Key conflict"** |
| `FAILED` orders stayed `FAILED` forever; stock might stay reserved if the request *had* reached inventory | Limbo states need an owner. Every "outcome unknown" needs a reconciliation path | `OrderReconciler`: after a grace period, release (idempotent) + `CANCELLED` + event. Test proves it waits while inventory is down and settles when it's back |
| `outbox_event` grew forever | Tables that only grow eventually become the incident | Nightly cleanup of published rows older than 7 days (`cleanupPublishedBefore`, tested) |
| Redis down ⇒ `GET /products/{sku}` failed | A cache must never be a hard dependency of a read path | `LoggingCacheErrorHandler`: cache errors are logged, request falls through to the DB |
| MSK IAM auth documented but not configured | Prod would have failed to connect to Kafka on day one | `aws-msk-iam-auth` + `application-aws.yml` (SASL_SSL / AWS_MSK_IAM); prod overlay sets `SPRING_PROFILES_ACTIVE=aws` |

Lesson of this walk: **authentication ≠ authorization**, and **every async failure needs a reconciler**. Both are invisible in happy-path tests; you only find them by asking "what if the caller is hostile?" and "what if step 3 of 5 never answers?".

## Walk 5: closing the saga, and guarding the architecture (Oct 4, 2026)

Scope: "an order is CONFIRMED... and then? Who takes the money?" plus "how do we keep the code shaped the way we agreed as the team grows?"

| Added / found | Why | Where |
|---|---|---|
| **payment-service** (saga step 2, choreography) | After reserve, somebody must charge. Nobody *calls* payment-service; it reacts to `OrderConfirmed`. Charge + payment row + outgoing event in one transaction (outbox again) | `payment-service/` |
| order-service reacts to `PaymentCaptured` → **PAID**, `PaymentFailed` → release + CANCELLED | The saga's compensation path for a declined card. Status-guarded, idempotent | `order/payment/PaymentEventListener`, `OrderService.onPayment*` |
| Outbox extracted to **`shopflow-outbox`** module with a `topic` column | Two services needed the same 4 classes; copy-paste is how two outboxes drift apart | `shopflow-outbox/` |
| `@EnableJpaRepositories` on the application class broke `@WebMvcTest` | The slice tried to build an EntityManager. Moved to `JpaConfig` (a regular `@Configuration`, which slices skip) | `*/JpaConfig.java` |
| **ArchUnit** rules as tests | "Controllers don't touch repositories" is only true until someone is in a hurry. Rules in the build cost nothing and never get tired | `order-service/.../ArchitectureTest` |
| `aud` validation (optional), lazy `SupplierJwtDecoder` | A token minted for a *different* API by the same issuer used to pass. Also: the service now starts when Keycloak is down | `security/JwtDecoderConfig` |
| Reconciler also sweeps long-**PENDING** orders; `processed_event` cleanup in both consumers | Same "every limbo state needs an owner, every table needs a retention" rules from Walk 4, applied consistently | `OrderService.reconcileFailedOrders`, `ProcessedEventCleanup` |
| **Helm chart** next to Kustomize | Both are asked in interviews; the honest answer is "both, for different things" (`helm/README.md`) | `shopflow/helm/` |
| **k6** flash-sale test with thresholds (`orders_confirmed == 3`) | "No overselling" was proven by a unit test on H2; k6 proves it against the running stack under load | `shopflow/loadtest/flash-sale.js` |
| **SBOM + cosign** in CI | Supply chain: know what is inside every image, and let the cluster refuse unsigned ones | `.github/workflows/shopflow.yml` |
| Payment failure-rate alert | Declines are normal; *most* payments failing means the gateway or pricing broke | `monitoring/alert-rules.yml` |

Walk 5 lessons:
- **Choreography vs orchestration is not either/or**: ShopFlow orchestrates the synchronous part (reserve, because the customer is waiting for the answer) and choreographs the asynchronous part (payment, notification). Say that in interviews; it is the real-world answer.
- A record's static factory cannot share a name with a component (`approved()` vs field `approved`): the compiler told me, not a reviewer. Build errors are the cheapest reviews.
- Test assertions on a **shared MeterRegistry** must compare deltas; absolute counts break the moment a second test runs.
- Running several shell edits in parallel with a shared working directory corrupted nothing but failed all of them: use absolute paths, or run sequentially.

## Walk 6: DevOps end to end, depth (Oct 17, 2026)

Scope: stop adding features for a moment and ask the platform questions. *Who gets paged, and what do they do? What stops a bad manifest? How is a release rolled out and rolled back? Where is the backup, has anyone restored it? What does a team without Kubernetes do?* Rule for this walk: **every advanced approach is added next to the basic one, never instead of it**, with a comparison (see `docs/STATE.md` §2).

| Found / added | Why it mattered | Where |
|---|---|---|
| Baseline lint of the whole repo: 25 YAML findings (legacy manifests), 7 gitleaks hits (all `TOKEN=$(token …)` examples), Dockerfile infos | A repo that was never linted has a floor of small rot; the secret scanner needs an allowlist or it cries wolf | `.yamllint.yaml`, `.hadolint.yaml`, `.gitleaks.toml`, `.pre-commit-config.yaml`, `make lint` |
| Alerts had no routing: they only existed on the Prometheus page | An alert nobody receives is a dashboard | `monitoring/alertmanager.yml` (page → PagerDuty + Slack, ticket → Slack, inhibition), Alertmanager in compose |
| Alerts had no tests | The `InventoryCircuitOpen` bug from Walk 2 would have been caught by a unit test | `monitoring/tests/alerts_test.yml`, `promtool test rules` in `make validate` and CI |
| No SLO, so "is this bad enough?" was opinion | SLI/SLO + multi-window burn-rate alerts turn it into arithmetic (14.4× over 1h = page) | `monitoring/recording-rules.yml`, `slo-rules.yml` |
| Alerts had no runbooks | 3 AM is not the time to think | `docs/runbooks/*` + `runbook:` annotation on every alert |
| Only RollingUpdate | A bad release reached 100% of pods in a minute | Argo Rollouts canary (Prometheus-gated) and blue-green next to the Deployments |
| Nothing enforced the rules the manifests follow | `:latest`, missing probes, root containers would pass review eventually | Kyverno policies (+ Gatekeeper equivalent), tested offline with `kyverno apply` on the prod overlay and a bad pod |
| No backup for the in-cluster Postgres | A dev DB people rely on with no restore path | nightly `pg_dump` CronJob + restore runbook; prod = RDS PITR |
| No answer for "we don't have Kubernetes" | Many teams run Compose on VMs | Ansible playbook + systemd unit, lint-clean |
| One Dockerfile, shell inside | Shell is attack surface | `Dockerfile.distroless` next to it, trade-offs in the header |
| Terraform had one set of values | dev costs prod money | `environments/dev.tfvars` (single-AZ, small) and `prod.tfvars` |
| 20 ways to run things, none written down | Every approach needs an entry point | `Makefile` (`make help`) and `docs/STATE.md` |

Walk 6 lessons:
- **Validation can be deep without a cluster**: promtool unit tests, amtool, kubeconform with CRD schemas, `kyverno apply`, ansible-lint, tflint. "I can't run it" is rarely "I can't check it".
- A new annotation on an alert (`runbook:`) broke the alert unit tests: the tests pin the exact annotations. Good: that is what they are for.
- yamllint on Helm templates is noise (they are Go templates), on everything else it found real rot.
- Keeping the basic approach next to the advanced one costs a README table and saves the next learner from thinking the advanced one is the only one.

## Walk 7: refund saga, and a limbo that must NOT auto-resolve (Oct 18, 2026)

Scope: the two oldest open items. Both are about money and about the saga's unhappy paths.

| Added | Why it mattered | Where |
|---|---|---|
| Refund flow: `PAID` cancel → `REFUND_PENDING` → payment-service refunds → `PaymentRefunded` → `REFUNDED` + stock released | A paid order could not be cancelled at all. A refund is not a cancel: money has to come back **first**, then stock, so it is another saga leg, not a synchronous delete | `OrderService.cancel/onPaymentRefunded`, `payment-service` refund branch |
| Refund idempotency **by state, not eventId** | The payment row already exists (keyed by the OrderConfirmed event). A redelivered `OrderRefundPending` finds the payment already `REFUNDED` and does nothing — no new key needed | `OrderConfirmedListener.refund` |
| `OrdersStuckConfirmed` gauge + alert **instead of** auto-cancelling CONFIRMED | This is the walk's real lesson. FAILED/PENDING = no money moved = reconciler cancels them safely. CONFIRMED = payment may be in flight, so auto-cancel could strand a paid order. The honest fix is to **not guess**: count them and page a human | `OrderReconciler`, `OrdersStuckConfirmed` alert + runbook |

Walk 7 lessons:
- **"Every limbo needs an owner" (Walk 4) does not mean "every limbo gets auto-cancelled."** The owner of a CONFIRMED-stuck order is a human with a runbook, because the safe action depends on information the order row does not have (did payment-service charge the card?).
- A refund reuses the saga machinery but reverses it: same outbox, same idempotent-consumer pattern, opposite direction. Recognising that kept it to ~40 lines instead of a new subsystem.
- The event **type** is a contract: deriving it from the enum name silently produced `OrderRefund_pending` until the `pascal()` fix. A consumer `switch` on a string is only as good as the string.

### Honest status (what is NOT verified)

- Docker images, the compose stack and the minikube deploy have **not been run** in this environment (no Docker daemon). CI builds the images; the compose/minikube labs are the user's job.
- The Helm chart was written but `helm lint`/`helm template` could not run here (download blocked); CI runs both and validates the rendered manifests with kubeconform.
- Argo Rollouts, Kyverno (incl. signature verification), Alertmanager routing to real PagerDuty/Slack, the backup CronJob and the Ansible playbook are schema/lint-validated here, not executed against a live cluster/VM. `docs/STATE.md` §3 is the authoritative list.
- The k6 script was syntax-checked only (CI runs `k6 inspect`); it has not been run against a live stack.
- cosign signing and the SBOM step run only on `main` in GitHub Actions; neither has executed yet.
- Terraform was `fmt`-checked only. `terraform init/validate` runs in CI (the registry was unreachable here) and **nothing has been applied** to a real AWS account; module argument names follow terraform-aws-modules v6 (vpc) / v21 (eks) / v5 (iam) and may need small adjustments on first `plan`.
- MSK IAM authentication is configured (`application-aws.yml`) but has never been exercised against a real MSK cluster.
- Keycloak image tag `26.3` could not be checked against quay.io from here.

### Known gaps to walk next

- Schema evolution for events is "ignore unknown fields" only; a Schema Registry (Avro/Protobuf) is the production answer.
- No Testcontainers: tests run on H2 and an embedded Kafka, so PostgreSQL-only SQL (partial indexes, `SKIP LOCKED` semantics) is not exercised.
- Secrets in the dev overlay are literals in git (fine for minikube, never for anything shared).

## Walk 8: the alert that could never fire, and the build that could never start (Oct 20, 2026)

Scope: re-read the observability and build plumbing adversarially — "does this alert actually have data in production?" and "does a clean checkout even build?". Two findings, both the "green that is actually red" kind.

| Found | Why it mattered | Fix |
|---|---|---|
| **The checkout SLO burn-rate alerts can never fire in production.** `sli:checkout_bad` subtracts `http_server_requests_seconds_bucket{le="1.0"}`, but `percentiles-histogram: true` does **not** guarantee a bucket at exactly `le=1.0`. If it is absent, PromQL evaluates `5xx + (total − <empty>)` to an **empty vector** → `sli:checkout_error_ratio` is no-data → `CheckoutSLOBurnRateFast/Slow` stay silent through any outage. The alert **unit test injects the `le=1.0` series itself**, so `promtool test rules` is green while prod is blind | The SLO is the headline deliverable of Walk 6; an SLO you cannot alert on is a slide, not an SLO | Declared an explicit 1s SLO boundary (`management.metrics.distribution.slo.http.server.requests: 1s`) in order-service, which guarantees the `le=1.0` bucket. New test `httpServerRequestsHistogramHasTheOneSecondSloBucket` pins it against the **real** Micrometer config (the rules test can't) |
| **`./mvnw` 404s on a clean checkout**, so `make test` and the CI `test` job (`./mvnw -B verify`) cannot even start. `shopflow/.mvn/wrapper/maven-wrapper.properties` had a botched version bump: `.../apache-maven/3.9.11/apache-maven-3.9.2-bin.zip` — directory `3.9.11`, filename `3.9.2`, a path that does not exist on Maven Central | A build that only works because of a stale cached distribution on one laptop is a time bomb for CI and every new contributor | Corrected to a consistent, real release: `3.9.9/apache-maven-3.9.9-bin.zip`. Verified `./mvnw -version` now resolves and runs |
| **The whole ShopFlow CI pipeline never ran on the default branch.** `shopflow.yml` triggered on `push` to `main`, but this repo's default branch is **`master`**. So every commit people actually push (test, validate, build, scan, Terraform) was ungated; the pipeline was decorative on `master`. It only ran on PRs | CI that does not run on the branch you merge to is theatre; the SLO/wrapper bugs above sat on `master` precisely because nothing re-ran there | Added `master` to the `push` branches. All publish/deploy steps stay `if: github.ref == 'refs/heads/main'`, so a `master` push now **verifies** (test on JDK 21, validate, build, scan) but never pushes/signs/deploys. This is also what finally runs finding #1's Java change |

Walk 8 lessons:
- **A passing rules test is not a working alert.** `promtool test rules` proves the PromQL given the series you feed it; it cannot prove those series exist in production. Where an alert depends on a specific metric/bucket, pin that dependency with a test against the real exporter config (as the notification-service test already does for the Kafka-lag gauge).
- **`cmd | tail` hides exit codes.** The first "baseline green" here was a lie: `./mvnw … | tail -60` reports *tail's* exit code (0), while mvnw had actually died at the broken wrapper. Check the real status, not the tail.
- **Histograms need declared SLO boundaries.** Never query a histogram at an `le` you did not explicitly configure; the default bucket set is an implementation detail that can change under you.

### Honest status (Walk 8, what is NOT verified here)

- The Java change (SLO boundary + the new test) could not run on this machine (only JDK 17/8; Docker daemon off). Finding #3 made the first-ever `master` run of the pipeline happen, and its **`Unit + integration tests` job passed on Temurin 21** — so the SLO bucket fix and its guard test are **verified in CI** (run `39421250786`).
- The Maven wrapper fix **was** verified here (`./mvnw -version` prints Maven 3.9.9 and runs).
- As predicted, enabling CI on `master` surfaced **pre-existing** failures in three tooling-heavy jobs that had never run on `master` before: `k6 inspect` (loadtest), `tflint` (AWS ruleset), and `helm lint/template | kubeconform`. These are not caused by this walk's changes (the Java tests, Terraform fmt/validate, and the kustomize/kyverno/promtool validate steps all passed). They need the CI job logs to fix precisely (the sources read clean), so they are logged as triage items in `STATE.md` §4 rather than blind-patched.

## Walk 9: auditing the new comprehension docs against the source (Oct 29, 2026)

Scope: the just-added `docs/comprehension/` (15 topics, each `comprehension.md` + `notes.md`). These docs make many specific claims about the real ShopFlow code and ship copy-paste "Tod ke dekho" commands, none of which had been run on this machine (no Docker/JDK here). A doc that misstates the code is worse than no doc — interviewers probe exactly the claim you got wrong. So this walk verified the load-bearing facts and commands against the source.

| Found | Why it mattered | Fix |
|---|---|---|
| **Topic 05's raw-concurrency demo was placed *after* `make loadtest`, which drains PS5 stock to 0.** The 20-parallel-reserve block then hits 0 stock → every call returns `409`, so it would show "0 reserved," not the "exactly 3" the lab claims to prove | A hands-on that contradicts its own stated result teaches the opposite lesson and makes the reader distrust the whole doc | Reseed note added (`make down && make up` so PS5 = 3), and the block now stands as an independent demo |
| **Same block backgrounded 20 `curl`s piped straight into `sort` with no `wait`.** The pipe's subshell can close before the background jobs finish, so the counts under-report non-deterministically | A flaky lab command that "sometimes" shows the right thing is a bug report waiting to happen | Wrapped as `{ for …; do curl … & done; wait; } \| sort \| uniq -c` so every request completes before counting |
| **Same block said success was `200/201`.** `ReservationController.reserve` is `@ResponseStatus(HttpStatus.CREATED)` — it is always **201** (the race-loser path returns 201 too) | A wrong status code is the kind of detail an interviewer uses to check if you actually ran it | Corrected to "3×`201`, 17×`409`, never an oversell" |

Verified correct (claims that held up against source — spot-checked, no change needed):
- Endpoints/paths: `POST /api/v1/orders`, `DELETE /api/v1/orders/{id}`, `GET /api/v1/products/{sku}`, `POST /api/v1/reservations` (201) + `DELETE /api/v1/reservations/{orderRef}` (204) — all match the controllers.
- Config values quoted in the docs: reconcile grace `2m` / stuck grace `10m`, rate limiter `50`/`1s`, breaker `50%` over `10` calls / `10s` open, retry `3` attempts `200ms ×2`, Kafka error backoff `500ms ×2` capped `10s`, Redis cache `time-to-live: 60s`, outbox retention `7d`, explicit SLO bucket `distribution.slo.http.server.requests: 1s` — all present in `application.yml` / config as cited.
- Topic/event facts: `orders.events` + `payments.events` topic constants → DLT name `payments.events.DLT` (topic 11) is correct; `FakePaymentGateway` limit `100000` so `PS5-SLIM` (54990) × qty 2 = 109980 is declined (topic 02); `decrementStock` is the atomic `… WHERE quantity >= :qty` (topic 05); readiness group is `readinessState, db` only (topic 07); Grafana Tempo↔Loki linking via `tracesToLogsV2` + `derivedFields` (topic 13).

Walk 9 lessons:
- **A copy-paste lab is a claim too.** Every command that asserts an output ("→ exactly 3") must be reasoned through for state it depends on (here: stock seeded by a prior step) and shell correctness (backgrounded jobs need `wait`), exactly like a code claim.
- **Know your status codes.** "200/201" is a tell that the command was written from memory, not run. `@ResponseStatus` on the controller is the source of truth.

### Honest status (Walk 9, what is NOT verified here)

- The docs are **reviewed against source, not executed.** This machine has no Docker daemon or JDK 21 (per `STATE.md` §3), so none of the `make up` / `kubectl` / `k6` / `promtool` / `cosign` flows were actually run. The fixes above come from reading the controllers/config, not from a green terminal.
- Remaining next step (logged in `SESSION-LOG.md`): run one full topic end-to-end on GitHub Codespaces (`ONLINE-LABS.md` §A) to catch anything that only a real run would surface, before trusting the rest of the hands-on blocks verbatim.

## Walk 10: a deeper pass over every lab command (Oct 29, 2026)

Scope: the `Tod ke dekho` command blocks across all 15 comprehension topics, read **against the actual DB schema and the error/response behaviour of the code** — the parts a reader will literally copy-paste when the "test phase" comes. Walk 9 spot-checked claims; this walk ran down every `psql`, `docker run`, shell helper and "capture the id" step. Six more real defects (none would have produced the stated output):

| Found | Why it mattered | Fix |
|---|---|---|
| **Topic 01 / 03 `psql` ordered a UUID PK `desc` to get "newest."** `outbox_event.id` and `processed_event.event_id` are **uuid**, so `order by id desc` returns arbitrary order, not the newest row the comment promises | The lab's "newest row has published_at = NULL" claim would often point at the wrong row | Order by `created_at` / `processed_at` instead |
| **Topic 03 `select id … from payment`.** The `payment` table has **no `id` column** — its primary key *is* `event_id` (V1__payment.sql). The query errors with `column "id" does not exist` | A copy-pasted query that throws is the first thing a reviewer notices | `select event_id, order_ref, status … order by created_at desc` |
| **Topic 04 / 09 captured the order id from the POST response while inventory was down.** That POST throws `InventoryUnavailableException` → **HTTP 503 problem-detail**, not an order body, so `jq -r '.id'` / `.status` is null — every follow-up (`/orders/$ID`, `{status}`) then breaks | The order *is* saved (FAILED), but you can't observe it the way the lab said; the whole demo falls over | Observe via the DB (`psql … select status from orders`) and, for topic 09, via the **HTTP code + `%{time_total}`** (503 fast-vs-slow shows the breaker) + the breaker metric |
| **Topic 08 `docker run anchore/syft … <image>` had no docker socket.** Syft in a container can't reach the host daemon, so it can't find `shopflow/order-service:local` (the adjacent Trivy line *did* mount the socket) | The SBOM step would just fail to find the image | Added `-v /var/run/docker.sock:/var/run/docker.sock` |
| **Topic 11 `KT bash -c "…"`.** The `KT` helper prepends `/opt/kafka/bin/`, so `KT bash` runs `/opt/kafka/bin/bash`, which doesn't exist | The poison-pill producer step — the climax of the lab — would error out | Pipe host `echo` straight into the container's producer with `docker compose exec -T kafka /opt/kafka/bin/kafka-console-producer.sh` |

Verified correct this pass (no change): DB names/users (`orders`/`orders`, `payments`/`payments`, `inventory`/`inventory`), table/column names actually queried (`orders`, `product`, `outbox_event.published_at`), the k6 thresholds (`count==3`, browse p99<300, order p95<800), breaker/retry/backoff numbers, `KAFKA_NUM_PARTITIONS: 3`, and the business-reject path returning **201 `REJECTED`** (only the inventory-*down* path is a 503).

Walk 10 lessons:
- **Know the primary key.** Half these bugs came from assuming a conventional `id` column; three tables here are keyed by a uuid or a business id. Read the migration before writing the query.
- **An error response is not a data source.** When the failure path returns a 503 problem-detail, the demo has to observe the side effect (the DB row, a metric, the timing), not parse an order out of the error.
- **A shell helper has a contract.** `KT` means "run a `/opt/kafka/bin/*` tool"; feeding it `bash` silently builds a path that doesn't exist.

### Honest status (Walk 10)

- Still **not executed here** — these fixes come from reading the schema and the controllers' error behaviour, not from a terminal. They remove the defects a dry read can find; a Codespaces run (the agreed "test phase") is still what will confirm the rest.

## Walk 11: clearing the red CI that Walk 8 switched on (Oct 31, 2026)

Scope: the three jobs that went red the first time ShopFlow CI ran on `master` (Walk 8, finding #3) and had sat as a `STATE.md` §4 triage item: `k6 inspect`, `tflint` (AWS ruleset), `helm lint/template | kubeconform`. Unlike Walks 9–10, this machine now had a **working Docker daemon**, so each failure was **reproduced with the exact CI tool versions** (k6 latest, `alpine/helm:3.19.0`, `ghcr.io/yannh/kubeconform:v0.6.7`, `tflint` + aws ruleset `0.49.0`) before touching anything — no blind patching.

| Found | Why it mattered | Fix |
|---|---|---|
| **`k6 inspect` failed on a path that doesn't exist.** The `loadtest-syntax` job inherits `defaults.run.working-directory: shopflow`, but its step ran `k6 inspect shopflow/loadtest/flash-sale.js` → resolved to `shopflow/shopflow/loadtest/…` → file not found. The k6 script itself is valid (`k6 inspect loadtest/flash-sale.js` exits 0 locally) | A "syntax gate" that fails on a path bug tells you nothing about the script, and trains people to ignore the job | Step now runs `k6 inspect loadtest/flash-sale.js` (relative to the job's working dir) |
| **`tflint` flagged a real smell:** `elasticache.tf` set `parameter_group_name = "default.redis7"`, the AWS-managed default group you cannot edit (`aws_elasticache_replication_group_default_parameter_group`). Exit 2 → the whole lint job red | You cannot tune Redis (maxmemory-policy, timeouts) on the default group without recreating the cluster; and it kept the lint gate red for everyone | Added an owned `aws_elasticache_parameter_group "redis" {family = "redis7"}` and pointed the cluster at it. Re-ran tflint → **0 issues**; `terraform fmt -check -recursive` clean |
| **`helm lint/template \| kubeconform`: could NOT reproduce.** `helm lint`, and `helm template … \| kubeconform -strict` for both `order-service` and `payment-service` values, all pass locally (helm 3.19.0, kubeconform v0.6.7): 4/4 valid each | Don't "fix" what you can't reproduce — that is how you add churn and new bugs | Left the source untouched; most likely a transient download (`get.helm.sh` / schema fetch) in that CI run. The next `master` run (triggered by this push) is the check |

Walk 11 lessons:
- **Reproduce before you patch.** With Docker up, two of three "failures" turned out to be a CI *path* bug and a real IaC smell; the third did not reproduce at all. Guessing would have "fixed" the wrong files.
- **`working-directory` applies to `run:` steps, not `uses:`.** A job-level default silently rewrites every relative path in that job's scripts; a path that reads right at repo root is wrong inside the working dir.
- **tflint's AWS ruleset is schema-aware.** It catches cloud-correctness smells (`terraform validate` won't): referencing an uneditable default parameter group is valid HCL but poor practice.

### Honest status (Walk 11, what IS and is NOT verified here)

- **Verified locally, in Docker, this session:** `k6 inspect loadtest/flash-sale.js` (exit 0), `tflint` after the fix (0 issues), `terraform fmt -check -recursive` (clean), `helm lint` + `helm template | kubeconform -strict` for both value files (4/4 valid).
- **Not verified locally:** `terraform validate` (needs the AWS provider + modules download) and the full CI pipeline — these run in CI. The k6 path fix is confirmed by logic + the local `k6 inspect` run; CI will re-exercise it.
- The helm job's original failure is **unexplained** (not reproducible locally); if the next `master` run reds again on helm, it is CI-environment-specific and the download step is the place to harden.

## Walk 12: finishing the green, and an action tag that never existed (Oct 31 – Nov 1, 2026)

Scope: close the loop Walk 11 opened — read the CI logs again, confirm each fix, and chase whatever is still red. This is the "don't trust it until the pipeline is green" walk.

First, the Walk 11 fixes were **confirmed green in CI** (run `41214762574`): `Unit + integration tests` (the flaky outbox tests), `Lint` (tflint), `k6 script compiles`, `Validate K8s` (the helm step — so the `tar: helm: Cannot open: File exists` fix landed), and `Terraform fmt + validate` all passed. The helm failure that Walk 11 called "unexplained" **was** the `tar`/`helm/`-directory collision; installing helm into `runner.temp` resolved it.

Then one job was still red:

| Found | Why it mattered | Fix |
|---|---|---|
| **`image` job failed at "Set up job"** with `Unable to resolve action sigstore/cosign-installer@v4, unable to find version v4`. There is no `v4` of that action (v3 is the latest major). The "Install cosign" step is `if: github.ref == 'refs/heads/main'`, but **GitHub downloads every `uses:` action during "Set up job" regardless of its `if:`** — so a bad tag on a step that would be skipped still failed the whole job the first time `image` ran on `master`. matrix fail-fast then cancelled the other three service builds | A build gate that dies at setup tells you nothing about the image, and it was invisible until Walk 8 made CI run on `master` at all | `sigstore/cosign-installer@v4` → `@v3`; added `fail-fast: false` to the `image` matrix so one leg's problem no longer cancels the others (clearer signal). Confirmed `cosign-installer@v4` was the *only* unresolvable action in the run's setup log |

Walk 12 lessons:
- **`if:` does not defer action resolution.** Every `uses:` in a job is fetched at "Set up job"; a wrong tag on a conditional step breaks the job on branches where that step never runs. Pin actions to tags that exist.
- **A matrix without `fail-fast: false` hides the blast radius.** One leg's setup error cancelled three healthy builds and made the cause look service-specific; it was shared.
- **Green is the only proof.** Three of Walk 11's fixes were "verified locally," but only the `master` run proved the helm fix and the Java flaky-test fixes end to end — and surfaced this cosign tag, which no local run touches.

### Walk 12 (cont.): two more, each unmasked by the previous fix

| Found | Why it mattered | Fix |
|---|---|---|
| With `fail-fast: false` the image builds finally ran, and all four died at **Trivy scan** with `could not parse reference: ghcr.io/Rajji01/shopflow-…` — **not a CVE, a casing bug**. OCI references must be lowercase, but `env.IMAGE` used `github.repository_owner` verbatim (`Rajji01`). `metadata-action` lowercases its own tags, so the build passed, but the Trivy/SBOM/ECR steps read `$IMAGE` raw and got an invalid uppercase ref | A scanner that can't parse the ref scans nothing — a green-looking gate that never inspected the image, or (here) a hard failure | A first step sets `IMAGE=ghcr.io/${GITHUB_REPOSITORY_OWNER,,}/shopflow-<svc>` (bash lowercase) so every step shares one lowercase ref |
| Boring-file sweep (migrations, NetworkPolicies, backup CronJob). Migrations and NetworkPolicies were sound. The **nightly `pg_dump`** wrote straight to `/backups/$db.dump`; a dump that fails midway (DB blip) leaves a **truncated `*.dump`** that a restore would happily pick as a good backup | A backup you can't trust is worse than none — you find out during the restore, mid-incident | Dump to `$db.dump.part`, `mv` to `.dump` only on success (atomic); sweep stale `.part` files. A failed dump now never appears as a backup |

Also confirmed sound this sweep (no change): Flyway migrations use the expand pattern with backfill + defaults (safe on a live table, H2-parseable); NetworkPolicies are default-deny ingress+egress with per-service allow-lists and correct ports (8081/8082/8083/8084, 5432, 9092, 6379, 8180, DNS). Open note for a later walk: `OutboxRelay.publishPending()` holds its `@Transactional` across the Kafka `send().get(5s)` for the whole batch — bounded (it returns on the first failure) but worth moving the broker I/O out of the DB transaction if the pool is ever pressured.

### Walk 12 (cont. 2): the scan that finally ran found real CVEs

Once the ref was lowercase, Trivy actually scanned and failed with **14 fixable findings (7 HIGH, 7 CRITICAL)** — all in Spring Boot's transitive Java deps, not the OS layer:

| Dependency | CVEs | Fixed in | How handled |
|---|---|---|---|
| jackson-core / jackson-databind | 89407, 89425, 68497, 91776, 91777 | 2.21.7 | `jackson-bom.version` override in `shopflow/pom.xml` |
| netty-codec / netty-handler | 59901, 75595 (CRIT) | 4.1.137.Final | `netty.version` override |
| tomcat-embed-core | 65182, 65637, 65905, 68525 | 10.1.59 | `tomcat.version` override |
| postgresql | 54291 | 42.7.12 | `postgresql.version` override |
| spring-webmvc | 47884 (CRIT), 47890 | 7.0.9 (Spring 7 / Boot 4) | **triaged** in `/.trivyignore` — no fix in our 6.2.x line |
| lz4-java, snappy-java, httpcore5/-h2 | 106451, 108106, 93451, 54399, 54428 | 1.11.4 / 1.1.10.9 / 5.4.3 | httpcore5 via `httpcore5.version` property (Boot-managed). **lz4/snappy are NOT Boot-managed** (kafka-clients pins them) so the property no-op'd — pinned instead via `<dependencyManagement>`. These hit only the 3 Kafka services; inventory (no Kafka client) went green first |

Walk 12 (cont. 3) lesson: **a version property only works if the BOM declares it.** `jackson-bom`/`netty`/`tomcat`/`postgresql`/`httpcore5` are Spring-Boot-managed, so a property override moved them; `lz4-java` and `snappy-java` are pinned by `kafka-clients` itself and Boot doesn't manage them, so the property was silently ignored (the jars stayed vulnerable) until they were forced through `<dependencyManagement>`. Verify the override actually changed the jar, don't assume.

And one more, cont. 5: even the `<dependencyManagement>` pin missed `lz4-java` at first because I used the conventional coordinate `org.lz4:lz4-java`; the jar is actually published/declared as **`at.yawk.lz4:lz4-java`** (what Trivy and the jar's own POM report), so the pin didn't match. `snappy-java` cleared because its coordinate *did* match. Lesson: **pin the exact coordinate the tooling reports, not the one you remember.**

### Outcome — the pipeline is green

Run `41297074849` (2026-11-01) is the first **fully green** `master` run since Walk 8 switched CI on there: tests, lint/tflint, k6, validate (kustomize/kyverno/promtool/helm), terraform, and all four image builds + Trivy scan + SBOM pass; `Pin prod overlay` stays skipped (main-only). It took **eight** chained fixes — each one only visible after the previous unblocked the job behind it (setup → build → scan → each dependency). The meta-lesson of Walk 12: a long-dark pipeline doesn't have one bug, it has a stack of them, and "green" is the only signal that you reached the bottom.

The first four are patched by overriding Spring Boot's managed versions to the exact fixed releases Trivy named (surgical, reversible once a Boot patch ships them). The spring-webmvc pair has no fix below Spring 7, so it is a *documented, scoped* accept in `.trivyignore` (new CVEs still fail the build) with the Boot 4 upgrade tracked in `STATE.md` §4 — not a blanket mute.

Walk 12 (cont. 2) lessons:
- **A scanner that can't parse the ref is a scanner that found nothing.** The "CVE" failure only became real after the casing fix; always confirm the tool actually ran.
- **Patch transitive CVEs at the BOM, triage only the unfixable.** Overriding managed versions is the honest fix; `.trivyignore` is for what genuinely has no fix in your major line — and it must be documented and bounded, never a catch-all.

## Walk 13: the other pipeline that was quietly red all along (Nov 1, 2026)

Scope: with `shopflow` finally green, check the repo's *other* workflow. `.github/workflows/ci.yml` (the "basics" CI for `Devops/` and `microservice01/`) runs on **every push**, so my own docs commits were triggering it — and it was failing.

| Found | Why it mattered | Fix |
|---|---|---|
| `Build & test Devops` passed `mvn verify` but died at **`docker build -t Devops:ci .`** with `invalid tag "Devops:ci": repository name must be lowercase`. Same casing class as Walk 12's image-ref bug, but here the matrix value `Devops` (a directory name with a capital) was used directly as a Docker tag. `microservice01` (lowercase) would have passed but was cancelled by matrix fail-fast, so the whole workflow showed red | `ci.yml` runs on every push, so this had been **red since the file was added** — invisible because all the attention was on the louder `shopflow` pipeline. A second workflow sitting red trains people to ignore the ✗ | Lowercase the tag (`docker build -t "${SERVICE,,}:ci"`), and `fail-fast: false` on the matrix so one service's failure stops hiding the other |

Walk 13 lessons:
- **Check every workflow, not just the loud one.** A repo can have more than one pipeline; a quiet one can sit red for weeks while a green badge elsewhere lulls you.
- **The lowercase-tag rule bites anywhere a name with capitals becomes a Docker tag** — repo owner (Walk 12) or a matrix/dir name (here). Lowercase at the point of tagging.

## Walk 14: the SLI that its own rate limiter could fool (Nov 1, 2026)

Scope: close the documented open item "the checkout SLI counts any slow non-5xx (incl. 4xx/429) as bad" — now doable because `promtool` runs in Docker (CI's `prom/prometheus:v3.5.0`).

| Found | Why it mattered | Fix |
|---|---|---|
| The checkout SLI's "bad" term was `5xx + (non-5xx total − non-5xx under 1s)`, and its denominator was **all** POST requests. So a flash-sale burst of **429s** (the rate limiter doing its job) was counted two wrong ways: a *slow* 429 landed in "bad" (**falsely burning** the budget), and every 429 sat in the denominator (**diluting** the ratio, masking real 5xx). The SLI could be fooled by our own protection, in both directions | An SLO you can trip by rate-limiting — or hide a real outage behind — is not measuring availability | Redefined valid events as **2xx or 5xx only** (`status=~"[25].."`), "bad" as `5xx + slow-2xx`; 4xx and 429 are excluded from **both** numerator and denominator. Added alert test #7 (a slow-429 burst with no 5xx **must not page**) — it fails on the old SLI, passes on the new one. `promtool check rules` + `test rules` green in Docker |

Walk 14 lessons:
- **A request-based SLI must define "valid events."** Good / total only means something if `total` excludes what isn't the service's job — client 4xx and your own 429 throttling — from *both* sides. Otherwise your protection mechanism either burns or hides the error budget.
- **Pin the intent with a test that fails on the old code.** Test #7 would have fired on the previous SLI; that is what makes it a regression guard, not decoration.

## Walk 15: the quieter files (Nov 1, 2026)

Scope: a sweep of the files nobody had re-read this cycle — `docker-compose.yml`, `Jenkinsfile`, `argocd/`, `init-db.sh`, the prod `external-secret.yaml`. Mostly **sound**, which is itself a finding worth recording:
- `docker-compose.yml` — the `order-service` trick `extra_hosts: localhost:host-gateway` + `JWT_ISSUER_URI: http://localhost:8180` looked wrong but is correct: `localhost` resolves to two addresses, so the in-container JWKS fetch fails on 127.0.0.1 and falls through to the host-gateway (Keycloak), while the app's own `localhost:8081` still binds. No change.
- `Jenkinsfile` — notably **did not** fall into the casing trap that bit GitHub Actions: `REGISTRY = 'ghcr.io/rajji01'` is hard-lowercased, and `trivy image` runs at repo root so it picks up `.trivyignore`. Consistent with the fixes. No change.
- `argocd/application-prod.yaml` — sound (prune + selfHeal + `ignoreDifferences` on `/spec/replicas` for the HPA).
- Trivial: the prod `external-secret.yaml` comment said "three keys" but syncs four — corrected.

## Walk 16: the policy that ignored init containers (Nov 1, 2026)

Scope: the admission policies (`k8s/policies/kyverno/` + the Gatekeeper equivalent). STATE §2 claims both enforce "the same rule"; this walk checked that claim against the Pod spec.

| Found | Why it mattered | Fix |
|---|---|---|
| **`disallow-latest-tag` only inspected `spec.containers`.** Both the Kyverno `pattern` and the Gatekeeper Rego iterated `spec.containers[*]` only — so a Pod with a **`:latest` (or untagged) `initContainer`** (or ephemeral container) passed admission clean. The "no :latest, always rollback-able" guarantee had a hole exactly where migration/setup init-containers live | A policy that only half-covers a Pod gives false confidence; init-containers run with the same blast radius and are a common place to paste a quick `busybox:latest` | Kyverno: added conditional anchors `=(initContainers)` / `=(ephemeralContainers)` to both rules (absent lists are skipped, so valid Pods aren't rejected). Gatekeeper: an `all_containers` set unioning the three container types. **Verified** with `kyverno apply` v1.19.1 in Docker: a new `bad-initcontainer-pod` (valid app container, `:latest` init) now **fails**, while valid Pods with/without init-containers **pass**. Pinned in CI (a dedicated assertion) |

Walk 16 lessons:
- **A Pod is more than `spec.containers`.** Any policy over images/security must also cover `initContainers` and `ephemeralContainers`, or it is bypassable by construction.
- **Conditional anchors, not required fields.** `=(initContainers)` validates the list only when present; writing it as a plain required field would have rejected every Pod without init-containers. The good-Pod test (with and without init) is what proved that.
- **Keep the two policy engines actually equivalent.** The claim "Kyverno and Gatekeeper enforce the same rule" (STATE §2) is only true if you re-check it — here they had drifted into the same gap, now both fixed.

## Walk 17: the same hole, one policy over (Nov 1, 2026)

Scope: having found the init-container gap in `disallow-latest-tag` (Walk 16), check its siblings for the same class of bug. `require-probes`/`require-resources` legitimately apply to `spec.containers` only (init-containers run to completion — no readiness probe), but **`require-non-root` should cover every container**.

| Found | Why it mattered | Fix |
|---|---|---|
| **`require-non-root` only enforced `allowPrivilegeEscalation: false` on `spec.containers`.** The pod-level `runAsNonRoot: true` does reach init-containers, but `allowPrivilegeEscalation` is a per-container field — so an `initContainer` that omits it (or sets it true) could **escalate privileges** while the policy reported clean | Init-containers often run setup/migration steps as the first thing in the pod, with the same node access; a privilege-escalation hole there is a real break-in path | Added `=(initContainers)` / `=(ephemeralContainers)` securityContext checks. **Verified** with `kyverno apply` v1.19.1: a new `bad-init-privesc-pod` (valid app container, init without `allowPrivilegeEscalation:false`) now fails at `/spec/initContainers/0/securityContext`; a fully-compliant pod passes. Pinned with its own CI assertion |

Walk 17 lesson: **when you find a gap, grep the whole family.** The init-container blind spot wasn't one policy's bug — it was a pattern (`spec.containers[*]` everywhere). Fix the ones where it matters (image tag, privilege escalation), and consciously leave the ones where it doesn't (probes).

## Walk 18: the Ansible path that assumed a directory (Nov 1, 2026)

Scope: `infra/ansible/` — the "no Kubernetes" deploy path (Docker Compose on a VM via systemd). Read it as "would this actually run on a fresh Ubuntu box?".

| Found | Why it mattered | Fix |
|---|---|---|
| The `docker` role downloaded Docker's GPG key to **`/etc/apt/keyrings/docker.asc` without creating `/etc/apt/keyrings` first.** On a fresh Ubuntu VM that directory doesn't exist by default, so `get_url` fails with "Destination directory ... does not exist" — the playbook dies at the very first provisioning step | The whole VM path is the fallback for teams without K8s; if it can't get past installing Docker, none of it works. Docker's own install docs create this dir explicitly (`install -m 0755 -d /etc/apt/keyrings`) — it was just missing here | Added an `ansible.builtin.file: path=/etc/apt/keyrings state=directory mode=0755` task before the key download. Verified `ansible-lint` (production profile) stays green: 0 failures |

Also noted (left as-is): `compose_profiles` in `group_vars` is vestigial — the compose file defines no `profiles:`, and the systemd unit doesn't reference it. Harmless; flagged for a later cleanup rather than touched blind.

Walk 18 lesson: **read infra as "fresh machine," not "my machine."** The missing `mkdir` is invisible on any box where `/etc/apt/keyrings` already exists (most dev laptops), and only bites the clean VM the role is actually meant for. `--syntax-check` and `ansible-lint` won't catch it — only asking "does step 2 assume what step 1 didn't create?" does.

## Walk 19: Terraform security read — least privilege on the Kafka IAM role (Nov 1, 2026)

Scope: a security read of `infra/terraform/aws/` (RDS, IRSA, security groups, IAM) — the things `terraform validate` and tflint pass on syntactically but can't judge: public access, open SGs, over-broad IAM.

Mostly tight, and worth recording as verified: **RDS** is `storage_encrypted`, `publicly_accessible = false`, SG ingress 5432 only from the EKS node SGs (not `0.0.0.0/0`), Multi-AZ/backups/deletion-protection gated on prod; **External Secrets** IAM is scoped to the one secret ARN; MSK topic/group ARNs are scoped to `orders.events*` / `payments.events*` and the three consumer groups. One real finding:

| Found | Why it mattered | Fix |
|---|---|---|
| The kafka-clients IRSA policy used **`kafka-cluster:*Topic*`**, which silently includes **`DeleteTopic`** and `AlterTopic*`. A producer/consumer never needs those; a compromised service pod could delete its own event topic (`orders.events` / `payments.events`) | Least privilege: the blast radius of a popped pod should be "read/write its topics," not "destroy the event log." Wildcards in IAM actions hide exactly this | Replaced the wildcard with the explicit set a client needs — `CreateTopic` (auto-create), `DescribeTopic`, `DescribeTopicDynamicConfiguration`, `WriteData`, `ReadData` — dropping Delete/Alter. `terraform fmt` clean; `validate` + tflint run in CI |

Walk 19 lesson: **an IAM action wildcard is a blind spot the linter waves through.** `*Topic*` reads as "topic stuff" but grants destruction; enumerate the verbs a workload actually performs. (Resource scoping here was already good — it's the *action* wildcard that leaked.)

## Walk 20: the refund that could never fail (Nov 1, 2026)

Scope: the last long-standing open item — "refund gateway failures are unmodelled." Reading `payment-service`'s refund path turned up more than a missing feature: a **correctness bug**.

| Found | Why it mattered | Fix |
|---|---|---|
| `OrderConfirmedListener.refund` called `gateway.refund(...)` **and ignored its `Result`** — it marked the payment `REFUNDED` and published `PaymentRefunded` unconditionally. With the fake gateway (always ok) this looked fine, but against a real processor a **declined refund would be reported as success**: the order flips to `REFUNDED`, the customer's money is still with us, and nothing pages anyone | A refund you claim happened but didn't is the worst kind of money bug — silent, customer-facing, and discovered only in a dispute | Check the `Result`. On success: unchanged. On decline: publish **`PaymentRefundFailed`**, leave the payment `CAPTURED` (so a redelivered `OrderRefundPending` retries) and the order `REFUND_PENDING` — the existing `OrdersStuckConfirmed` alert (it already counts REFUND_PENDING) pages a human. order-service gains `onRefundFailed` (record + `orders.refund.failed` metric; no state change). A `payment.refund-limit` (test profile) makes the fake gateway decline a PS5 refund; `declinedRefundPublishesRefundFailedAndKeepsPaymentCaptured` (in the existing test class — reusing its context rather than spinning a second embedded Kafka) proves `PaymentRefundFailed` is emitted and the payment stays `CAPTURED`, never `REFUNDED` |

Walk 20 lessons:
- **Check the return value of anything that moves money.** `gateway.refund(...)` returned a `Result` that was dropped on the floor; the fake always-succeeds gateway hid it in every test until one deliberately declined.
- **"Unmodelled failure path" often means "silently mishandled," not "absent."** The code did run on a declined refund — it just lied about the outcome.
- **Reuse the limbo you already built.** No new alert was needed: REFUND_PENDING was already counted by `OrdersStuckConfirmed`, so a failed refund lands exactly where a stuck one does — a human with a runbook.

## Walk 21: the outbox insert that did a SELECT first (Nov 1, 2026)

Scope: a read of the persistence entities for JPA gotchas. `OutboxEvent` has an **app-assigned** `@Id UUID` (set in the constructor), no `@GeneratedValue`.

| Found | Why it mattered | Fix |
|---|---|---|
| With an assigned `@Id`, Spring Data's `save()` sees a non-null id and treats the row as existing → calls `merge()`, which issues a **`SELECT` before every `INSERT`**. The outbox is one of the most-written tables (a row per domain event), so every publish paid for an extra round-trip it never needed | Not wrong, but wasteful on the hot write path — doubled statements per event, more DB load exactly where throughput matters | `OutboxEvent implements Persistable<UUID>` with `isNew() == true`. Outbox rows are insert-only (the relay flips `published_at` via dirty checking, never `save()`), so `persist()` is always correct → a single `INSERT`, no `SELECT`. Compiles; existing outbox tests (`publishesOrderEventThroughTheOutbox`, `OutboxCleanupTest`) still pass in CI |

Noted, not changed: `ProcessedEvent` and `Payment` share the assigned-UUID pattern and are also insert-only via `save()`; the same `Persistable` treatment would help, but they are lower-write than the outbox — a follow-up, recorded rather than changed blind.

Walk 21 lesson: **an assigned `@Id` quietly turns `save()` into `merge()`.** If an entity is only ever inserted, say so with `Persistable.isNew()` — otherwise every "insert" is a SELECT + INSERT. Invisible in tests (correct, just extra SQL); you only see it in the query log.

## Walk 22: keeping the comprehension/debugging docs true after the code moved (Nov 3, 2026)

Scope: after a `git pull` fast-forwarded 31 commits (Walks 11–21 from another session), re-check that the `docs/comprehension/` (01–15) and `docs/debugging/` (D01–D07) material still matches the code it cites — because several of those walks changed code the docs describe. CLAUDE.md §2: a doc that disagrees with STATE gets fixed, not the other way round.

| Found | Why it mattered | Fix |
|---|---|---|
| **comprehension 02 (saga-refund) said the `RefundFailed` path was "an open item in STATE §4."** Walk 20 *implemented* it, so the doc now contradicted both the code and STATE | A reader prepping for an interview would describe a gap that no longer exists, and would mis-state the design (it claimed a `REFUND_FAILED` status that was never added) | Rewrote Q8/answer + E10: on a declined refund the payment stays **`CAPTURED`** (retryable), payment-service emits **`PaymentRefundFailed`**, order stays **`REFUND_PENDING`**, `OrdersStuckConfirmed` pages, a redelivery retries. Verified against `OrderConfirmedListener.refund`, `OrderService.onRefundFailed`, `PaymentEventListener` (routes `PaymentRefundFailed`), and `PaymentServiceApplicationTests.declinedRefundPublishesRefundFailedAndKeepsPaymentCaptured` |
| **comprehension 06 + debugging D05 described the SLI as `5xx + (non-5xx total − non-5xx within 1s)`.** Walk 14 redefined it: valid attempts are `status=~"[25].."`, bad = `5xx + slow-2xx`, with 4xx/429 excluded from both sides | The whole point of the SLO drill is a reader who can read the *actual* recording rule; "non-5xx" would now mismatch the file (`status=~"2.."`) | Replaced "non-5xx" with "2xx" throughout topic 06 (comprehension + notes) and D05; the `le="1.0"` empty-bucket lesson is unchanged |
| **The two series were only linked one way.** `docs/debugging/` pointed to its matching comprehension topics, but no comprehension topic (nor its README) pointed back to the drill that debugs it live | For a study loop ("learn the mechanism → now debug it"), the missing reverse links break the natural next step | Added a "Debug it live → Dxx" line to the 9 topics with a matching drill (01→D02, 03→D07, 04→D01, 05/12→D06, 06→D05, 09/13→D03, 11→D01/D02) and a sibling-series section to the comprehension README |

Verified clean (no change): a link-integrity pass over all 40 comprehension+debugging files — **every relative link resolves**; D03's claim that a *failure-rate* breaker can't catch "slow but up" — confirmed, the inventory breaker config has **no** `slowCallRateThreshold`; no stale test/alert/scenario **counts** in any of my docs; comprehension 04's "orchestrated saga timeout" is still correctly an open item in STATE §4.

Walk 22 lesson: **when you don't own the whole branch, your docs rot silently.** Another session changing the code is exactly when grounded docs go stale — pull first, then diff your citations against the new source. The cheapest guard is to cite file + test names (so a mismatch is greppable) and to re-run a link check after any batch edit.

### Honest status (Walk 22)
- Docs only; **not executed** here (no Docker/JDK — STATE §3, and the standing GUIDED-STUDY note). Fixes come from reading the current source, not a terminal. Not pushed (holding per Abhishek's "no push for an hour").

## Walk 23: the new CORS code, the heap claim, and a notes file the last walk missed (Nov 3, 2026)

Scope: review the code the pull added that touches security (`CorsConfig`, `WebCorsConfig` — CORS is a classic footgun), verify a specific number a debugging drill asserts, and finish the Walk-22 refund sync into the file it missed.

| Found | Why it mattered | Fix |
|---|---|---|
| **comprehension 02 `notes.md` still showed only the happy refund path** — the component diagram listed `PaymentCaptured/PaymentFailed/PaymentRefunded` (no `PaymentRefundFailed`), the `Kaise` step and understanding-check Q5 read as if the decline path were unbuilt. Walk 22 fixed `comprehension.md` but not its sibling `notes.md` | A split-brain topic — one file says "implemented", the other says "where would you add it" — is worse than either alone | Added `PaymentRefundFailed` to the event diagram, the decline branch to the `Kaise` refund step, reframed Q5, and extended the interview line (payment stays `CAPTURED`, no fake `REFUNDED`, redelivery retries) |

Verified clean (reviewed, no change needed):
- **CORS (`CorsConfig` order-service, `WebCorsConfig` inventory-service):** both default to `allowed-origin-patterns: http://localhost:*,http://127.0.0.1:*` (localhost only, **not** `*`), `allowCredentials` left **false** (Bearer tokens, no cookies), overridable via `APP_CORS_ALLOWED_ORIGIN_PATTERNS`, documented "dev only". This is the *safe* shape — it avoids the `allowedOrigins:"*"` + `allowCredentials:true` combination that would let any site ride a session. No finding. (It correctly uses `setAllowedOriginPatterns`, required when a pattern has a wildcard port.)
- **debugging D04 heap claim:** the Dockerfile sets `-XX:MaxRAMPercentage=75` (+ `-XX:+ExitOnOutOfMemoryError`), so heap ≈ 384Mi of a 512Mi limit — D04's "~384Mi, the other ~128Mi is non-heap" is correct, and the explicit `ExitOnOutOfMemoryError` reinforces the drill's "crash, don't limp" point.

Walk 23 lesson: **a two-file topic rots one file at a time.** When a paired doc (`comprehension.md` + `notes.md`) describes the same thing, a sync fix has to touch both — grep the sibling, not just the file you opened. And when you review new security code, name what you *checked for* (origins `*` + credentials), so "no finding" is a verdict, not a shrug.

## Walk 24: the lab console's endpoints, and a drill that existed but nothing listed (Nov 3, 2026)

Scope: the new `labs/` folder is what Abhishek will actually click during the "test phase", so verify the console's API calls against the real controllers; and close the loop on debugging **D07** (added + pushed earlier, `07761ba`) whose index entries were never updated.

| Found | Why it mattered | Fix |
|---|---|---|
| **D07 (duplicate-emails drill) existed as a file but no index referenced it.** `docs/debugging/README.md` (table + Status), `docs/INDEX.md`, `docs/STATE.md §1`, and `labs/README.md` all still said "D01–D06" — and worse, the debugging README listed "duplicate charges" as a *future* drill when D07 **is** exactly that, already written | An un-indexed doc is an invisible doc; the reader never reaches D07, and the "Aage (planned)" line promises something that's already done — an overclaim-in-reverse | Added the D07 row to the debugging index, moved it out of the "planned" list, and bumped "D01–D06" → "D01–D07" in INDEX, STATE §1 and labs/README |

Verified clean (reviewed, no change):
- **`labs/lab-console.html`** API calls all match the code: `http://localhost:8081` `/api/v1/orders` (+ `/{id}`), `http://localhost:8082` `/api/v1/reservations` (+ `/{orderRef}`), Keycloak `8180` `/realms/shopflow/protocol/openid-connect/token`, the `Idempotency-Key` header. Ports and paths are correct, so the console will actually talk to the stack when Abhishek runs it. No change.

Walk 24 lesson: **"built and pushed" isn't "discoverable."** A doc added without updating every index that enumerates its series is stranded — and a "planned" list that still names the thing you just built quietly lies. When you add item N, grep the ranges (`D01–D0x`, counts) the same way you grep file links.

### Honest status (Walks 22–24)
- All three walks are **docs only**, reviewed against current source, **not executed** (no Docker/JDK; GUIDED-STUDY). Committed locally, **not pushed** (holding per Abhishek's "no push for an hour"); origin is ahead-counter clean once pushed later.

## Walk 25: verifying the new study docs tell the truth (Nov 3, 2026)

Scope: the pull added big revision docs (`LLD-DESIGN-PATTERNS.md`, etc.) Abhishek will study from; spot-check their most *checkable* claims against the code, because a confidently-wrong interview line is worse than none. No fixes — a clean verification pass (recorded because the claims are interview-load-bearing).

Verified correct (no change):
- **LLD #7 "Optimistic Locking (@Version) → 409":** `orders` has a `version` column (V1 migration) and `GlobalExceptionHandler` maps `OptimisticLockingFailureException` → `HttpStatus.CONFLICT` with the exact "@Version mismatch … loser gets 409" comment. The claim holds end to end.
- **The whole error→status map my comprehension/debugging docs lean on**, read off the one handler: `OrderNotFound`→404, `OrderNotCancellable`/`DataIntegrityViolation`/optimistic-lock→409, `InventoryUnavailable` & downstream `RestClient`/`CallNotPermitted`→503 (the 503 carries an `orderId` property, not an order body — consistent with D04/topic-04 observing via the DB), `IdempotencyKeyConflict`→422, `RequestNotPermitted`→429. Every status code the labs assert is backed by this handler.
- **LLD #1/#4/#8/#15 vs code:** `PaymentGateway` Strategy + `charge`/`refund` `Result` (Walk 20), `onPaymentFailed` compensation, `decrementStock` atomic conditional UPDATE, and the OCP example (`PaymentRefundFailed` = one new switch case) all match.

Walk 25 lesson: **a study doc is a set of claims, each one greppable.** The fastest way to trust (or break) "in my project, X does Y" is to open the one file that would make it false — here, the single `GlobalExceptionHandler` validates a dozen status-code lines at once.

### Honest status (Walks 22–25)
- Docs/review only; **not executed** (no Docker/JDK; GUIDED-STUDY). Walks 22–25 committed **locally, not pushed** (holding per "no push for an hour") — 4 local commits ahead of `origin/master`.

## Walk 26: the visual flow that still drew only the happy refund (Nov 3, 2026)

Scope: the same Walk-20 refund-decline sync, chased into the other study docs (`VISUAL-FLOWS.md`, `HLD-SYSTEM-DESIGN.md`) — because a state diagram people learn from is exactly where a missing branch mis-teaches.

| Found | Why it mattered | Fix |
|---|---|---|
| **`VISUAL-FLOWS.md`'s order state machine + refund sequence drew only `REFUND_PENDING → REFUNDED` (PaymentRefunded).** No decline branch — a reader studying the diagram would believe a refund always succeeds, the same gap Walk 22/23 fixed in comprehension 02 | A visual is the thing people memorize; an incomplete state machine is a wrong mental model that surfaces in an interview | Added the self-loop `REFUND_PENDING --> REFUND_PENDING: PaymentRefundFailed (declined → stays CAPTURED, alert + retry — Walk 20)` to the state diagram, a note to the saga sequence, and the decline clause to the "Kaise" idempotency line |

Verified correct (no change): `HLD-SYSTEM-DESIGN.md` **already** carries the decline path ("refund declined: `PaymentRefundFailed`, order REFUND_PENDING, human (Walk 20)"); and a sweep of all three big docs for stale **SLI** wording (Walk 14's `non-5xx`→`2xx`) found **none** — only my own comprehension 06/D05 had used the old term, and those were already fixed.

Walk 26 lesson: **one code change fans out across every doc that drew the old picture.** After fixing a mechanism doc, grep *every* place that renders the same flow — prose, a Mermaid diagram, a sequence note — not just the first file. The refund-decline of Walk 20 touched four of my files and one of theirs; each needed finding separately.

### Honest status (Walks 22–26)
- Docs/review only; **not executed** (no Docker/JDK; GUIDED-STUDY). Five local commits ahead of `origin/master`, **not pushed** (holding per "no push for an hour"). When Abhishek lifts the hold, one `git push` ships Walks 22–26 together.

## Walk 27: the study doc was right, and it exposed a gap in mine (Nov 3, 2026)

Scope: review `INDEXING-HIBERNATE.md` (the other session's 420-line DB/JPA doc) against the code, and act on anything it surfaces.

Verified correct (no change to the study doc — its checkable claims all hold):
- The whole §3 index table against the migrations: `orders` PK/`order_ref`/`idempotency_key`/`idx_orders_created_at` (V1), `idx_orders_customer_created`/`idx_orders_status_updated` (V3), `payment` PK `event_id` + unique `order_ref` (V1), `outbox_event idx_outbox_pending` (V2), `processed_event` PK (V5).
- **§11's SKIP LOCKED claim** — the load-bearing one: `OutboxRepository.findUnpublished` really is `@Lock(PESSIMISTIC_WRITE)` + `@QueryHints(lock.timeout = "-2")` over `where publishedAt is null order by createdAt`, and its own Javadoc says "renders as FOR UPDATE SKIP LOCKED … several order-service pods can run the relay … without publishing the same row twice." Accurate.
- §10 `@Version` → 409 (already confirmed Walk 25), §12 `decrementStock` flush/clear, §13 `TransactionTemplate` self-invocation.

| Found | Why it mattered | Fix |
|---|---|---|
| **My comprehension 01 (outbox) never mentioned the multi-pod relay / `SKIP LOCKED`.** The passage described a single relay; it omitted that the HPA runs the relay on every replica and `FOR UPDATE SKIP LOCKED` is what stops concurrent double-publish | It's an interview-gold detail (pessimistic lock + SKIP LOCKED, multi-consumer safety) that the grounded code has and the comprehension didn't teach — a hole exactly where a follow-up question lands | Added a passage paragraph, a new Transfer question (Q10: "3 replicas each run the relay — what stops triple-publish, and why no blocking?") with its answer (renumbered the spot-the-flaw to Q11), an interview-concepts bullet, and the `Kaise`/understanding-check/interview-line in `notes.md` |

Walk 27 lesson: **reviewing someone else's doc is also a mirror.** The fastest way to find what *your* material is missing is to read a parallel doc on the same system — INDEXING taught SKIP LOCKED thoroughly, which made the silence in comprehension 01 obvious. Cross-read, don't just self-read.

### Honest status (Walks 22–27)
- Docs/review only; **not executed** (no Docker/JDK; GUIDED-STUDY). Six local commits ahead of `origin/master`, **not pushed** (holding per "no push"). One `git push` ships Walks 22–27 together when the hold lifts.

## Walk 28: three new debugging drills — and a bug I wrote into one (Nov 3, 2026)

Scope: extend the debugging series with the three highest-value planned drills (the "real-time debugging" skill Abhishek is training for), grounded in shopflow, and index them properly this time (the D07 miss from Walk 24 is the counter-example).

Built: **D08** (lag on one partition only → poison pill + a DLT topic that didn't exist → head-of-line blocking is *per-partition*), **D09** (blanket 401 after an IdP migration → wrong `JWT_ISSUER_URI`; teaches 401=auth-layer vs 403=authz-layer, lazy-JWKS "Ready but not working"), **D10** (Redis down → DB on fire → fail-open cache converts a cache outage into DB *load*, not errors; hit-rate `1/(1−h)` = blast radius, hot-key stampede, RED-to-triage/USE-to-localize).

| Found | Why it mattered | Fix |
|---|---|---|
| **D08's first draft invented a bug that isn't in the code.** I wrote the poison pill as "unknown SKU → `priceOf` returns null → NPE in `charge()`". But `PriceList.priceOf` is `getOrDefault(sku, 999.00)` — it **never returns null**; there is no such NPE | A debugging drill whose "root cause" can't actually happen in the code teaches a fiction — the exact opposite of "grounded in real ShopFlow" | Re-grounded the pill to a **malformed payload** that `objectMapper.readValue` can't parse (a real poison pill the `DefaultErrorHandler` would dead-letter *if the DLT topic existed*), and pointed the recurring fix at the Schema-Registry open item instead of a non-existent `priceOf` bug |

Indexed in the same commit (the Walk-24 lesson applied): debugging `README` table + Status (now D01–D10, the three dropped from "planned"), `INDEX.md`, `STATE.md §1`, the comprehension README pairing line, and reverse "Debug it live" links on topics 07/10/11/12. Link-integrity re-run over 43 files: all resolve.

Walk 28 lesson: **the fastest way to write a fake drill is to recall the code instead of reading it.** I "remembered" an unknown-SKU NPE; the actual `getOrDefault` default makes it impossible. Open the file the claim depends on *before* writing the claim, not after — the same discipline that catches someone else's stale doc catches your own fresh one.

### Honest status (Walks 22–28)
- Docs/review only; **not executed** (no Docker/JDK; GUIDED-STUDY). Seven local commits ahead of `origin/master`, **not pushed** (holding per "no push"). One `git push` ships Walks 22–28 together when the hold lifts.

## Walk 29: three more debugging drills (D11–D13) (Nov 3, 2026)

Scope: finish the debugging series' planned list — the three remaining high-value scenarios — each grounded in shopflow and indexed in the same commit.

Built: **D11** (inventory blips → order-service has zero endpoints → a readiness probe pointed at the *aggregate* `/actuator/health` coupled availability to a downstream → cascade; teaches "all replicas unhealthy at once + each healthy = shared config, not instance failure"), **D12** (DLT at 9,000 records, zero lag, no alert → a working dead-letter handler silently eating a systematic failure after a field *rename* that `ignoreUnknown` doesn't protect against → recovery is **fix-then-replay**, safe only because consumers are idempotent → alert on the escape hatch), **D13** (rollout "in progress" 20 min → **paused-by-design vs auto-aborted vs genuinely stuck**, read from one `kubectl argo rollouts get`; don't fight your own gates; `promote` trades soak time for speed).

Indexed in the same commit: debugging `README` (D01–D13, planned list refreshed), `INDEX.md`, `STATE.md §1`, the comprehension README pairing line, and reverse links on topics 07/11/15. Link-integrity over **46** files: all resolve. No invented bugs this time — each root cause (aggregate-health readiness, field-rename past `ignoreUnknown`, canary pause semantics) is a real property of the code/manifests cited.

Walk 29 lesson: **a debugging-drill series is only as trustworthy as its weakest invented symptom** (Walk 28's `priceOf` NPE). D11–D13 were written straight from the manifests/handlers they cite (`deployment.yaml` readiness group, `KafkaErrorConfig` + the `ignoreUnknown` copies, `order-service-canary.yaml` steps), so the "root cause" in each is something that can actually happen here.

### Honest status (Walks 22–29)
- Docs/review only; **not executed** (no Docker/JDK; GUIDED-STUDY). Debugging series now **D01–D13**; comprehension 15 topics, all synced/enriched; 46-file link check clean. Local commits ahead of `origin/master`, **not pushed** (holding per "no push"). One `git push` ships Walks 22–29 together when the hold lifts.

## Walk 30: two more k8s drills (D14, D15), both read off the manifest (Nov 3, 2026)

Scope: two more debugging drills, deliberately **grounded in the real manifest** (the Walk-28 lesson — write the symptom from the file, not from memory).

Built: **D14** (every deploy throws a few seconds of 502/connection-reset → a "tidy-up" removed the container `lifecycle.preStop: sleep 5`, so SIGTERM wins the race against endpoint-deregistration; teaches 502≠500, preStop=stop-new vs graceful=finish-old, zero-downtime = add-before-remove + stop-new + finish-old), **D15** (replicas flap 2↔5 all day on flat traffic → a removed `behavior.scaleDown.stabilizationWindowSeconds: 300` + a JVM's twitchy CPU hovering at the 70% target; teaches HPA's up-fast/down-slow asymmetry, why raising the target only masks it, and request-rate as a smoother metric than CPU).

Both root causes are **removed-config regressions against the actual files**: `deployment.yaml` really has `lifecycle.preStop: sleep 5` + `server.shutdown: graceful` (D14), and `hpa.yaml` really has `scaleDown.stabilizationWindowSeconds: 300` + CPU `averageUtilization: 70` of a `250m` request (D15) — so "someone deleted it" is a plausible, checkable regression, not an invented bug.

Indexed in the same commit: debugging `README` (D01–D15), `INDEX.md`, `STATE.md §1`, comprehension README pairing + reverse links on topics 07/15. Link-integrity over **48** files: all resolve.

Walk 30 lesson: **the best drills are "someone deleted the line that was protecting you."** Reading the manifest first (`preStop`, `stabilizationWindowSeconds`) turns a vague "deploys are flaky" into a specific, grounded regression — and doubles as teaching what that line is *for*.

### Honest status (Walks 22–30)
- Docs/review only; **not executed** (no Docker/JDK; GUIDED-STUDY). Debugging series now **D01–D15** (15 drills); comprehension 15 topics, all synced/enriched; 48-file link check clean. Local commits ahead of `origin/master`, **not pushed** (holding per "no push"). One `git push` ships Walks 22–30 together when the hold lifts.

## Walk 31: QA sweep — do the drills cite alerts that actually exist? (Nov 3, 2026)

Scope: having written 15 drills quickly, grep every **alert name** they cite and check it against `shopflow/monitoring/*.yml` — the fastest way to catch an over-claim before it becomes study material.

| Found | Why it mattered | Fix |
|---|---|---|
| **D04 said `KubePodCrashLooping` "fires" as if it were a ShopFlow alert.** It isn't in `monitoring/` — it's a standard **kube-prometheus-stack** platform alert; ShopFlow's own rules are app-level (`OrdersStuckConfirmed`, `OutboxBacklogGrowing`, `KafkaConsumerLagHigh`, `CheckoutSLOBurnRate*`, `PaymentFailureRateHigh`, `InventoryCircuitOpen`, `ServiceDown`, `HighErrorRate`, `HighP99…`) | A reader would claim an alert the project doesn't define — the kind of specific-but-wrong detail an interviewer catches | Reworded D04 to attribute `KubePodCrashLooping` to the platform (kube-prometheus-stack) and note ShopFlow's rules are app-level, not pod-level |

Verified correct (no change): the other four alert names the drills use (`OrdersStuckConfirmed`, `OutboxBacklogGrowing`, `KafkaConsumerLagHigh`, `CheckoutSLOBurnRateFast`) are all defined in `monitoring/`; and the metric names (`orders_stuck_confirmed`, `outbox_unpublished`, `resilience4j_circuitbreaker_state`, `payments_duplicates_total`, `inventory_reservations_rejected_total`, `http_server_requests_seconds_*`) all map to real `MeterRegistry`/Micrometer sources. (Noted for later: `InventoryCircuitOpen` is a real alert the resilience drills D03/D09 could cite but don't need to.)

Walk 31 lesson: **a cited alert/metric name is a claim; grep it against the rules file.** Project-specific names (`OrdersStuckConfirmed`) and platform names (`KubePodCrashLooping`) read the same in prose but one is yours and one isn't — say which.

### Honest status (Walks 22–31)
- Docs/review only; **not executed** (no Docker/JDK; GUIDED-STUDY). Debugging series **D01–D15**; comprehension 15; all synced/enriched/QA'd; links clean. Local commits ahead of `origin/master`, **not pushed** (holding per "no push"). One `git push` ships Walks 22–31 when the hold lifts.

## Walk 32: verifying the fast-written "Code + dry run" snippets (Nov 3, 2026)

Scope: the enrichment pass added a `Code + dry run` section to every comprehension topic's `notes.md` (01–17), written quickly — some from memory of the code. The D08 fiasco (an invented NPE) is the warning: a snippet that misquotes the code teaches a lie. So grep each snippet's **checkable values** (config constants, method signatures, behaviour) against the real source.

Verified correct — **no fixes** (a clean verification pass; recorded because the snippets are now study material):
- **09 resilience:** `connect-timeout: 1s`, `read-timeout: 2s`, `max-attempts: 3`, `wait-duration: 200ms`, `sliding-window-size: 10`, `minimum-number-of-calls: 5`, `failure-rate-threshold: 50`, `wait-duration-in-open-state: 10s`, `ignore-exceptions: InventoryRejectedException` — all match `application.yml` exactly.
- **11 Kafka:** `new ExponentialBackOff(500L, 2.0)` + `setMaxElapsedTime(10_000L)` — matches `KafkaErrorConfig`.
- **12 caching:** `time-to-live: 60s` — matches inventory `application.yml`.
- **06 SLO:** the fix line `management.metrics.distribution.slo.http.server.requests: 1s` — present and exact.
- **Code shapes:** `OrderService.cancel` (isPaid→requestRefund→REFUND_PENDING; else release+cancel), `OrderService.get` (findById→filter mayAccess→404), `placeOrder` (findByIdempotencyKey + ownership), `decrementStock` (`… where quantity >= :qty`) — all match the real methods. The dry-run traces (PS5 qty1→PAID, qty2→CANCELLED via the 100000 charge limit; breaker open after 50%/10 → fast-FAILED) are consistent with the code.
- Honest caveat kept in mind: a few snippets are **abbreviated** (e.g. 09's `.onStatus(CONFLICT, …)` vs the real `status -> status.isSameCodeAs(HttpStatus.CONFLICT)`; 10's matcher list trimmed) — simplified for readability, not wrong; the exact code is one click away via the cited file.

Walk 32 lesson: **enrichment written at speed is exactly where a D08 hides.** The cheapest insurance is a grep of every constant/signature in a new snippet against its source file — values, not vibes. This pass found them all accurate, which is the result you *verify*, not assume.

### Honest status (Walks 22–32)
- Docs/review only; **not executed** (no Docker/JDK; GUIDED-STUDY). Comprehension **01–20** (01–17 Code+dry-run verified, 02/03/05/10 Test-karo); debugging **D01–D15**; all synced/enriched/verified; links clean. Local commits ahead of `origin/master`, **not pushed** (per "local hi, push mat karna").

## Walk 33: the DB connection pool was "10" in three places — it's 5 (Nov 4, 2026)

Scope: audit the debugging drills (D01–D15) and the new topics (18–20) against source for any claim that drifted — and cross-check **numbers** between docs (the easiest kind of inconsistency to ship).

Verified correct (no change): D12's `@JsonIgnoreProperties(ignoreUnknown = true)` is real on all three event copies (notification `OrderEvent`, order `PaymentEvent`, payment `OrderEvent`) — so its "ignore-unknown tolerates adds, not renames" reasoning is grounded; `JwtRolesConverter` really reads `cognito:groups` else `realm_access.roles` → `ROLE_*` (D09); `hpa.yaml` (min 2 / max 6 / CPU 70 / stabilization 300) and `deployment.yaml` (maxUnavailable 0 / grace 45 / preStop) match D14/D15/topic-18; `backup-cronjob.yaml` and `irsa.tf` match topics 19/20. A **numeric sweep** confirmed the rest are consistent with source: Kafka partitions **3 local** (`KAFKA_NUM_PARTITIONS: 3`) / **6 MSK** (`msk.tf num.partitions=6`), memory **512Mi limit / 384Mi request / ~128Mi non-heap** (D04 vs `deployment.yaml`), and the CI OIDC subject `repo:<repo>:ref:refs/heads/main` + `aud: sts.amazonaws.com` (`ci-oidc.tf`) exactly as topic 20 states.

| Found | Why it mattered | Fix |
|---|---|---|
| **The DB connection pool was cited as "10" in topic 16, D03 and D10, but every service ships `DB_POOL_SIZE=5` in k8s** (`k8s/base/*/deployment.yaml`), and `HLD-SYSTEM-DESIGN.md` states "pool **5**/pod × HPA 10 × services ≈ 100 < max_connections 200". The app *default* is 10 (`application.yml` `${DB_POOL_SIZE:10}`, used only in local compose), so "10" wasn't nonsense — but it **contradicted the architecture doc and the deployed config**, and the "budget" math only works at 5 | A reader quoting "pool of 10" would mismatch both the HLD and the real manifests — and the connection-budget reasoning (why the pool is *small*) falls apart at 10×10×services | Changed the canonical number to **5 per pod** across topic 16 (passage/answers/hands-on/notes/interview-line), D03 (`5/5` saturation), and D10 (`5/5`), each noting the app default is 10 (local compose). Now consistent with `HLD`, `EASY-NOTES`, `SELF-WALK` Walk 2 |

Walk 33 lesson: **numbers are the easiest thing to get inconsistent across many docs, and the easiest to grep.** One config value (`DB_POOL_SIZE=5`) is the source of truth; three docs had drifted to the framework default (10). When a value appears in the architecture doc, make every other doc cite *that*, not the library default.

## Walk 34–35: numeric sweep + citation + HLD audit (Nov 4, 2026)

Scope: extend Walk 33's number check to the rest of the docs and the big study doc.
- **Numeric sweep (clean):** Kafka partitions (3 local / 6 MSK), memory (512Mi/384Mi/~128Mi), rate-limit 50/s/pod, k6 flash-sale 3/300 / `orders_confirmed==3`, p95<800/p99<300, CI OIDC subject — all match source.
- **Path-citation check (clean):** every `` `path.ext` `` citation in comprehension/debugging maps to a real file; the ones a strict resolver flagged (`config/CacheConfig.java`, `security/SecurityConfig.java`, `values/order-service.yaml`, `monitoring/grafana/.../datasources.yml`, …) are intentional **package-tail / ellipsis shorthand**, not broken — each resolves to an existing file.
- **HLD-SYSTEM-DESIGN.md audit (clean):** its "asli numbers" all hold — `KAFKA_NUM_PARTITIONS=3`, pool **5**/pod × HPA 10 × 2 services ≈ 100 < `max_connections=200` (RDS 300), MSK `replication.factor=3`/`min.insync.replicas=2`/`num.partitions=6`, rate 50/s/pod, flash-sale 3/300. HLD was the **reliable reference** here — it's where the correct DB-pool (5) came from, against which topic 16/D03/D10 had drifted (Walk 33 fix).

Walk 34–35 lesson: after one number drifts (the DB pool), **sweep the same class of claim everywhere** — partitions, memory, OIDC subjects, file citations — because a single drift usually means the habit (quoting the library default, abbreviating a path) repeated. This sweep found the suite otherwise consistent.

### Honest status (Walks 22–35)
- Docs/review only; **not executed** (no Docker/JDK; GUIDED-STUDY). All claims re-verified against source; DB-pool number consistent (5/pod); numbers/citations/HLD audited clean; links clean. In-sync with `origin/master` (pushed).

## Walk 36: the refund-failure metric nobody could see (Nov 8, 2026)

Scope: close a gap Walk 20 left. Walk 20 added a `payments.refund.failed` counter when the processor declines a refund, but **no alert, no runbook** — the repo's own rule (STATE §5: a new failure signal gets an alert + unit test + runbook) wasn't met, and the Grafana dashboard doesn't plot it either. So a declined refund was recorded but invisible until `OrdersStuckConfirmed` fired ~15 min later for a different reason.

First, the self-walk also **verified the Grafana dashboard** (`shopflow-red.json`): all 14 panel expressions map to metrics/recording rules that actually exist (`service:*` RED rules, `sli:checkout_error_ratio:*`, `orders_total`/`payments_total`, `outbox_unpublished`, `kafka_consumer_fetch_manager_records_lag_max`, `resilience4j_circuitbreaker_not_permitted_calls_total`, `hikaricp_connections_*`, `orders_stuck_confirmed`). No broken panels.

| Found | Why it mattered | Fix |
|---|---|---|
| `payments_refund_failed_total` had no alert/runbook | A declined refund means a customer is owed money and the order is stuck in `REFUND_PENDING`; relying on the slower `OrdersStuckConfirmed` backstop buries a known, actionable failure | Added a **`PaymentRefundFailed`** alert (`increase(payments_refund_failed_total[15m]) > 0`, severity ticket — money is safe with us, not a 3 AM page, but must not be ignored), two promtool unit tests (ticks up → fires; flat → silent), and a runbook (how to see which orders, why the decline, how to resolve without ever faking REFUNDED). Distinct from `OrdersStuckConfirmed`: faster and names the cause (decline, not lag) |

Walk 36 lesson: **a metric without an alert is a number nobody reads.** Walk 20 did the hard correctness part (stop faking the refund) but left the signal mute; completing the loop is alert + runbook + test, exactly the rule the repo already states. (Verified in CI — no Docker/JDK locally this session.)

## Walk 38: three more entities doing a wasted SELECT before every INSERT (Nov 8, 2026)

Scope: finish the deferred Walk-21 follow-up (STATE §4). Walk 21 made `OutboxEvent implements Persistable<UUID>` so its assigned-UUID `save()` stops doing `merge()`+SELECT. Three other entities share the exact same shape — an **assigned** `@Id` (not generated), **insert-only** lifecycle — and were still paying the merge tax.

The mechanism (clear as whiskey): Spring Data's `SimpleJpaRepository.save()` calls `em.persist()` only when the entity "is new", else `em.merge()`. With no `@Version` and an **assigned** id, its default `isNew()` sees a non-null id and says "not new" → `merge()`, which issues a **SELECT** to check if the row exists before the INSERT. For a row we *know* is brand new (we just minted the UUID), that SELECT is pure waste — and worse, it's one extra round-trip inside the consumer's transaction, on the hot path of every Kafka message.

| Found | Why it mattered | Fix |
|---|---|---|
| `order-service` `ProcessedEvent`, `notification-service` `ProcessedEvent`, `payment-service` `Payment` — all assigned-UUID, insert-only — did `merge()`+SELECT on `save()` | Every consumed event does a `processed_event` insert for idempotency bookkeeping; `Payment` is inserted once per `OrderConfirmed`. That's a needless SELECT per message, in-transaction, on the saga hot path | `implements Persistable<UUID>` + `getId()` returning the id field + `isNew(){return true;}` → `persist()`, a plain INSERT. Verified each is insert-only: both `ProcessedEvent`s are only ever `new`+`save()`; `Payment`'s refund mutates the loaded entity via dirty-checking (`markRefunded`), never `save()`, so forcing `isNew=true` can't corrupt an update path |

Why `isNew(){return true;}` is safe here and not a hack: these rows are **never updated through `save()`**. The idempotency guard is the primary key itself — a duplicate `eventId` fails the INSERT (caught and treated as "already processed"), which is the behaviour we want; it was never relying on merge's SELECT. If any of these ever gained an update-via-save path, `isNew` would have to become `createdAt == null`-style; a comment on each class says so.

**Closure (swept all 7 entities):** of the repo's JPA entities, the four with an assigned id are now all `Persistable` — `OutboxEvent` (Walk 21) + these three (Walk 38). The other three — `Product`, `Reservation`, `Order` — use `@GeneratedValue(IDENTITY)`, so the default `isNew()` already works (id is null pre-insert → persist, non-null post-insert → merge on a real update); `Order` additionally carries `@Version` and is a genuinely-updated aggregate, so its `merge()` is correct and must stay. Nothing left in this class.

Walk 38 lesson: **an assigned `@Id` silently turns every `save()` into a read-then-write.** When a table is insert-only, `Persistable` with `isNew()==true` is the honest declaration of intent and drops a round-trip from the hot path. The tell is "assigned id + no `@Version` + we never call `save()` on a loaded instance." (Verified in CI — no Docker/JDK locally this session; existing idempotency/outbox tests cover correctness.)

## Walk 39: retry without jitter is a thundering herd waiting to happen (Nov 8, 2026)

Scope: the resilience config review. `InventoryClient.reserve/release` is wrapped `Retry(CircuitBreaker(call))`, and the config is otherwise excellent — retry is a **whitelist** (`ResourceAccessException` + `HttpServerErrorException` only, so a 409/404 business "no" is never retried), and the breaker **ignores** `InventoryRejectedException` (out-of-stock doesn't trip the circuit). Verified correct, no change there. But one gap, which the interview notes had themselves flagged as a TODO: **exponential backoff with no jitter.**

| Found | Why it mattered | Fix |
|---|---|---|
| `resilience4j.retry.instances.inventory` had `enable-exponential-backoff` (200ms→400ms) but **no randomization** | When inventory-service blips, *every* in-flight order across *every* order-service pod fails at ~the same instant, then all retry at 200ms, then all at 400ms — synchronized waves that hammer a recovering service exactly when it's weakest (a self-inflicted thundering herd). The breaker helps, but jitter is the cheaper first line | Added `enable-randomized-wait: true` + `randomized-wait-factor: 0.5` → resilience4j builds `IntervalFunction.ofExponentialRandomBackoff`, so each wait is ±50% (200ms→[100,300], 400ms→[200,600]). Pods de-synchronize; load spreads instead of spiking |

Why it's safe with the tests: `application-test.yml` only overrides `wait-duration` (→10ms) and inherits the rest, so the test instance now also randomizes — but every retry/breaker test asserts on **call counts** (`inventory.verify(3, …)`, `verify(1, …)`) and breaker **state**, never on timing. Jitter changes *when* a retry fires, not *how many*; attempt count is still `max-attempts: 3`. The base config already combined `wait-duration` + exponential (CI green), so adding randomized just selects the combined interval function — no startup conflict (the resilience4j issue #2378 conflict is specific to inheriting `wait-duration` from a shared `default` config, which we don't use).

Walk 39 lesson: **exponential backoff spaces out *one* client's retries; jitter spaces out *all* clients' retries.** Without randomization, horizontal scale turns a downstream blip into a synchronized retry storm. It's a one-line config change and the single most common real-world retry mistake interviewers probe for. (Verified in CI — no Docker/JDK locally this session; order-service retry/breaker tests load the context and assert call counts, unaffected by timing.)

## Walk 40: the dead-letter topic nobody was watching (Nov 8, 2026)

Scope: Kafka error-handling review. All three consumers have the same `KafkaErrorConfig` (retry with exponential backoff 500ms×2 capped at ~10s, then `DeadLetterPublishingRecoverer` → `.DLT`) — verified consistent and correct. But Walk 36's question again: **who finds out?** A grep across `alert-rules.yml`, the recording rules, the Grafana dashboard and the runbooks found **zero mention of the DLTs**, and there is no broker-side exporter. EASY-NOTES even says "DLT pe alert/ticket" — the docs promised an alert that did not exist.

| Found | Why it mattered | Fix |
|---|---|---|
| A record moved to `orders.events.DLT` / `payments.events.DLT` produced **no signal anywhere** | Dead-lettering un-blocks the partition, but the event's side effect didn't happen — an email never sent, a payment outcome never applied. Nothing consumes the DLTs, so the event is **silently lost** until a human notices the missing side effect (possibly days later) | 1) each `KafkaErrorConfig` now wraps the recoverer: `deadLetter.accept(record, ex); counter.increment();` → `kafka.dead.lettered` (incremented only **after** the DLT publish succeeded; a failed publish throws → record retried, not counted). 2) `KafkaMessageDeadLettered` alert (`sum by (application) (increase(kafka_dead_lettered_total[15m])) > 0`, ticket, labelled by service). 3) promtool tests 9 (ticks → fires with the right label) + 9b (flat → silent). 4) runbook `KafkaMessageDeadLettered.md` (inspect DLT headers, cause table, idempotent replay) + README row. 5) poison-pill test now also asserts the counter ticks |

Design note: the counter is incremented *after* `accept()` so the metric means "safely parked on the DLT", not "we tried". Alert is a **ticket**, not a page — the pipeline is healthy, but every DLT record is owed a replay. Replay is safe because every consumer is idempotent (`processed_event` / PK dedupe — Walks 38's entities are exactly this bookkeeping).

Walk 40 lesson: **a dead-letter topic without an alert is a graveyard, not a parking lot.** The DLT pattern only "handles" failure if something routes a human to it; otherwise it converts a loud failure (blocked partition) into a silent one (lost event). Same lesson as Walk 36, one level up the stack — and the docs claiming "DLT pe alert" before one existed is exactly the doc-vs-reality drift STATE §2 exists to catch. (Verified in CI — promtool + the extended poison-pill test.)

## Walk 41: the failure signals get a dashboard panel (Nov 8, 2026)

Scope: close the gap Walk 36 itself recorded — "the Grafana dashboard doesn't plot it either." `payments_refund_failed_total` (Walk 36) and now `kafka_dead_lettered_total` (Walk 40) had alerts + runbooks but no place on `shopflow-red.json`, so during an incident you could *get* the ticket but not *see* the signal next to the RED metrics you're already staring at.

| Found | Why it mattered | Fix |
|---|---|---|
| The two "money/data at risk" counters were alert-only, invisible on the dashboard | During triage you correlate: did the refund decline coincide with the breaker opening? with consumer lag? A signal that lives only in Alertmanager can't be correlated visually | New stat panel 12 ("Failure signals (15m): refunds declined / dead-lettered") next to the stuck-orders stat: `sum(increase(payments_refund_failed_total[15m]))` + `sum(increase(kafka_dead_lettered_total[15m]))`, green at 0, red at ≥1 — same threshold style as panel 11. JSON validated (12 panels) |

Walk 41 lesson: **an alert tells you *that* something broke; the dashboard is where you see *what else* broke with it.** Every alerted signal deserves a spot next to the metrics you correlate it against — otherwise the on-call pivots between tools during the worst five minutes.

## Walk 42: the price list that invented prices (Nov 8, 2026)

Scope: payment-service charge/refund paths, fresh eyes. The Walk-20 refund logic and the eventId-PK idempotency are solid (re-verified). Two silent-wrongness problems found, both in what the code does when its assumptions break.

| Found | Why it mattered | Fix |
|---|---|---|
| `PriceList.priceOf` had `getOrDefault(sku, 999.00)`: an unknown sku was **silently charged ₹999** | Inventory's product catalog (Flyway seed) and payment's `PriceList` are two hand-maintained lists. Add a product to inventory, forget `PriceList` → every order for it charges a **made-up price** — the customer pays the wrong amount and nothing anywhere flags it. (Walk 28 had even caught a drill draft wrongly claiming this throws an NPE — it never failed, which is exactly the problem) | `priceOf` returns `Optional`; on empty the charge is **declined** (`no price for sku <X>`) through the normal failure path: FAILED payment row (idempotent via eventId PK), `PaymentFailed` event → order-service releases stock + CANCELLED, `payments_total{status="FAILED"}` feeds the existing `PaymentFailureRateHigh` alert, runbook row added. New test `unknownSkuIsDeclinedNotChargedAMadeUpPrice` in the shared-context test class |
| `refund()`'s no-op paths were **silent**: no payment row at all, or a non-CAPTURED payment → `Optional.filter().ifPresent()` quietly did nothing | An `OrderRefundPending` with no payment row is an upstream data problem; the order then sits in REFUND_PENDING until `OrdersStuckConfirmed` fires — and the operator finds **zero log lines** explaining why no refund ever happened | Rewrote the chain as guard clauses: missing row → `log.warn` ("needs a human"), non-CAPTURED → `log.info` with the actual status (REFUNDED = normal duplicate; FAILED = upstream state-machine violation). Behaviour unchanged, triage no longer blind |

Walk 42 lesson: **never invent an amount of money, and never no-op in silence.** A fallback price turns a config gap into a wrong charge; an unlogged early-return turns a data bug into a mystery. Fail loudly through the paths that already exist (decline → cancel → release; warn → runbook). (Verified in CI — new test + existing 50+ suite.)

## Walk 43: the cancel/charge race that ate the customer's money (Nov 8, 2026)

Scope: `OrderService` saga handlers, fresh eyes. Found the best bug of this block — a **choreography race with real money on the line**.

The race: an order is CONFIRMED and `OrderConfirmed` is on the topic. payment-service will charge it *whenever it gets there* — with consumer lag or a pod restart that's minutes, not milliseconds. In that window the customer cancels: `cancel()` sees CONFIRMED (cancellable — no money moved *yet*), releases the stock, saves CANCELLED. Then the capture lands: `onPaymentCaptured` was `filter(Order::isConfirmed)` → CANCELLED fails the filter → **silent no-op**. payment-service ignores `OrderCancelled` (not its event). Net: **money captured, order CANCELLED, no refund ever triggered, nothing logged.** The payment row sits CAPTURED forever; the customer's card was charged for an order the UI shows as cancelled.

| Found | Why it mattered | Fix |
|---|---|---|
| `PaymentCaptured` arriving for a CANCELLED order was silently dropped | The only orders that can hit this are exactly the cancel/charge race victims (FAILED/PENDING orders never emit `OrderConfirmed`; payment-failure cancellations have no capture coming) — so every occurrence is a customer owed money | `onPaymentCaptured` now branches: CONFIRMED → PAID (as before); **CANCELLED → `requestRefund()` + `saveWithEvent`** — the order re-enters the normal refund saga (`OrderRefundPending` event → payment-service finds the CAPTURED payment → refunds → `PaymentRefunded` → REFUNDED). Stock was already released by `cancel()`; the release in `onPaymentRefunded` is idempotent, so the replay is harmless. Counter `orders.cancel.charge.race` + warn log. New test `lateCaptureAfterCancelTriggersARefundInsteadOfLosingTheMoney` drives cancel-then-capture end to end to REFUNDED |

Design note: the compensation **reuses the existing machinery** — no new states, no new events, no payment-service change. CANCELLED → REFUND_PENDING is semantically honest ("money must come back"), and every downstream handler was already status-guarded, so the re-entry is safe. The alternative (payment-service tracking `OrderCancelled` to skip the charge) trades one race for a harder ordering problem; charging then compensating is the saga answer.

Walk 43 lesson: **in choreography, every "it can't be in that state" IS a state — at-least-once delivery plus user actions means any event can meet any status.** A status filter that silently drops an event with money attached is a bug; the question to ask of every handler is "what does this do when the event arrives *late*?"

## Walk 44: the CI that failed because one byte went missing (Nov 8, 2026)

Scope: Walk 42's `CI` run failed — in **kubeconform**, a job Walk 42 didn't touch. The log: `tar: Error is not recoverable`. Root cause: every tool install in both workflows and the Jenkinsfile was `curl -sSL <url> | tar xz` — no `-f` (an HTTP error page pipes straight into tar), no `--retry`, and a retry can't help mid-pipe anyway because tar has already consumed the truncated stream.

| Found | Why it mattered | Fix |
|---|---|---|
| 6 `curl -sSL … \| tar xz` tool downloads (ci.yml ×1, shopflow.yml ×4, Jenkinsfile ×2 commands) | One flaky byte from GitHub releases fails the whole validate job — a red build with zero relation to the commit, which trains people to ignore red builds | Download to a file with `curl -fsSL --retry 3 --retry-delay 5 -o <file>`, then `tar xzf` the complete file. `-f` fails on HTTP errors (instead of extracting an error page), `--retry` restarts the download cleanly into the file, and tar only ever sees a finished archive |

Walk 44 lesson: **`curl | tar` couples two failure domains — transfer and extraction — so neither can recover.** Download-then-extract is the same line count and survives the blip. And: a CI failure on files you didn't touch is still your bug to chase — this one was a landmine for every future commit.

**Addendum (same day, two humbling follow-ups):** (1) the fix itself failed `yamllint` — the new one-line curls were >160 chars (the repo's line-length limit); broken with `\` continuations. Run the same linter CI runs before pushing, even for a "trivial" workflow edit. (2) The very same run flaked **3 of 4** image jobs at `anchore/sbom-action` with `failed to install syft` — the action's own tool download has no retry, i.e. the exact failure class this walk was fixing, one layer up. Replaced the action with a pinned direct download (`syft v1.57.0`, `curl --retry` + `tar xzf`, `actions/upload-artifact` keeps the same artifact name). Confirmation of the diagnosis: kubeconform (Walk 42's run) and syft flaked in the same hour — a GitHub-releases bad hour takes out every unretried download in CI at once. Meanwhile the **Unit + integration tests job passed** on that run, so Walks 42/43's money fixes were verified even while the lint/SBOM steps flailed.

## Walk 45: the idempotency race the pre-check can't win (Nov 8, 2026)

Scope: `placeOrder`'s Idempotency-Key path. The sequential case is covered (pre-check `findByIdempotencyKey` → replay, test `idempotencyKeyPreventsDuplicateOrders`). But two **concurrent** requests with the same key — a double click, both landing before either commits — both pass the pre-check, both `save()`, and the unique index on `idempotency_key` fails one of them. That `DataIntegrityViolationException` fell through to the global handler as a **409** — while inventory-service's reservation race (same shape, same repo) already does the right thing: the loser returns the **winner's** result.

| Found | Why it mattered | Fix |
|---|---|---|
| Same-key concurrent POST: loser got a 409 error instead of the winner's order | The whole point of an Idempotency-Key is that the client can fire-and-retry blindly; a 409 on a race makes the client handle an error for doing exactly what the key promises to make safe. And the repo was *inconsistent with itself* — inventory already catches the race and returns the winner (201) | `placeOrder` catches `DataIntegrityViolationException`: re-fetch by key → found + owned → return the winner as a replay (200, counter `orders.idempotency.race`); found but another customer's → `IdempotencyKeyConflictException` (the real 409); not found → rethrow (a different constraint, don't swallow). Invariant test `concurrentRequestsWithTheSameIdempotencyKeyCreateOnlyOneOrder`: two threads on a barrier, same key — both must get the **same order id**, no errors, exactly one reservation call |

Note the layering: the **pre-check is an optimization, the constraint is the guarantee, the catch is the recovery** — all three are needed. (The race loser can see the winner's order still `PENDING` if it's mid-flight; that's the same contract as polling `GET /orders/{id}`.)

Walk 45 lesson: **a read-then-write uniqueness check is always a race; the DB constraint is the real guard, so code must expect the constraint to fire and recover, not 500/409.** When one service in the repo already solves a shape correctly (reservation race), every other instance of that shape should match it — self-inconsistency is where reviewers (and interviewers) dig.

## Walk 47: the load test that would fail itself for working correctly (Nov 8, 2026)

Scope: `loadtest/flash-sale.js`, the one file this block hadn't reviewed. Its threshold comment says "5xx are failures; 409/429 are not" — but k6's `http_req_failed` counts **every 4xx** as a failure unless you override the expected statuses, and no `setResponseCallback` existed anywhere in the script.

| Found | Why it mattered | Fix |
|---|---|---|
| `http_req_failed: ['rate<0.01']` with k6's default failure definition | The flash sale **by design** produces 409s (297 of 300 buyers must lose — stock is 3) wait, no: losers get 201+REJECTED via the API's design; but the rate limiter (50/s/pod) throttling the 300-VU burst produces **429s**, and those are k6-"failed" by default. The run would breach its own 1% threshold *because the rate limiter worked* — a gate that fails on correct behaviour trains people to delete the gate | `http.setResponseCallback(http.expectedStatuses({min:200,max:399}, 409, 429))` — now "failed" means what the comment always claimed: 5xx and transport errors. (409 included for safety: the API returns conflict for double-cancel etc.) |

Honest verification note: no Docker locally and CI only *compiles* the k6 script, so this is verified by k6's documented semantics + the compile job; the first real `k6 run` will confirm. The bug class is the same as Walk 36/40 — **a claim in a comment that the code never implemented** — just in the test layer this time.

Walk 47 lesson: **k6's `http_req_failed` is opinionated: 4xx = failure unless you say otherwise.** Any API that deliberately returns 409/429 under load needs `expectedStatuses`, or the load test fails precisely when the system behaves. Comments that describe intended behaviour are claims to verify, not documentation to trust.

## Walk 48: the deploy that checked out a branch that doesn't exist (Nov 8, 2026)

Scope: `infra/ansible/` (the one-VM compose deploy), the last unreviewed corner. First task: `ansible.builtin.git` with `repo_version: main`. But `git ls-remote --heads origin` shows the repository has **only `master`** — `main` has never existed. So `make ansible-deploy` dies at its very first task, on every host, always.

| Found | Why it mattered | Fix |
|---|---|---|
| `group_vars/shopflow.yml` pinned `repo_version: main` for a repo whose only branch is `master` | The whole playbook is unrunnable — and `make validate`'s `ansible-playbook --syntax-check` can never catch it, because a wrong *value* is syntactically perfect. A "validated" deploy that has never actually been run end-to-end | `repo_version: master` with a comment. (The GitHub workflow's main-only gating on push/sign/deploy is a *different, documented* thing — those steps are deliberately never reached; the Ansible path was just wrong) |

The rest of the role reviewed clean: template→systemd unit→started, readiness poll (`uri` + `retries: 30/delay: 10` — module failure retries under `until`), handler restarts on checkout/unit change.

Walk 48 lesson: **syntax checks validate shape, never truth.** A branch name, a metric name (Walk 36's story), a URL — all look identical to the linter whether right or wrong. Anything that names an external thing needs one real execution, or at least a check against the real system (`git ls-remote` here), before "validated" means anything.

## Walk 49: the helm edit that rebuilt four images (Nov 8, 2026)

Scope: the Dockerfiles + build context. Both Dockerfiles reviewed clean (multi-stage, BuildKit `.m2` cache mount, layered jar extraction, fixed non-root UID 10001, `MaxRAMPercentage=75` + `ExitOnOutOfMemoryError`; the distroless variant keeps parity and documents its preStop trade-off honestly). The find was next to them:

| Found | Why it mattered | Fix |
|---|---|---|
| `shopflow/.dockerignore` excluded k8s/, monitoring/, *.md — but **not `helm/` and `loadtest/`** | The CI build uses `cache-from/cache-to: type=gha`, and stage 1 is `COPY . .` — so the cache key includes the whole build context. An edit to a helm values file or the k6 script (never inputs to the image) invalidated the COPY layer and re-ran `mvn package` for **all four services** on the next CI run | Added `helm/` and `loadtest/` to `.dockerignore`. (Deliberately did NOT add `.trivyignore`/`.hadolint.yaml` — they live at the repo root, outside the `shopflow/` build context; dead ignore entries are their own kind of doc-rot) |

Walk 49 lesson: **with `COPY . .` + a remote layer cache, your `.dockerignore` IS your cache key.** Everything in the context that isn't an input to the image is a false rebuild trigger. The checklist: for each top-level path in the context, ask "does the image change if this changes?" — if no, ignore it.

## Walk 50: the supply chain that supplies nothing (Nov 8, 2026)

Scope: follow Walk 48's thread ("names an external thing → check the real system"). The cosign/Kyverno supply-chain loop reads beautifully: CI signs images keyless with the workflow's OIDC identity, and the cluster policy `verify-image-signature` rejects pods whose image isn't signed by exactly `…/shopflow.yml@refs/heads/main`. One problem, verified with `git ls-remote`: **`main` does not exist.**

| Found | Why it mattered | Fix |
|---|---|---|
| GHCR login/push, cosign install/sign, the ECR steps and the prod-overlay pin job are ALL `refs/heads/main`-gated (8 `if:`s), and the repo's only branch is `master` | The publish/sign half of the pipeline has **never run**: no `ghcr.io/rajji01/shopflow-*` image exists, nothing was ever signed, the prod overlay points at images that were never produced, and applying the Kyverno policy today would reject every pod. Meanwhile STATE §3 said "signing/SBOM on `main`" — implying it happens — and even mis-filed SBOM, which actually runs on every build | **Docs now tell the truth** (this is the deliverable): STATE §3 row rewritten (SBOM = every build; publish/sign/pin = gated on a branch that doesn't exist), STATE §4 open item with the actual decision for Abhishek — (a) gate on `master` and start really publishing (public GHCR + signing + flip the Kyverno keyless `subject` to `@refs/heads/master`), or (b) keep publishing off and call the prod overlay design-only. Policy file carries the same NOTE. **Not changed:** the gate itself — turning on public image publishing is an outward-facing decision, not a self-walk's |

Walk 50 lesson: **a security control that has never fired is indistinguishable from a broken one — and docs that describe the design instead of the state are how that hides.** Walk 48 found one dead branch reference; following the same thread found that the whole publish/sign/verify chain hangs off it. "Does this identity exist? has this ever actually run once?" belongs in every supply-chain review.

## Walk 51: the canary gate that graded the whole class (Nov 8, 2026)

Scope: Argo Rollouts `AnalysisTemplate` — the Walk-48/50 thread again ("names an external thing: verify against the real system"), this time the label semantics. The gate's query filtered `rollouts_pod_template_hash!=""`, with a comment claiming "only looks at canary pods".

| Found | Why it mattered | Fix |
|---|---|---|
| `rollouts-pod-template-hash` is the label Rollouts puts on **every** pod it manages — the STABLE ReplicaSet's pods carry it too (it's how Rollouts selects both RSes, like `pod-template-hash` on Deployments). `!=""` therefore matched stable+canary together | The gate measured the **blended** error ratio. At `setWeight: 10`, a canary serving **15% errors** moves the blend to only ~1.5% — under the 2% threshold — and the broken canary gets promoted step by step. The gate is weakest exactly when it matters most (small canary weight) | The template now takes a `canary-hash` arg and filters `rollouts_pod_template_hash="{{args.canary-hash}}"`; both Rollouts pass it via `valueFrom: podTemplateHashValue: Latest` (canary RS in the canary strategy; the GREEN/preview RS in blue-green's `prePromotionAnalysis` — same "newest pods" semantics). Honest dependency noted in the template: the cluster's Prometheus must labelmap pod labels for `rollouts_pod_template_hash` to exist on app metrics at all (the repo's compose Prometheus uses static targets; the k8s scrape config is the lab cluster's) |

Walk 51 lesson: **a canary gate must divide by the canary's own traffic, not the service's.** Any blended ratio dilutes the signal by the canary's weight — the smaller (safer) your first step, the blinder the gate. And the recurring theme of this whole block: the comment said "canary only"; the label semantics said otherwise — claims about external systems (labels, branches, metrics, statuses) are verified, not trusted. (CI validates both manifests against the Rollouts CRD schemas; a live-cluster run is the labs' part.)

## Walk 52: the Slack message with a literal "\n" in it (Nov 8, 2026)

Scope: `alertmanager.yml`. Routing verified correct (page → PagerDuty + #shopflow-incidents via `continue: true`; ticket → #shopflow-alerts at 24h repeat; both severities in use are routed; ServiceDown and fast-burn inhibits sane). Two small real defects in the receivers:

| Found | Why it mattered | Fix |
|---|---|---|
| `slack-incidents`' `text` was **single-quoted** YAML containing `\n` | Single-quoted YAML keeps `\n` as two literal characters, so the page-channel message rendered `…summary\nRunbook: …` on one line with a visible `\n` — cosmetic, but it's the message someone reads at 3 AM | Double-quoted the string (YAML double quotes interpret `\n` as a real newline); verified by parsing the YAML and checking `chr(10)` is in the loaded value |
| The ticket channel (`slack-alerts`) got **no runbook link at all** | Every ticket alert we've added (PaymentRefundFailed, KafkaMessageDeadLettered…) exists *because* a human must follow a runbook — and the ticket notification didn't carry it | Same summary+runbook template as the incidents channel |

Walk 52 lesson: **YAML quoting is semantics, not style — `'\n'` and `"\n"` are different strings.** And an alert's notification must carry the runbook link in *every* channel it lands in; the ticket queue is exactly where the runbook gets followed.

**Addendum (Walk 51's own yamllint own-goal, caught by CI):** the new canary-hash label filter pushed the two PromQL lines to 179/164 chars > the repo's 160 limit — the *same* mistake as Walk 44's addendum, proving that lesson wasn't yet a habit. Fixed by breaking the selector across lines (PromQL is whitespace-insensitive inside `{}`), and `yamllint` is now installed locally so every YAML edit gets linted *before* the push (local CRLF `new-lines` noise excluded — git autocrlf artifact; CI checkouts are LF). Everything else on that run was green: tests, k6 compile, all 4 images + SBOM.

## Walk 53: the reconciler that treated "someone beat me to it" as an error (Nov 8, 2026)

Scope: `OrderReconciler` under the deployment's real shape — HPA `minReplicas: 2` means **every pod** runs `reconcileFailedOrders` every 60s over the **same** stale rows (`findTop100…` has no `FOR UPDATE SKIP LOCKED`, unlike the outbox). And the customer can cancel the same order at the same moment. So the `@Version` race on the cancel+save isn't hypothetical — it's the steady state.

| Found | Why it mattered | Fix |
|---|---|---|
| The reconcile loop caught only `RestClientException`/`CallNotPermittedException`; a race loser's `OptimisticLockingFailureException` **escaped** | "Another pod/customer already settled this order" is a **success**, but it produced an ERROR stacktrace, aborted the **rest of the batch** for that tick, and skipped that tick's `stuckConfirmed` gauge update — the number `OrdersStuckConfirmed` alerts on. A normal race degraded both settlement throughput and the alert signal | 1) The loop catches `OptimisticLockingFailureException` → `log.info` + continue (the double inventory release was already idempotent). 2) `OrderReconciler.run()` wraps reconcile in `try/finally` so the gauge refreshes even when a pass fails. 3) Race test `reconcilerSurvivesAnOrderSettledConcurrently`: a WireMock scenario makes the reconciler's release slow and the customer's cancel fast, so the reconciler loses the `@Version` race deterministically — asserts the reconciler completes normally, the customer gets a definitive 200/409, and the order is settled exactly once |

Design note: the heavier alternatives — ShedLock/leader election, or `SKIP LOCKED` on the query — buy less here than they cost: the work is idempotent and `@Version` already guarantees exactly-once settlement; the only real defect was treating the expected race as an exception. (Same lesson as Walk 43, one layer down: **every "can't happen" concurrent outcome is a state your code must have a normal path for.**)

Walk 53 lesson: **catch clauses encode your concurrency model.** The loop knew inventory could be down but not that a sibling pod exists — yet the deployment guarantees one. Read every `catch` list against the real topology: N replicas, retries, and users acting mid-flight.

## Walk 54: the stampede fix the notes taught and the code skipped (Nov 8, 2026)

Scope: the cache-aside path. `interview-notes/11` teaches `sync = true` twice — "coalesce concurrent misses… stampede protection" and in the thundering-herd fix list — but the project's only `@Cacheable` (`ProductController.get`) didn't use it. The repo's recurring bug-pattern, fourth appearance: a claim the code never implemented.

| Found | Why it mattered | Fix |
|---|---|---|
| `@Cacheable(cacheNames="products", key="#sku")` without `sync` | The products cache has a **60s TTL** (the Walk-46-verified safety net) — so a hot product's key expires every minute **by design**. During a flash sale that means: every minute, all concurrent readers of that sku miss together and hit Postgres at once. The browse load (k6: 200 req/s) funnels into a 1-minute-period DB spike train | `sync = true`: concurrent misses for the same key coalesce into one DB load per JVM (others wait for the loaded value); cross-pod it's still at most one query per pod per expiry — spike train becomes a trickle. Constraints checked: `sync` allows a single cache name (we have one) and no `unless` (we have none). Note synced into interview-notes/11 |

Walk 54 lesson: **a TTL safety net turns every hot key into a scheduled stampede unless misses coalesce.** `sync = true` is one word; the checklist is TTL × hotness × concurrency. And when your own notes teach a fix, grep your own code for it — teaching it and shipping it are different claims.

## Walk 55: "release is idempotent" — but only if nobody else is releasing (Nov 8, 2026)

Scope: inventory-service's reservation path, read against the same topology lens as Walk 53. Order-service leans on "release is idempotent" in at least four places (cancel, onPaymentFailed, onPaymentRefunded, the reconciler — Walk 43's comment even says "the double release is safe"). Checked whether that's true **concurrently**: `Reservation` has **no `@Version`**, and `release()` guarded the stock increment with a plain read.

| Found | Why it mattered | Fix |
|---|---|---|
| `release()` = `findByOrderRef` → filter `RESERVED` → in-memory `r.release()` + `incrementStock(+qty)`. Two concurrent releases (reconciler on two pods — HPA `minReplicas: 2` runs it on the same stale rows every 60s — or a customer cancel racing the reconciler, i.e. exactly Walk 53's scenario) **both** read the committed `RESERVED` row, both pass the filter, both increment | Without `@Version` the two status writes just last-writer-win — no exception, nothing in the logs — and the stock comes back **twice**. Phantom stock: the oversell guard (`decrementStock`'s conditional UPDATE) faithfully protects a number that is now wrong, so the service happily sells units that don't exist. Walk 53 explicitly relied on "the double release was already idempotent" — true sequentially, false concurrently | The status flip is now the guard, using the repo's own oversell pattern one entity over: `ReservationRepository.transition(orderRef, RESERVED, RELEASED)` — a conditional `UPDATE … WHERE status = :from` whose row lock serialises the racers, so exactly one caller gets `1` back and only that caller runs `incrementStock`. The loser logs "released concurrently, skipping". The entity's in-memory `release()` mutator is deleted (with a NOTE why), so the trap can't be reintroduced. Test `concurrentReleasesRestoreStockOnlyOnce`: CyclicBarrier, two threads release the same order — before the fix stock came back `before + 3` |

Design note: `@Version` on `Reservation` was the alternative — but it needs a schema change, turns the loser into an `OptimisticLockingFailureException` → HTTP 500 that order-service would misread as "inventory down" (breaking the reconciler's batch, Walk 53 all over again at the other end of the wire), and still needs a catch to mean "fine, skip". The conditional UPDATE needs none of that and matches `decrementStock`, which this same service already trusts for the much scarier oversell race.

Walk 55 lesson: **"idempotent" has two tiers — replay-idempotent (same call again later) and race-idempotent (same call at the same time) — and a status-guarded read-then-write only buys the first.** Every place a comment says "X is idempotent so the double call is safe", ask: safe when the two calls *overlap*? If the guard is a read, it isn't.

## Walk 56: the auth layer, verified clean (Nov 8, 2026)

Scope: the whole order-service security stack, adversarially — `SecurityConfig`, `JwtDecoderConfig`, `JwtRolesConverter` — plus every external name it depends on (pattern #2: verify against the real system).

Checked, with the result:

- **Matchers**: `/actuator/**` permitAll is backed by a tight exposure list — all four services expose only `health,info,prometheus` (no env/heapdump/beans to leak). Swagger permitAll → springdoc 2.8.17 really is on the classpath. `GET` orders = customer|support, writes = customer, `anyRequest().denyAll()` — deny-by-default holds.
- **Role names vs the real IdPs**: `hasRole("customer"/"support")` matches `shopflow-realm.json` realm roles (`customer`, `support`) AND `cognito.tf`'s `aws_cognito_user_group.roles` keys exactly. No case drift, no "customers".
- **Decoder**: lazy `SupplierJwtDecoder` (pod starts with IdP down), default validators (sig/JWKS/exp/iss) + audience pinned via `aud`/`azp`/`client_id` when `JWT_AUDIENCE` set — `AudienceValidatorTest` covers it; empty-audience dev mode is documented in the yml.
- **Known gap is documented, not hidden**: inventory/notification/payment have no app-level auth by design (NetworkPolicy zero-trust; interview-notes/01 lists client-credentials/mTLS as the next step). That stays a documented decision, not a finding.

Nothing to change. **Verified clean.**

Walk 56 lesson: an auth review is mostly name-matching across systems — matcher paths vs exposed endpoints, `hasRole` strings vs the IdP's actual role/group names, audience value vs what the IdP really puts in `aud`/`azp`/`client_id`. Every one of those pairs is a place where two files can silently disagree; here all of them agreed.

## Walk 57: the schema only H2 ever validated (Nov 8, 2026)

Scope: Flyway migrations vs the entities, adversarially. The migrations themselves audit clean — every query's index exists (`idx_orders_status_updated` for the reconciler, `idx_orders_customer_created` for the list, unique keys for every `findBy...`), the outbox index matches the relay's "oldest unpublished first", and V3 even documents expand-contract. But chasing one type detail exposed a verification hole bigger than any single column:

| Found | Why it mattered | Fix |
|---|---|---|
| All entities store time as `Instant`; all migrations declare plain `timestamp`; every service runs `ddl-auto: validate`. Hibernate 6 maps `Instant` to `TIMESTAMP_UTC` (= `timestamptz` on Postgres) by default — a [known](https://lists.jboss.org/archives/list/hibernate-issues@lists.jboss.org/thread/Y7MGNXH3HT6D3ROFQFUJJ3PRPCVSND6B) [source](https://lists.jboss.org/archives/list/hibernate-issues@lists.jboss.org/2023/1/?page=68) of startup-time validation failures. Our 51 tests all validate against **H2** — the engine production doesn't use. **No Postgres has ever validated this schema** anywhere in CI; compose/k8s runs are exactly where `validate` would explode, at startup | If Postgres rejects what H2 forgave, every service fails to boot in compose and k8s — the worst kind of bug: invisible to all 51 green tests, fatal on the first real deploy | New CI job `postgres-smoke` (shopflow.yml): a real `postgres:16-alpine` service container, one database per service, and a `PostgresSchemaValidationTest` per service (`@ActiveProfiles("pg")`, gated by `PG_SMOKE=true` so it is skipped locally and in the H2 test job) that boots the **full Spring context** — Flyway migrates real Postgres, Hibernate validates against it. Kafka absent is fine: listener containers retry in the background and don't block startup. Verdict (does Postgres accept `Instant` vs `timestamp`?) comes from the job's first run — recorded in the addendum below |

Walk 57 lesson: **"the tests are green" only certifies the engines the tests run on.** Every H2-for-speed test suite has a set of claims it structurally cannot check — type strictness, locking semantics, SQL dialect edges — and `ddl-auto: validate`'s whole job happens at startup against the real engine. A one-test smoke job against the production database engine is cheap; discovering the mismatch during a deploy is not.

## Walk 58: the third place that says "main" (Nov 8, 2026)

Scope: Terraform — IRSA least-privilege (`irsa.tf`) and the CI OIDC role (`ci-oidc.tf`), the last unreviewed corner of `infra/`.

What held up under the adversarial pass (worth saying, because each is a classic failure elsewhere): the kafka-clients policy grants exactly produce/consume/auto-create on `orders.events*`/`payments.events*` (the `*` suffix covers the `.DLT` topics; the Walk-19 DeleteTopic trap stayed fixed), its topic/group ARNs build from the same `var.name` the MSK `cluster_name` uses, so they cannot drift apart; inventory-service is correctly absent (it has no Kafka); the ExternalSecret's `shopflow/prod/db` key and its four `property:` names match `rds.tf`'s secret name and JSON keys exactly; the ESO role reads only that one secret ARN; ECR is per-repo scoped with only `GetAuthorizationToken` on `*` (it supports no resource scoping).

| Found | Why it mattered | Fix |
|---|---|---|
| `ci-oidc.tf`'s trust policy pins `sub` to `repo:...:ref:refs/heads/main` — the branch Walk 50 proved doesn't exist. That makes **three** independent places gating publishing on `main`: the workflow `if:`s, the Kyverno keyless `subject`, and now the AWS role trust | The decision in STATE §4 said "flip the gates and the Kyverno subject" — anyone doing exactly that would still watch CI's `Assume AWS role` step die with an opaque `Not authorized to perform sts:AssumeRoleWithWebIdentity` (sub mismatch), because the third copy of the branch name lives in Terraform, not the repo's YAML | NOTE in `ci-oidc.tf` + STATE §4 updated: the publishing decision now lists all three gates that must flip together. Also fixed the policy comment lying about "three ECR repositories" (there are four — one per service) |

Walk 58 lesson: **a "gate" that exists in N systems is N copies of the same constant, and they only LOOK like one switch.** When a branch/identity/name change is on the table, grep every repo *and* the IaC for the literal — the copy you miss fails at the farthest point from where you flipped, with the least helpful error.

## Walk 59: dedupe memory shorter than Kafka's actual memory (Nov 8, 2026)

Scope: notification-service's listener + the `processed_event` cleanup jobs — specifically the comment's claim: *"keep as long as the topic's retention (7d): a redelivery older than that cannot happen anymore."* Verified against how Kafka actually deletes data, and it's false twice over.

| Found | Why it mattered | Fix |
|---|---|---|
| Both `ProcessedEventCleanup`s (notification-service, order-service) deleted dedupe rows after **7d** — exactly equal to MSK's `log.retention.hours=168`. But (1) retention deletes a **segment** only when its *newest* record is past retention, so on a quiet partition a record survives up to retention + segment-roll (`log.roll.hours` default is another 168h ≈ 7d) — the oldest *replayable* record is ~14 days old, not 7; (2) both consumers run `auto-offset-reset: earliest` — chosen precisely so a reset/expired group **replays the topic** | On any replay (group reset for reprocessing, offsets expired after an outage, a new environment pointed at the same cluster), the tail of the replay — events 7–14 days old — has **no dedupe rows left**: notification-service re-sends customer emails, order-service re-processes `PaymentCaptured`/`PaymentRefunded` with only the status guards as the last line. Zero safety margin, by exact arithmetic coincidence of two unrelated 7s | `processed-events.retention` default **7d → 14d** in both services (= the real replayable window; rows are ~40 bytes, the margin is free), and the false comments rewritten in both repositories + cleanups to state the actual rule. interview-notes/01+10 synced. The `outbox.cleanup.retention: 7d` is untouched on purpose — published outbox rows are producer-side debugging history, not a dedupe guarantee |

Walk 59 lesson: **"retention = 7d" is when Kafka is *allowed* to delete, not when data is gone — the replayable window is retention + segment roll, and your idempotency store must outlive THAT.** Two independent defaults that happen to be equal is not a margin, it's a coincidence waiting for a replay. (And the recurring pattern again: a comment making a claim about an external system — "cannot happen anymore" — that the external system's semantics don't back.)

## Walk 60: teach-back — Walks 55 & 59 as notes + diagrams (Nov 8, 2026)

Docs-only walk (the ritual's other half): the two new concepts earned their EASY-NOTES + VISUAL-FLOWS places.

- **EASY-NOTES §2a** — "Idempotent ke do tier: replay vs race": read-guard sirf replay rokta hai; race mein atomic conditional UPDATE chahiye. Side-by-side timeline, `transition()` fix, test ka naam.
- **EASY-NOTES §10a** — "Retention ≠ data gaya": replayable window = retention + segment-roll; ASCII timeline dikhata hai 7d dedupe ka "BHUL GAYA" gap aur 14d fix.
- **VISUAL-FLOWS #17** — double-release race ke do mermaid sequence diagrams: bug wala interleaving (phantom stock +6) vs fix wala (row lock + WHERE re-check → 0 rows → skip), with the @Version-vs-conditional-UPDATE design note.

No code changed.

## Walk 61: the resilience stack, verified clean (Nov 8, 2026)

Scope: `InventoryClient` + the whole `resilience4j:` block, adversarially, against the known trap list:

- **Aspect order**: the comment claims `Retry(CircuitBreaker(call))` — matches resilience4j-spring-boot3's real default order (Retry outermost), so the breaker records every attempt's true outcome and an open breaker is NOT retried (`CallNotPermittedException` isn't in the retry whitelist — a whitelist means everything else fails fast). ✓
- **Retry whitelist** (`ResourceAccessException`, `HttpServerErrorException`): transient-only; business 409/404 become `InventoryRejectedException` before the retry aspect sees them, and the CB `ignore-exceptions` the same type. Lost-response retry is safe because reserve is idempotent by orderRef (and since Walk 55, release is even race-idempotent). ✓
- **Budget math**: worst case ≈ 3 × 2s reads + jittered backoffs ≈ 7s inside `placeOrder` — bounded, and the breaker (window 10, min 5, 50%) opens after ~2 outage-hit user calls because each call records 3 attempt-failures. Deliberate fast-open, documented in notes. ✓
- **Compose startup ordering**: services `depends_on` postgres/kafka with `condition: service_healthy` + own healthchecks + `restart: unless-stopped`. ✓

Nothing to change. **Verified clean** — Walks 39/42/47 already closed this area's real gaps; today's pass confirms no regression and no next-layer trap.

Walk 61 lesson: a resilience review is four questions — what wraps what, what exactly gets retried, what does the breaker count vs ignore, and what's the worst-case latency budget. If all four have deliberate answers in config + comments that match the library's real semantics, the stack is done; don't invent a fifth knob to turn.

## Walk 62: every dashboard query, name-checked (Nov 8, 2026)

Scope: `shopflow-red.json` — all 16 panel expressions extracted and verified against what actually exists (pattern #2's favourite hiding place: a dashboard quietly graphing a metric nobody emits).

Verified: the 5 `service:`/`sli:` recording-rule names all exist in `recording-rules.yml`; `orders_total`/`payments_total`/`payments_refund_failed_total`/`kafka_dead_lettered_total`/`orders_stuck_confirmed`/`outbox_unpublished` all match their Micrometer registrations (dot→underscore + `_total` for counters); `kafka_consumer_fetch_manager_records_lag_max`, `resilience4j_circuitbreaker_not_permitted_calls_total` and the two Hikari gauges are standard binder names. **No orphan queries, no change.**

Walk 62 lesson: a dashboard is a pile of claims about metric names, and nothing validates it — promtool checks rules, kubeconform checks manifests, but a Grafana JSON panel pointing at a typo'd metric renders a perfectly healthy empty graph. Extract-and-grep is the whole audit, and it's five minutes.

**Walk 57 addendum — the verdict (run on `dbfc4f4`):** the `postgres-smoke` job is GREEN, non-vacuously: the logs show `Tests run: 1, Failures: 0` per service with profile `pg`, each context taking 6–10s to start (real Flyway migrations + `ddl-auto: validate` against Postgres 16). So the researched hazard (Hibernate 6 `Instant` → `TIMESTAMP_UTC` vs our plain `timestamp` columns) does **not** bite this Hibernate 6.6 / Boot 3.5 combination — the hypothesis is dead, and that's fine: the walk's deliverable was never the bug, it was the missing verification. "The schema works on the engine production uses" is now a CI-checked fact on every push instead of an assumption, and any future type drift (a new `timestamptz` column, a UUID/text mismatch, a seed that only H2 accepts) fails in CI instead of at deploy. Honest failures of a hypothesis get recorded too — that's what keeps the rest of this file trustworthy.

## Walk 63: Order entity + controller edges, verified clean (Nov 8, 2026)

Scope: `Order.java` (state machine) + `OrderController` — hunting the edges Walks 43/45/53 didn't already close.

- **Transitions**: entity setters are deliberately dumb; every caller in `OrderService` is status-guarded and `@Version` catches concurrent writers (the Walk 53/55 lesson applied where it was already right). `isCancellable()` = CONFIRMED|FAILED only — PENDING (in flight) and terminal states refuse, PAID detours to the refund saga.
- **Oversized `Idempotency-Key`** (the Walk 45 catch's blind spot I went hunting for): a >100-char key would hit the `varchar(100)` column as `DataIntegrityViolationException`, where the race-recovery would find no winner and rethrow → 500 for a client mistake. But the chain holds: `@Size(max = 100)` on the `@RequestHeader` + Spring 6.1+ native method validation → `HandlerMethodValidationException` → the advice's 400 with field messages. The DB never sees the long key.
- **Pagination**: `size ≤ 100`, sort `createdAt desc` rides `idx_orders_customer_created`. Replay semantics: 201+Location on create, 200 on idempotent replay — correct REST shape.

Nothing to change. **Verified clean.**

Walk 63 lesson: when a recovery path exists (the Walk-45 constraint catch), ask what ELSE can throw the same exception type — here the length overflow — and check each alternate cause has its own guard upstream. An exception type is a bucket, not a cause.

## Walk 64: `make lint` wasn't what CI runs (Nov 8, 2026)

Scope: CLAUDE.md §4's promise — "verify karo: jo CI chalata hai wahi (`make lint/validate/test`)" — diffed target by target against the two workflows. The promise had drifted in four places:

| Found | Why it mattered | Fix |
|---|---|---|
| `hadolint` ran without `-c .hadolint.yaml`; `gitleaks` without `-c .gitleaks.toml` | The configs exist precisely to carry triaged ignores/allowlists — locally you'd get false failures CI doesn't have (or, worse, learn to ignore `make lint` failing) | Both now pass the same configs CI uses |
| `make validate`'s `kyverno apply` included `verify-image-signature.yaml` | That policy needs a registry + a real signature (which don't exist — Walk 50), so `make validate` **always failed locally** on a step CI deliberately excludes (`grep -v verify-image-signature`). A verification command that always fails is one nobody runs | Same exclusion as CI, with the reason as a comment |
| `ansible-lint` ran in CI's lint job but nowhere in the Makefile | Local "lint green" ≠ CI lint green for any ansible edit | Added to `make lint` |
| CI's new `postgres-smoke` (Walk 57) had no local equivalent | The one check that needs a real engine was CI-only even on machines that have Docker | New `make test-pg`: starts `postgres:16-alpine`, creates the four DBs, runs the `PG_SMOKE` tests, always stops the container, exits with the test status |

Verification note, honestly: this machine has no Docker/ansible/hadolint, so the new recipes are verified **textually** against the exact CI commands+flags (and `make help`/syntax by inspection), not by running them — same standing as the rest of the local-tooling story in STATE §3.

Walk 64 lesson: **a parity promise ("local runs what CI runs") is a contract with no enforcement — it only stays true if someone re-diffs it after every CI change.** Every Walk that touched the workflows (40, 44, 51, 57) owed this file a visit; the debt collected today. The tell was the kyverno step: a local command that *cannot* succeed means nobody has run the target since it broke.

## Walk 65: the connection math three files told three ways (Nov 8, 2026)

Scope: `k8s/base` — the four service manifests diffed against each other (normalized names/ports), then the one claim they all make — the DB connection budget — chased across every file that states it.

The manifests themselves audit clean and tightly parallel: HPA owns replicas (no `spec.replicas`), `maxUnavailable: 0`, startup/liveness/readiness split correctly (readiness = own DB only), preStop sleep + 45s grace, non-root + read-only rootfs + dropped caps + seccomp, topology spread, `automountServiceAccountToken: false`. The only drift between the four deployments is the intended env.

| Found | Why it mattered | Fix |
|---|---|---|
| Three copies of the connection arithmetic, all stale, each differently: deployments said "10 pods (HPA max) × 5 = 100 total" (base HPA max is **6**, and there are **4** services), `postgres/statefulset.yaml` said "2 services × 10 pods" (it's 4 × 6), `rds.tf` said "2 services × 10 × 5 = 100 plus notification-service" (prod is 4 × 10 × 5 = **200**) | The real numbers happen to still fit — base 120 < 200 (in-cluster PG), prod 200 < 300 (RDS parameter group) — but anyone *re-deriving* capacity from these comments (e.g. before raising an HPA max or shrinking RDS) would start from numbers that were never true together. Connection exhaustion is exactly the failure where readiness (`db` check) flaps every pod at once | All three now state the same worst-case formula with both environments' numbers; rds.tf's note also names the transient consumers (Flyway, reconcilers, `superuser_reserved_connections`) that eat into headroom |

Walk 65 lesson: **numbers quoted in comments are the most-copied, least-verified claims in a repo — and the same budget stated in N files is the same constant copied N times** (Walk 58's lesson, arithmetic edition). State the formula, not just the result, and re-run it whenever any factor (service count, HPA max, pool size) changes.

## Walk 66: CORS + the realm's wildcard origin (Nov 8, 2026)

Scope: the browser-facing auth edges nobody had walked — both CORS configs and the Keycloak realm export.

Clean parts: both `CorsConfig`s default to `http://localhost:*` origin patterns only, no `allowCredentials` (Bearer tokens, not cookies), overridable via `APP_CORS_ALLOWED_ORIGIN_PATTERNS`, and their "DEV ONLY" claims match reality (prod fronts services with an ALB and Cognito). Realm: `accessTokenLifespan` 900s, and `directAccessGrantsEnabled: true` is exactly what the docs claim it is (local-testing convenience).

| Found | Why it mattered | Fix |
|---|---|---|
| The `shopflow-web` client had `"webOrigins": ["*"]` while its `redirectUris` were already scoped to `http://localhost:*` | The wildcard tells Keycloak to answer CORS for its token/userinfo endpoints from **any** origin — broader than the client's own redirect scope, and a copy-paste seed: dev realm exports have a way of becoming prod realm imports. Keycloak has a dedicated idiom for "same as my redirect URIs": `"+"` | `webOrigins: ["+"]` — origins now derive from the redirect URIs, so tightening one tightens both. Same file serves compose and k8s (one source, no second copy to drift) |

Walk 66 lesson: `*` in any security-adjacent list is a claim that "anyone" is the right audience — almost always it's a stand-in for "whatever my redirect URIs say", and Keycloak literally spells that `+`. Grep your realm exports for `"*"` before they graduate from dev.

## Walk 67: the complete census of "main" (Nov 8, 2026)

Scope: `argocd/` — the one deploy surface no walk had opened — plus, on finding the problem there, finally doing what Walk 58's lesson prescribed: grep the *whole* repo and IaC for the branch literal instead of finding one copy per walk.

| Found | Why it mattered | Fix |
|---|---|---|
| `application-prod.yaml` has `targetRevision: main` — and the Jenkinsfile gates its `Push images` and `Pin prod overlay` stages on `when { branch 'main' }`. With Walks 50/58 that makes the publish-on-main decision live in **six copies across five systems**: GitHub workflow (8 ifs), Kyverno keyless subject, AWS OIDC trust `sub`, Argo CD Application, Jenkins ×2 | The Argo CD copy is the sharpest: `kubectl apply` this Application today and it errors `revision main not found` — the *prod GitOps entry point* points at a void. And each copy fails differently (skipped job, rejected pod, STS AccessDenied, sync error, skipped stage), so flipping N−1 of them still leaves a broken pipeline with a misleading error at the Nth | NOTE on the Application + the Jenkinsfile stage; **STATE §4 now carries the complete census** so decision (a) is a checklist, not an archaeology project. Gates themselves unchanged — same outward-facing-decision stance as Walks 50/58 |

Argo CD manifests otherwise reviewed clean: dev app is manual-sync on HEAD (inspect-then-apply), prod has prune+selfHeal+ServerSideApply, retry backoff, the HPA `ignoreDifferences` on `/spec/replicas` matching the no-`spec.replicas` deployment choice, and the finalizer documented.

Walk 67 lesson: when you find the second copy of a constant, stop and take the census — the cost of the full grep is minutes, and every copy found later costs a walk (this one took three: 50, 58, 67). "How many systems know this fact?" belongs in the first copy's review.

## Walk 68: the chart that would let you fight your own autoscaler (Nov 8, 2026)

Scope: `helm/shopflow-service` templates + `ingress.yaml` — the Helm half of the deploy story, walked against the Kustomize base it mirrors.

Clean parts: the template is a faithful parameterisation of the base (same probes trio, preStop, non-root + read-only rootfs + dropped caps, topology spread, `automountServiceAccountToken: false`, maxUnavailable 0); values default `replicas: null` with the same "HPA owns the count" comment as the base; ingress exposes only `/api/v1/orders` and `/api/v1/products` (reservations API stays cluster-internal, matching the NetworkPolicy story), keycloak host is dev-only and the prod overlay removes it.

| Found | Why it mattered | Fix |
|---|---|---|
| The chart rendered `replicas:` whenever a user set it — even with `hpa.enabled: true` (the default). The base's own comment explains the failure: a fixed `replicas` resets the count on every `helm upgrade` and fights the autoscaler. The guard was only a comment in values.yaml — nothing enforced it | This is the classic Helm footgun shape: a convention documented next to a default, silently violated by one values override. HPA scales to 6, the next deploy slams it back to 2, repeat — a sawtooth that looks like a capacity mystery | `{{ fail }}` when both `replicas` and `hpa.enabled` are set: the chart now refuses to render the contradiction, with the reason in the error message. CI's `helm lint` + `template \| kubeconform` verify the happy paths still render |

Walk 68 lesson: **in a chart, a convention that lives only in a values comment is not a guard — `fail` is how a chart states its invariants.** Anywhere two values can contradict each other (fixed count vs autoscaler, both TLS modes, replicas vs PDB minAvailable), the template should refuse, not pick silently.

## Walk 69: teach-back — the census rule (Nov 8, 2026)

Docs-only walk: the repo's most-repeated finding class (Walks 48/50/58/65/66/67 — a constant copied across systems, each copy failing differently) graduated into method:

- **EASY-NOTES Part 6, Step 7** — "Ek fact ki N copies gino": the six-copies-of-`main` story as a worked example, the grep-on-second-copy rule, and the two acceptable end-states (derive from one source, or a complete list in the decision doc).
- **Quick map** row: "gate flip kiya, phir bhi pipeline tuta (alag error)" → census rule.

No code changed.

## Walk 70: four alerts nobody ever tested (Nov 8, 2026)

Scope: `alert-rules.yml`, full semantic pass — every expr read against the metrics it names (ServiceDown's `job="shopflow"` matches `prometheus.yml`'s one `job_name` ✓; every metric name verified in Walk 62) and against the test file that is supposed to pin it.

| Found | Why it mattered | Fix |
|---|---|---|
| Of the 10 alerts, four had **no promtool test at all**: `HighP99Latency`, `ServiceDown`, `KafkaConsumerLagHigh`, `PaymentFailureRateHigh` — including two pages | Walk 36's own lesson ("an alert that was never tested is a hope, not an alert") had been applied only to alerts added *since*; the founding four were grandfathered in untested. `HighP99Latency` is exactly the kind that fails silently: one histogram_quantile subtlety (e.g. all mass in `+Inf` returns the highest finite bucket bound — `> 1` would then never fire with 1.0 as the top bucket) and the ticket never comes | 8 new test cases (now 17): p99 fires at ~2.5s / stays silent when fast / **stays silent when only `/actuator` is slow** (the `uri!~` filter now has a test earning its keep), ServiceDown pages with the right instance label, lag tickets at 2000 and not at 500, payment-failure pages at 60% and not at 10% (declined cards are normal) |

Walk 70 lesson: **coverage debt hides at the founding — rules written before the "every alert gets a test" norm existed never got back-filled, and nothing flags them.** The audit is one grep: every `alert:` name must appear in the test file at least twice (a firing case and a silence case). The silence cases are half the value: they pin what must NOT wake a human.

## Walk 71: the double-money windows and the contract that never mentioned them (Nov 9, 2026)

Scope: `OrderConfirmedListener` end-to-end — the money path — against the Walk 53/55 concurrency lens plus the "crash between two effects" lens.

The DB side is tight: charge dedupes by eventId PK (a racing loser hits the PK, rolls back, retries into the exists-check), refund is state-guarded by CAPTURED and every no-op branch logs *why* (Walk 42). But two windows move money **outside** the transaction's protection:

| Found | Why it mattered | Fix |
|---|---|---|
| (1) Crash between `gateway.charge()` and the commit: the row never lands, redelivery re-runs `charge()`. (2) A rebalance can deliver the same event to two consumers: both pass `existsById`, both call the gateway; the DB converges (PK) but the processor saw **two charges**. Same shape for `refund()`. Nothing anywhere said what makes this safe — `PaymentGateway`'s javadoc was one line about swapping implementations | The thing that makes at-least-once + remote money movement safe is **processor-side idempotency keyed on orderRef** (Stripe `Idempotency-Key`, Razorpay `receipt`) — and the person who writes the real adapter learns the requirements from the interface contract. A silent contract here means the first real integration double-charges under exactly the failures Kafka guarantees will happen | The contract now states it: orderRef IS the idempotency key, the adapter MUST send it, with both failure windows named — and why the ordering is deliberate (commit-first-charge-after is worse: a crash then fakes a CAPTURED row for money never moved). Listener javadoc carries the honest caveat. No behavior change: the fake gateway is test-only, and a claim-first "fix" in the listener would trade double-charge for charge-lost |

Walk 71 lesson: **a transaction boundary that contains a remote call has exactly two orderings, and both lose — the only real fix lives on the other side of the wire (idempotency keys), which makes it a CONTRACT requirement, not an implementation detail.** Interfaces that hide a money-safety requirement in the implementor's imagination are how "we retried and charged him twice" post-mortems start.

## Walk 72: Walk 59's blast radius in the notes (Nov 9, 2026)

Docs-only sweep: grepped every doc that mentions `processed_event`/dedupe for leftover "7d" claims after Walk 59's 14d change. Four stale spots — including interview-notes/12 still answering a hard interview question with the exact sentence Walk 59 disproved ("once Kafka retention has passed, nothing older can be redelivered"), and interview-notes/03 claiming 7d was "longer than the topic retention" when it was precisely equal. All four now state 14d + the replayable-window reasoning; the outbox-cleanup 7d mentions stay (deliberate, debugging history) but 10-kafka's "the DB copy is there for as long as Kafka can redeliver" was softened — by Walk 59's own math that claim was 7 days short too.

Walk 72 lesson: a fix's blast radius includes every place the OLD reasoning was taught. STATE's rule covers files that disagree with STATE; the subtler rot is notes that agree with each other and with last month's code. The grep after a semantics-changing walk is part of the walk.

## Walk 73: the prod overlay's two dead-on-arrival details (Nov 9, 2026)

Scope: `k8s/overlays/prod/kustomization.yaml`, semantic read (it had only ever been schema-validated). The structure holds up — managed-service deletes are complete (workload + Service + the NetworkPolicies that referenced them), `$(RDS_ENDPOINT)` is inserted at `env/0` so the `$(VAR)` expansion in DB_URL resolves (k8s expands only previously-defined vars), positional `env/1` patches match the base's env order, and `?sslmode=require` is on every RDS URL. Two things did not hold up:

| Found | Why it mattered | Fix |
|---|---|---|
| **No `JWT_AUDIENCE` anywhere in prod.** The validator treats empty as "don't check" (dev convenience), and D09/interview-notes claim prod pins the audience — pattern #1, a documented posture the config never implemented | In the one environment with a real IdP, any token from the same Cognito pool — minted for a different app client — would pass; the confused-deputy defense existed only in code paths never configured on | `jwt-audience` literal in the endpoints ConfigMap (placeholder in the established `REPLACE-` style, sourced from `terraform output cognito_web_client_id`) + `JWT_AUDIENCE` env on order-service |
| **payment- and notification-service had zero 443 egress** — base allows only postgres/kafka/otlp, prod patches added only 5432/9092/9098. But MSK IAM auth gets its credentials via IRSA's **STS web-identity exchange over HTTPS** before it can even say hello to a broker | On a CNI that enforces NetworkPolicy, both Kafka services are dead on arrival in prod: credential fetch blocked → SASL auth never starts → consumers never join. order-service survived **by accident** — its 0.0.0.0/0:443 rule was written for Cognito JWKS and incidentally covers STS | 443 egress for both, with the reason in the comment (tighter future option: an STS VPC interface endpoint + VPC-CIDR rule). Verified by kubeconform + kyverno in CI; a live-cluster run remains the labs' part, stated honestly |

Walk 73 lesson: **an egress allowlist encodes your mental model of who the pod talks to — and auth layers add invisible dependencies (STS, JWKS, token endpoints) that aren't in the app's own config.** When a pod gains a new auth mechanism, ask what the *bootstrap* of that mechanism dials, not just the data plane. And "the other service works" may mean its rule list is right — or that someone else's broad rule is hiding your missing one.

## Walk 74: two alerts with private copies of the official definition (Nov 9, 2026)

Scope: `recording-rules.yml` + `slo-rules.yml` semantic read. The SLI family is sound (valid = 2xx|5xx, bad = 5xx + slow-2xx, 4xx/429 out of both — Walk 14's definition, consistently restated across the 30m/1h/6h windows; the longer windows must inline it because PromQL can't re-window a recorded ratio). But the header's promise — "every alert uses the same definition of error rate" — was false for the two founding alerts:

| Found | Why it mattered | Fix |
|---|---|---|
| `HighErrorRate` computed its own ratio **without** the `uri!~"/actuator.*"` exclusion that the recorded `service:http_error_ratio:rate5m` (and every dashboard panel) applies; `HighP99Latency` likewise inlined a private copy of the recorded p99 | Actuator scrapes (Prometheus, every 15s) + kubelet probes (liveness/readiness, every 5–10s) are a *constant* stream of fast 2xx. On a low-traffic service they dominate the denominator, so "5% of requests failing" silently meant "well over 5% of *business* requests failing" — the page fires late exactly where traffic is thin. And two definitions of one number is the dashboard-vs-alert drift machine | Both alerts now consume the recorded rules. promtool evaluates recording rules inside unit tests, so Walk 70's new cases (incl. the actuator-exclusion case) and the original HighErrorRate pair verify the switch — same thresholds, same labels, one definition |

Walk 74 lesson: **recording rules exist precisely so "error rate" is defined once — an alert that re-derives the number inline will drift from it** (here: the exclusion list). The audit is mechanical: any alert expr that could be `recorded_rule > threshold` but isn't, is a second definition waiting to disagree.

## Walk 75: the ArchUnit guardrails, verified clean (Nov 9, 2026)

Scope: `ArchitectureTest` — the 7 build-failing rules — read adversarially for false confidence.

- The scope claim is honest everywhere it's made: rules analyze `com.shopflow.order` only, and the notes say "in order-service" rather than implying repo-wide enforcement. (inventory's `ProductController` uses its repository directly — a deliberate thin-read-layer choice that would fail rule 1 if the rules were blindly copied over; extending them is a conscious decision, not a TODO.)
- The DTO rule works at the right granularity: `OrderResponse` is a nested record — a separate class in bytecode — so the `@RestController` class itself stays clear of `@Entity` dependencies while the mapper lives beside it.
- `DoNotIncludeTests` keeps test fixtures from polluting the analysis; the three GeneralCodingRules (no field injection, no System.out, no JUL) hold across main code.

Nothing to change. **Verified clean.**

Walk 75 lesson: architecture tests are claims with a scope — the honest form is "these N rules hold in THIS module", and the audit is checking that the prose never quietly widens the scope the test actually enforces.

## Walk 76: teach-back — Walks 71/73/74 as notes (Nov 9, 2026)

Docs-only: EASY-NOTES §10b ("transaction ke andar remote paisa: do orderings, dono haarte hain" — the idempotency-key contract), a bootstrap-dependency note in Part 5 (STS/JWKS dial before the data plane; egress lists must cover the bootstrap), and the one-definition rule in §13 (alert = `recorded_rule > threshold`, never a private inline copy). No code changed.

## Walk 77: the listener that breaks the house rule — and why that's right (Nov 9, 2026)

Scope: `PaymentEventListener` — the saga's closing consumer — against the repo's own doctrine from `OrderService`: *"deliberately NOT one big @Transactional: holding a DB transaction open while waiting on a remote call exhausts the pool."*

| Found | Why it mattered | Fix |
|---|---|---|
| The listener's `@Transactional` spans `inventoryClient.release()` (with Walk-61's retry budget, ~7s worst case) inside `onPaymentFailed`/`onPaymentRefunded` — exactly what the doctrine forbids, with no comment acknowledging it | Unexplained doctrine violations rot two ways: someone "fixes" it (dropping the tx reopens the dedupe race — processed-row and state change MUST commit together or redeliveries double-apply), or someone copies it into the HTTP path where N concurrent requests would pin N connections. The listener case is actually sound: default concurrency 1 bounds it to ONE pinned connection (20% of prod's pool-5) during an inventory outage, and the failure path is designed (rollback → retries → DLT alert → OrdersStuckConfirmed surfaces the order) | Javadoc now states the exception, the reasoning, the bound, and the failure path — the Walk-71 treatment: a deliberate trade-off is only safe once it's written where the next reader will look. Dedupe shape verified consistent with notification-service (effect before processed-row, at-least-once), unknown event types are logged AND marked processed (no poison loop) |

Walk 77 lesson: **a rule's exceptions need the same documentation rigor as the rule — "why this violation is safe HERE" (the bound) and "what makes it unsafe elsewhere" (the multiplier).** An undocumented exception is indistinguishable from a bug, and both possible "fixes" by a well-meaning reader make it worse.

## Walk 78: the entry point's small lies (Nov 9, 2026)

Docs-only: `INDEX.md` — the file every session reads first — audited against the repo it maps. Three drifts: VISUAL-FLOWS counted "13 flows" (it has 17), the tree omitted the root `labs/` directory entirely (the interactive console + Postman collection the docs elsewhere advertise), and the runbooks line undersold what's there. All fixed. Everything else checked out: every file the table names exists, the reading chain's files exist, the per-file "ye mat likho" boundaries match how the docs are actually used.

Walk 78 lesson: the entry-point doc is the one place drift is cheapest to fix and costliest to leave — a wrong count teaches a reader to distrust the whole map. Re-walk it whenever a counted thing (flows, labs, rules) grows.

## Walk 79: the 30-second snapshot was 20 days old (Nov 9, 2026)

Docs-only: `SUMMARY.md` — the "context reset ke baad yahi padho" page — was dated 2026-10-20 and still listed the Walk-20-resolved `RefundFailed` path as pending, while missing the two decisions STATE §4 actually waits on (publishing gates, dependabot PRs). Status block now carries today's truth: 78 walks, 51 tests + postgres-smoke, 17 alert test cases, publish/sign off with the six-gate census pointer. The irony is noted: a snapshot whose whole job is freshness had no mechanism reminding anyone to refresh it — it now rides the same rule as STATE ("counted things changed → re-walk the entry docs", Walk 78).

## Walk 80: the issuer only the laptop could resolve (Nov 9, 2026)

Scope: the base infra pods nobody had walked — kafka (headless service for `kafka-0.kafka` quorum ✓, single-node RF=1s consistent and documented), redis (allkeys-lru, cache-loss-is-cheap Deployment ✓), postgres — and keycloak, where the find was:

| Found | Why it mattered | Fix |
|---|---|---|
| `KC_HOSTNAME: http://keycloak.shopflow.local` pinned every token's `iss` to the **ingress** hostname — which exists only in the laptop's `/etc/hosts`. order-service's `JWT_ISSUER_URI` matched the string, but the pod can't resolve it: cluster DNS has `keycloak.shopflow.svc`, not `.local` ingress names. interview-notes/11 even claimed "in K8s both sides use the same hostname, so no trick is needed" — the compose file NEEDED a trick (`extra_hosts: localhost:host-gateway`) and got one; k8s needed one and didn't | Every pod boots healthy (SupplierJwtDecoder is lazy; readiness checks only the DB) and then **every authenticated request 401s** on the first JWKS fetch — the exact D09 drill shape, shipped as config. Hidden from all 51 tests (they mint local JWTs) and from kubeconform (valid YAML, wrong world) | `KC_HOSTNAME` pinned to the **in-cluster** URL (`http://keycloak:8180`) and the ConfigMap issuer matched: `iss` no longer depends on which host the browser used, and it names something pods CAN resolve. The browser never validates `iss` — it only needs the token endpoint to answer, and `KC_HOSTNAME_STRICT=false` keeps the ingress path working. Notes/11 now explains the real mechanism instead of denying the need for one |

Walk 80 lesson: **an issuer URL is two promises in one string — "this is who signed it" (a comparison) and "fetch my keys here" (a network call) — and they're validated from different network vantage points.** Any time one URL must serve both the browser's world and the cluster's world, pin it to the vantage point that actually dials it, and check the other side merely tolerates it.

## Walk 81: Walk 80's census (Nov 9, 2026)

Docs-only, by the Step-7 rule: grepped `keycloak.shopflow.local` repo-wide after Walk 80's issuer change. Three stale copies in interview-notes (05's ConfigMap quote, 11's issuer table and its 401-debug answer) now state the in-cluster issuer; the ingress host rule and the `/etc/hosts` line stay — those are the browser's path and still correct. The census habit paid for itself within one walk of teaching it.

## Walk 82: the copied contracts, verified in lockstep (Nov 9, 2026)

Scope: the event records that exist as per-service copies (the repo's stated alternative to a Schema Registry): producer `OrderEvent` vs notification's and payment's copies, producer `PaymentEvent` vs order-service's copy.

Field-for-field identical (names, types, order), the one deliberate divergence is sound — the producer types `status` as the `OrderStatus` enum while consumers take `String` (serialises identically, and a new status value can't break a consumer's deserialisation) — and all three consumer copies carry `@JsonIgnoreProperties(ignoreUnknown = true)`, so the producer can add fields freely. **Verified clean.** (The structural risk stays what STATE §4 says it is: nothing but this walk's grep enforces the lockstep — that's the Schema Registry item's whole case.)

Walk 82 lesson: copied contracts are a census (Step 7) that recurs on every producer change — if you choose copies over a registry, the diff of the copies IS your compatibility check, so actually run it.

## Walk 83: the check that called a dead server "no error" (Nov 9, 2026)

Scope: `loadtest/flash-sale.js` end-to-end (Walk 47 had only fixed the expectedStatuses callback).

| Found | Why it mattered | Fix |
|---|---|---|
| `check(res, { 'no server error': r.status < 500 })` — in k6 a network-level failure (connection refused, timeout before response) is **status 0**, and 0 < 500 | The one check named "no server error" would pass while the server was literally unreachable. The `http_req_failed` threshold still catches it (status 0 isn't an expected status), so the run fails — but with the check lying GREEN next to a red threshold, pointing the reader away from the cause | `r.status >= 200 && r.status < 500` |
| Two implicit assumptions undocumented: `orders_confirmed==3` needs a FRESH seeded stack (a re-run finds 0 units and fails "correctly" but confusingly), and `handleSummary` silently **replaces** k6's default end-of-run report | Both are the "works once, confuses the second person" class | Header note for the fresh-stack requirement; comment stating the summary replacement is a deliberate trade-off (thresholds still gate the exit code) |

Walk 83 lesson: in k6, status 0 exists and every `< N` comparison must decide what it means; and a load test's hidden fixture assumptions (seed state) belong in its header, because the second run is always by someone else.

## Walk 84: alert → runbook → README, all twelve accounted for (Nov 9, 2026)

Docs-only audit of CLAUDE.md's rule #2 ("new alert → runbook + test + README row, teeno"): all 12 alert names cross-checked against `docs/runbooks/` files and the README table. Complete — every alert has its runbook and row; the two burn-rate alerts share `CheckoutSLOBurnRate.md` deliberately (same symptom, different window) and both annotations point there; the three non-alert runbooks (restore, rollback, post-mortem template) are the documented extras. With Walk 70's tests, the triad now genuinely holds: **12 alerts × (runbook + README row + firing-and-silence tests).** Verified clean.

## Walk 85: the last unwalked classes, verified clean (Nov 9, 2026)

Scope: the three remaining never-walked classes — `Caller`, payment's `JpaConfig`, inventory's `CacheConfig`.

- **Caller**: `name` = JWT `sub` (set explicitly by `JwtRolesConverter`), `mayAccess` = support-or-owner. The interesting cross-check: support can *read* anything but **cannot cancel** — not because Caller says so, but because the `DELETE` matcher requires `customer`. Two layers, consistent with the realm's "support: read-only" description.
- **JpaConfig**: `@EntityScan`/`@EnableJpaRepositories` spanning the shared outbox module, kept off the application class so `@WebMvcTest` slices stay light — deliberate and explained.
- **CacheConfig**: JSON values (the serialization trap Walk-era fix, pinned by `CacheSerializationTest`), and `LoggingCacheErrorHandler` = fail-open. One interaction worth verifying after Walk 54: **`sync=true` with Redis down** — Spring's `AbstractCacheInvoker.doGet(cache, key, loader)` catches the provider error via `handleCacheGetError` and invokes the loader directly, so the fail-open promise survives the sync path. It does.

Nothing to change. **Verified clean** — and with this, every main-source class in the four services + shared module has been walked at least once.

Walk 85 lesson: when two features are added at different times (fail-open error handler; `sync=true` years-of-walks later), their INTERACTION is a new, unreviewed surface — "both verified separately" is not "verified together".

## Walk 86: teach product — drill D16, phantom stock (Nov 9, 2026)

Docs-only: Walk 55's bug rebuilt as a symptom-first debugging drill (`docs/debugging/D16-phantom-stock.md` + README row): no alert, a weekly reconciliation finds stock higher than the warehouse, and the solver must (1) find the two-transaction interleaving a green sequential test can't see, (2) name the replay-vs-race distinction, (3) defend the conditional-UPDATE fix against @Version and FOR UPDATE *in this codebase's terms*, (4) write the barrier test, (5) design the drift detector that would have caught it in one tick. The walkthrough carries the full answers.

## Walk 87: the block's vocabulary, filed (Nov 9, 2026)

Docs-only: five terms this block coined or sharpened — replay- vs race-idempotent, phantom stock, replayable window, the census rule, bootstrap dependency — added to GLOSSARY with one-line Hinglish definitions and walk pointers, so the Ctrl+F path finds them.

**CI pin:** `edf5fd8` GREEN (CI + shopflow) — the cumulative run verifying every code change of Walks 73–83: prod-overlay JWT_AUDIENCE + STS egress (kubeconform/kyverno), the recorded-definition alert switch against all 17 promtool cases, the in-cluster issuer pin, and the k6 fixes (`k6 inspect`).

## Walk 88: the aws profile, walked end to end (Nov 9, 2026)

Scope: the MSK IAM chain, link by link — the exact shape of Walk 73's STS finding, one layer up: does every service that gets `SPRING_PROFILES_ACTIVE=aws` actually have the profile file AND the jar?

Verified across all three Kafka services (order, notification, payment): `application-aws.yml` exists and is byte-identical (SASL_SSL + AWS_MSK_IAM + login module + callback handler), `aws-msk-iam-auth` is a runtime-scope dependency in each pom (one version, from the parent property), the prod overlay sets the profile on exactly those three, every one reads `KAFKA_BOOTSTRAP_SERVERS` from the ConfigMap whose prod value is the `:9098` IAM listener, and (since Walk 73) all three have the STS 443 egress the credential fetch needs. inventory-service correctly has none of it. One stale line found: interview-notes/10 claimed the profile file lives "in order- and notification-service" — payment's copy predates the claim's correction. Fixed. **Otherwise verified clean.**

Walk 88 lesson: a profile-activated feature is a chain with four links — the env var, the profile file, the classpath dependency, and the network path — and each lives in a different file owned by a different mental model. Walk the chain per service; "the other services have it" is exactly how the fourth copy gets skipped.

## Walk 89: SKIP LOCKED dedupes pods — it does not order them (Nov 9, 2026)

Scope: `OutboxRelay` + `OutboxRepository`, re-walked with the lenses the earlier sweep didn't have (Walk 53's topology lens, Walk 55's race tiers).

| Found | Why it mattered | Fix |
|---|---|---|
| The relay's "stop at the first failure, keep ordering" comment — and two notes claiming the relay "preserves order" — are true **per pod** only. With HPA min-2, two relays run concurrently *by design* (SKIP LOCKED exists for exactly that), and during a backlog drain adjacent rows of the SAME order land in different pods' pages: pod B can publish the order's LATER event while pod A still holds the earlier one — inverted arrival on the very partition whose key (`orderRef`) exists to guarantee order | Per-aggregate ordering is the outbox design's headline promise. The known inversions are absorbed — consumers are status-guarded state machines, and the nastiest case (OrderCancelled/OrderConfirmed inverted → charge lands on a cancelled order) is precisely the Walk-43 compensation path (auto-refund); a lost-refund shape surfaces via OrdersStuckConfirmed. But "absorbed by three other mechanisms" is a fact to document, not to discover during an incident | Honest comments in relay + repository (what SKIP LOCKED gives and what it doesn't, what absorbs the inversions), overclaim fixed in interview-notes/12, and a STATE §4 item with the two real options if strict per-order delivery is ever required (single-writer via leader election, or hash-partitioned claims `mod(hashtext(aggregate_id), pods)`). No behavior change: both remedies cost ops complexity the current absorbers make unnecessary |

Walk 89 lesson: **"ordered" is a per-WHAT question — per pod, per partition, per aggregate are three different guarantees, and a mechanism that gives one often silently costs another** (SKIP LOCKED buys multi-pod dedupe by giving up cross-pod order). Re-walk old "verified clean" files whenever a new lens enters the toolkit; clean-under-old-lenses is a timestamp, not a property.

## Walk 90: the cache that would die silently on day one in prod (Nov 9, 2026)

Scope: the never-walked Terraform files — `vpc.tf` (subnet math non-overlapping, NAT per AZ, ELB discovery tags ✓), `eks.tf` (IRSA, addons incl. metrics-server for the HPAs ✓ — note: `karpenter.sh/discovery` tags are prep for a Karpenter that isn't installed anywhere; harmless but a named-thing-that-doesn't-exist), `dns.tf` (cleanly optional behind `hosted_zone_id`), `elasticache.tf` — where the chain broke:

| Found | Why it mattered | Fix |
|---|---|---|
| `aws_elasticache_replication_group` sets `transit_encryption_enabled = true` — but inventory-service's Redis client had **no TLS config at all** (`spring.data.redis.host/port` only). A plaintext Lettuce handshake against a TLS-only endpoint fails on every operation | The brutal part is WHO hides it: our own fail-open `LoggingCacheErrorHandler` (a correct design!) turns every failure into a logged miss — so prod ships with a **permanently dead cache that looks green**: readiness is db-only, `REDIS_HEALTH` defaults false, no alert watches cache hit-rate. Every product read goes to Postgres; the flash-sale stampede the cache (and Walk 54's `sync=true`) exists to absorb lands straight on the DB | `spring.data.redis.ssl.enabled: ${REDIS_SSL:false}` (compose/in-cluster redis stay plaintext) + `REDIS_SSL: "true"` in the prod overlay's inventory patch, both with the why. Detection gap noted here honestly: a cache hit-ratio gauge/alert is the structural fix for "fail-open hides misconfig" and goes on the roadmap with the drift detector from D16 |

Walk 90 lesson: **fail-open designs convert hard failures into silent degradation — which means every fail-open path NEEDS a metric watching the thing it fails open around.** And encryption flags are a two-ended contract (Walk 80's issuer lesson, TLS edition): the side that enables TLS and the side that speaks it live in different repos' files, so grep both ends whenever either changes.

## Walk 91: a watchdog for the fail-open cache (Nov 9, 2026)

Walk 90's lesson, implemented the same day — "every fail-open path needs a metric watching the thing it fails open around":

| Piece | What |
|---|---|
| Metric | `spring.cache.redis.enable-statistics: true` → `cache_gets_total{cache="products", result="hit"\|"miss"}` (Boot's Redis cache binder; the `simple` dev cache emits nothing, which is fine — the failure mode being watched is prod's) |
| Alert | `ProductCacheSilentlyDead` (ticket): hits == 0 **while** total gets > 0.1/s, for 15m — the outcome signal that catches ANY silent-death cause (wrong host, missing TLS, auth, policy) without knowing which. The traffic guard keeps no-traffic/no-data silent |
| Tests | #14 (steady misses, zero hits → fires) + #14b (healthy mix → silent) — 19 promtool cases now |
| Runbook | `ProductCacheSilentlyDead.md`: logs → connectivity/TLS (`REDIS_SSL`, Walk 90) → config → blast radius; and why it's a ticket, not a page (fail-open means users are fine until the next spike) |

CLAUDE.md's trio (alert + test + runbook + README row) shipped together.

Walk 91 lesson: watch **outcomes, not causes** — one hit-rate alert covers every way the cache can silently die, including the ways nobody has imagined yet. Cause-shaped alerts (one per misconfig) are whack-a-mole; outcome-shaped alerts are the net under the whole act.

## Walk 92: the backup nobody would miss until the restore (Nov 9, 2026)

Scope: `postgres/backup-cronjob.yaml` re-walked with Walk 91's outcome-watchdog lens. The job itself is genuinely well-built — `set -euo pipefail`, dump-to-`.part`-then-rename (a truncated dump can never masquerade as a good backup), retention delete only after success, `concurrencyPolicy: Forbid`, deadline, non-root. The gap was around it:

| Found | Why it mattered | Fix |
|---|---|---|
| Nothing watches whether the backup actually HAPPENS. `failedJobsHistoryLimit: 3` keeps evidence for a human who never looks; a suspended CronJob, a schedule typo, a full 2Gi PVC or a rotated password all fail (or skip) silently, forever | Backups are the textbook silent-failure: the first person to notice a year of missed backups is the person doing the restore. RPO is a promise about the WORST day, kept or broken on all the ordinary days nobody checked | `PostgresBackupMissed` (ticket): `time() - kube_cronjob_status_last_successful_time > 26h` — **freshness, not failure-count**, so "failed" and "never ran" are the same alert. Promtool tests #15/#15b (21 cases now), runbook (triage order: suspended → history → PVC/secret/deadline/policy; manual `create job --from=cronjob` verify; restore-drill reminder), README row. Honest dependency stated in the rule: metric needs kube-state-metrics — the lab cluster's part, same class as Walk 51's labelmap note |

Walk 92 lesson: **a scheduled job's success history answers "did it work when it ran" — freshness answers "is it running at all", and only freshness survives the failure modes where the job never starts.** Alert on `last_successful_time`, not on failure counts.

## Walk 93: the exporters that were on but walled off (Nov 9, 2026)

Scope: `msk.tf`, re-walked with Walk 90's two-ended-contract lens. The cluster config is sound (RF 3 / minISR 2 / auto-create off, IAM-only auth, TLS in transit + at rest, broker logs to CloudWatch). The gap mirrors Walk 90 exactly:

| Found | Why it mattered | Fix |
|---|---|---|
| `open_monitoring.prometheus` enables the JMX exporter (:11001) and node exporter (:11002) "scraped by the in-cluster Prometheus" — but the MSK security group's only ingress was 9092–9098 (the Kafka listeners). Ports 11001/11002 were **enabled on the broker and blocked at the SG** | Same shape as Walk 90's Redis TLS: a feature switched on at one end, its port closed at the other, and a comment ("scraped by Prometheus") asserting a path the security group silently denies. Broker dashboards/alerts would be permanently empty with no error — just no data | Second ingress rule for 11001–11002 from the cluster SG only, with the why. Same `security_groups = local.cluster_sg_ids` scoping as the Kafka rule — brokers stay unreachable from anywhere but the nodes |

Walk 93 lesson: `open_monitoring` / "enable exporter" flags turn the metric *source* on; the *path* to it is a separate firewall/SG/NetworkPolicy decision in another resource. Every "enabled_in_broker = true" (or its Redis/RDS equivalent) owes a port-reachability check at the other end.

## Walk 94: the fix was right, the test couldn't see it fire (Nov 10, 2026)

Scope: a RED CI — Walk 92's push (`58baa41`) failed the `shopflow` validate job on `promtool test rules`. Not a flaky infra download (those were Walks 44/48); a real test defect I shipped in Walk 91.

| Found | Why it mattered | Fix |
|---|---|---|
| `ProductCacheSilentlyDead` carried `for: 15m`, and its promtool test evaluated at `eval_time: 16m` expecting the alert to fire — but got `[]`. `rate(...[15m])` needs ≥2 points before it returns anything, so the alert condition can only start being true at minute ~2; from there to minute 16 is 14 minutes of pending time, **less than the 15m `for`** — so at eval time the alert was still PENDING, correctly un-fired. The alert logic was fine; the `for` was both too long and untested-against | A green local reason ("the expr is obviously right") shipped a red CI, because I didn't run promtool before pushing (no Docker this session) and the 16m window hid a 15m `for`. The 15m `for` on top of a 15m rate window was also just slow — double-counting the smoothing | `for: 15m → 5m` (the `[15m]` rate window already supplies the sustained-behaviour smoothing; 5m only guards a single-eval blip), with a comment explaining both the semantics and the test trap. Now fires by minute ~7, well inside the 16m test. Walk 92's PostgresBackupMissed tests had passed — only this one was red |

Walk 94 lesson: **`for:` and a `rate([window])` both impose latency, and they stack** — a `for` as long as the rate window roughly doubles detection time for no extra signal. And the honest one: I pushed a monitoring change I couldn't run locally and trusted the expression's obviousness; the test existed precisely to catch what obviousness misses, and it did — the process worked, my pre-push check didn't. Where promtool can't run locally, the alert-under-test deserves extra scrutiny of `for` vs the test's eval window.

## Walk 95: "same rule, two engines" — same logic, different scope and status (Nov 10, 2026)

Scope: STATE §2's claim that Kyverno and Gatekeeper enforce "the same rule". The Rego and the YAML genuinely match on logic — both reject `:latest` and untagged images across containers/initContainers/ephemeralContainers (Walk 16's init-container coverage is present in both). But "the same rule" hid two differences:

| Found | Why it mattered | Fix |
|---|---|---|
| **Scope:** Kyverno's `disallow-latest-tag` matches `Pod` cluster-wide; the Gatekeeper constraint matches `Pod` only in `namespaces: ["shopflow"]`. A `:latest` pod in another namespace is blocked by one, allowed by the other | "The same rule" implies interchangeable enforcement; they aren't. For a learning repo comparing engines, the *difference* is the lesson — but only if it's stated, not papered over | README now states the scope difference explicitly |
| **Status:** CI runs `kyverno apply` (enforced + tested); it never runs `gator test`, and kubeconform skips Gatekeeper's CRD-backed kinds — so the Gatekeeper policy is unexecuted reference material (Walk 50's "never fired" risk, in miniature) | Presenting both as live controls overstates the admission posture; the honest version is "one enforced+tested, one for Rego comparison" | README + STATE §2 now label Kyverno as enforced/CI-tested and Gatekeeper as reference/shopflow-scoped |

Walk 95 lesson: **"the same rule in two tools" is three claims — same logic, same scope, same enforcement status — and the marketing-friendly phrasing collapses them.** When comparing two implementations of one policy, verify all three, and say which one actually runs.

## Walk 96: fintech/payments add-on — the double-entry ledger skeleton (Nov 10, 2026)

A new direction, not a correction: Abhishek is targeting Fintech / Payments / High-Transaction roles and wants ShopFlow to *also* defend his OSTTRA post-trade experience — explicitly **additive** ("goal change nahi, add-ons; baaki tech stack hataana mat"). So nothing was removed; the e-commerce stack stands, and a payments lens + one new service go on top.

**Two deliverables, skeleton-first:**
1. `docs/fintech/README.md` — the tracker mapping the whole payments roadmap to ShopFlow: each item marked ✅ already-here / 🟡 partial / 🆕 new, each with a one-line OSTTRA defense sentence (pattern + where-used + what-breaks-without-it), plus a 0–5 build order. This surfaced how much ShopFlow *already* is a payments system: idempotency (Walk 45), outbox+inbox, choreography saga + compensation (Walk 43), optimistic locking, DLT, reconciler — all genuinely present. The real gaps: a double-entry ledger, reconciliation, explicit auth/capture/settle states, money-as-minor-units.
2. `ledger-service` (new Maven module, skeleton) — the highest-value gap. The double-entry invariant (`DoubleEntry.validate`: debits == credits, single currency, ≥2 legs), `Money` as minor-units (no float — the classic payments filter), immutable append-only `Posting`, `JournalEntry` with an idempotency-key unique constraint, and `JournalEntryStatus` as the trade-lifecycle state machine (INITIATED→AUTHORIZED→CAPTURED→SETTLED→RECONCILED, +FAILED/REVERSED, illegal transitions rejected). Persistence, REST and the saga consumer are honest `UnsupportedOperationException` + `TODO(increment N)` stubs — the invariant and state machine are real and unit-tested (14 tests), the plumbing is next.

Scope discipline: the module is wired into the reactor (so CI's `test` job compiles + tests it) but deliberately NOT added to the CI image matrix, k8s, helm or monitoring yet — that is increment 5. So this is CI-safe (green) while being a genuine skeleton, not a stub nobody builds.

Walk 96 lesson: when a project needs to speak to a new domain, don't rebuild — **re-map first (what already fits the new frame), then add only the true gap.** Most of ShopFlow was already a payments system in e-commerce clothing; the ledger is the one missing organ, and a skeleton with a real, tested invariant core beats a fully-wired service with hand-waved correctness.

## Walk 97: ledger increment 1a — persistence that can't half-post (Nov 10, 2026)

First real implementation on the Walk-96 skeleton (verified green on `7d756ce` first — no building on an unverified base). Increment 1a = persistence, deliberately before REST.

- `LedgerService.record()` now writes the `JournalEntry` + every `Posting` in **one `@Transactional`**, so the ledger is never left unbalanced mid-write; `DoubleEntry.validate` runs first, so a bad request never reaches the DB at all.
- **Idempotency** by the unique `idempotency_key`: a replayed source event returns the existing entry and posts nothing more — with the order-service Walk-45 recovery (catch the unique-constraint loss of a concurrent double-post, re-fetch the winner), because the pre-check is an optimization and the constraint is the guarantee.
- **Chart of accounts is controlled** (`AccountService`): a posting to an unknown account code is rejected (`AccountNotFoundException`), not silently auto-created — a typo can't conjure an account that quietly absorbs money. Account create is itself idempotent (same race recovery).
- **Balance is derived** (`balanceOf` = signed sum of an account's postings), never a stored column — the property reconciliation will rely on, kept visible rather than cached.
- 5 persistence tests (`@SpringBootTest` + H2, `@Transactional` rollback for isolation): balanced entry persists + balances derived, idempotent replay posts once, unbalanced rejected, unknown account rejected, wrong-currency account rejected.

Still skeleton-honest elsewhere: outbound `LedgerEntryRecorded` event + the inbound saga consumer are increment 2; REST is 1b. Nothing in the existing stack touched.

Walk 97 lesson: for a ledger, the two invariants that must hold at the *persistence* boundary — "never half-post" (one transaction) and "post once" (unique key + race recovery) — come before any API. Build the thing that can't corrupt money first; the HTTP shape on top is the easy part.

## Walk 98: ledger increment 1b — the HTTP surface (Nov 10, 2026)

On the green 1a base (`a3c6228` test job confirmed), the REST layer:

- `POST /api/v1/accounts` (create, idempotent), `POST /api/v1/journal-entries` (record — idempotent, safe to retry: same key returns the same entry, never double-posts), `GET /api/v1/accounts/{code}/balance` (derived), `GET /api/v1/journal-entries?reference=` (audit/recon view).
- The request speaks account codes + minor-unit amounts + direction; the controller maps each line to a `PostingLine(code, direction, Money.of(amountMinor, currency))` — the API's shape is the ledger's boundary, entities stay internal (DTO records, never exposing `@Entity`, the same discipline ArchUnit enforces in order-service).
- `LedgerExceptionHandler` (RFC-7807, mirroring inventory's): a well-formed-but-unpostable request — unbalanced, or referencing an unknown account — is **422** (the server understood it and the business rule said no), a malformed one (blank currency, empty lines, bad types) is **400** via bean validation. The 400-vs-422 split is a small interview tell: "unbalanced isn't a bad request, it's an unprocessable one."
- 5 MockMvc tests through the full stack: balanced post → derived balances read back, replay posts once, unbalanced → 422, unknown account → 422, malformed → 400. Unique account codes per test keep balances isolated without a test transaction.

Increment 1 (a+b) done: a ledger you can create accounts in, post balanced entries to idempotently, and read derived balances from — with the invariants (never half-post, post once, controlled accounts, derived balance) all enforced and tested. Increment 2 = wire it to the saga (payment events → double-entry) via an inbound consumer + outbound outbox event.

Walk 98 lesson: the 400/422 boundary is exactly the validate-first design made visible — bean validation (shape) is 400 and runs before the handler; the domain invariant (balance) is 422 and runs inside the service. Two layers, two status classes, and the code path already separates them.

## Walk 99: my own idempotency recovery was broken by @Transactional (Nov 10, 2026)

Self-walk on the code I'd just written (Walks 96–98). A senior reviewer's first target is new code that "looks obviously right" — and the ledger's idempotency recovery was exactly that trap.

| Found | Why it mattered | Fix |
|---|---|---|
| Both `LedgerService.record()` and `AccountService.create()` were `@Transactional` **and** caught `DataIntegrityViolationException` internally to recover from a concurrent same-key insert (return the winner). That recovery cannot work: when the unique-key violation fires, Spring marks the method's transaction **rollback-only**; the catch re-fetches and returns the winner, but the method's commit then throws `UnexpectedRollbackException` past the `return` — so the losing caller gets an exception, not the winner's entry | This is the headline payments feature (retry-safe posting) silently broken under the one condition it exists for — concurrency. All my sequential tests passed because none of them raced; "replay returns the same entry" (sequential) and "concurrent double-post recovers" (parallel) are different claims, and I'd only tested the first. It's the exact trap `OrderService.placeOrder` was structured to avoid (non-`@Transactional` method, atomic write via `TransactionTemplate`, catch outside) — and I didn't replicate that structure | `record()` is no longer `@Transactional`: the entry+postings write moves into `transactionTemplate.execute(...)` (one atomic tx, still "never half-post"), and the `DataIntegrityViolationException` catch sits **outside** it, so the re-fetch runs in a fresh transaction that sees the committed winner. `create()` drops `@Transactional` the same way (each repo call its own tx). New `LedgerConcurrencyTest` (CyclicBarrier, 8 threads, same key, NOT `@Transactional`) proves it: exactly one entry, every thread gets the winner, money moved once — it would have thrown `UnexpectedRollbackException` on the old code |

Walk 99 lesson: **a `@Transactional` method cannot catch and recover from its own constraint violation** — the violation poisons the transaction, so the "recovery" dies at commit. Recovery from a unique-key race must live outside the failed transaction (non-transactional method + `TransactionTemplate`/separate bean for the atomic part). And the deeper one: I reviewed everyone else's concurrency for 98 walks and then shipped the same class of bug in my own fresh code — new code gets the adversarial walk too, especially the parts that "obviously" mirror a working pattern but don't.

## Walk 100: `spring.datasource` was nested under `jwt:` — order-service could not start against any real DB (Nov 11, 2026)

Context: ran the full `docker compose` stack end-to-end for the first time (a teaching session — trace one order from `POST` to Kafka). order-service crash-looped with `Failed to configure a DataSource: 'url' attribute is not specified` / `Failed to determine a suitable driver class`, even though `DB_URL` was correctly set in the container env.

| Found | Why it mattered | Fix |
|---|---|---|
| In `order-service/src/main/resources/application.yml`, the `datasource`, `jpa` and `mvc` keys were indented under the top-level `jwt:` block (2 spaces) instead of under `spring:`. So the real property was `jwt.datasource.url` and `spring.datasource.url` was empty → Spring Boot could not build a HikariDataSource. `git log` on the file confirms it: the original commit (`c851d87`) had them correctly under `spring:`; a later edit that added the `jwt:` and `spring.security.oauth2` blocks pushed `datasource/jpa/mvc` under `jwt:`. | This is not a local-only glitch — the packaged app uses `application.yml` with the default profile in **every** environment, so order-service would fail to get a datasource in k8s/prod exactly as it did locally. It was invisible because the **entire test suite overrides the datasource** via `application-test.yml` (H2) and `@DataJpaTest`/`@SpringBootTest` slices, so "all tests green" never exercised the real config path. Textbook *green that is red*: the one config the app actually ships with was the one nothing ran. | Move `datasource`, `jpa`, `mvc` back under `spring:` (same indent level as `spring.security`); leave `jwt:` with just `audience`. Verified live: after the fix, order-service reaches `health/readiness = UP`, places an order, and the full saga (CONFIRMED → payment CAPTURED → PAID) runs end-to-end. |

Walk 100 lesson: **a 100% green test suite tells you nothing about config the tests override.** Datasource, security issuer, connection pools — tests routinely swap these for H2/mocks, so YAML structure bugs in them sail through CI untouched. The only thing that exercises the shipped `application.yml` is actually starting the packaged app with production-shaped env — which, before today, had never been done for this stack. A "does the jar boot with prod profile + real env?" smoke check (even one container start in CI) would have caught it on day one.

## Walk 101: the local stack had never actually been run — three environment bugs blocked a fresh checkout (Nov 11, 2026)

Same first-ever end-to-end run surfaced three more real bugs. None are caught by `make test`/CI because they live in the compose/runtime layer the test suite never touches. Grouped because they share one root: *the `docker compose` stack was authored but never booted on a clean machine.*

| Found | Why it mattered | Fix |
|---|---|---|
| `k8s/base/postgres/init-db.sh` had **CRLF** line endings. Mounted into `postgres:16-alpine` and run by the entrypoint, the shebang became `#!/bin/sh\r` → kernel error `/bin/sh^M: bad interpreter: No such file or directory`, postgres init failed (exit 126), and every service's DB dependency failed to start. | A Windows checkout (autocrlf) makes this bite anyone — the whole stack is dead at the database. Nothing in CI runs this script against a container, so it was never exercised. | Convert to LF, and add a repo-root `.gitattributes` pinning `*.sh eol=lf` (plus Dockerfile/yaml) so the recurrence is impossible on future checkouts. |
| Keycloak realm users `alice`/`bob` had `email` but no `firstName`/`lastName`. Keycloak 26.3 (the pinned image) enables the declarative user profile with those as required, so login dynamically triggers the `VERIFY_PROFILE` required action — password grant fails with `invalid_grant: Account is not fully set up`. The missing action never appears on the stored user, which is what makes it baffling. | No one can authenticate → the API is unusable → the entire demo/stack is blocked at step one. The realm JSON was written for an older Keycloak's defaults and the image was later bumped to 26.3. | Add `firstName`/`lastName` to both users in `shopflow-realm.json`. |
| order-service's JWT issuer was `http://localhost:8180/...`. Inside the container `localhost` is the container itself, so the JWKS fetch got `Connection refused`. The compose author's `extra_hosts: localhost:host-gateway` does **not** fix it — `/etc/hosts` already has `127.0.0.1 localhost` first, so `localhost` still resolves to the container. | JWT validation can never succeed → every authenticated request is 401 → the service is up but useless. | Point `KC_HOSTNAME` and `JWT_ISSUER_URI` at `http://host.docker.internal:8180` — one URL reachable from both the host (to get a token) and the container (to validate it), and the token's `iss` (set by `KC_HOSTNAME`) then matches what order-service expects. Verified: token issued, order placed, 201. |

Also added (dev experience, not a bug): an **Adminer** service (`http://localhost:8888`) and a published `5432` port so the databases can be browsed from a UI / desktop client while learning.

Walk 101 lesson: **"the tests pass" and "a human can run it" are different guarantees, and a learning/interview repo needs both.** Everything here lives in the gap CI structurally cannot see — container line endings, an IdP image's new defaults, container-vs-host network identity. The cheapest insurance is to actually boot the stack once on the target OS (and ideally in CI via a compose-up smoke job), because the first real `up` is where all of these surface at once.

## Walk 102: adversarial sweep of the saga + ledger — a near-miss, then verified clean (Nov 11, 2026)

Having just watched one order run CONFIRMED → payment FAILED → CANCELLED live, I went hunting for a real correctness bug in the compensation paths and the (newest) ledger code. Net result: **no bug** — but one near-miss worth recording, because the discipline is the point.

**Near-miss (almost manufactured a finding):** `LedgerController.record()` returns `201 Created` on an idempotent *replay*, where the sibling `OrderController` returns `200` for a repeated `Idempotency-Key`. I started to "fix" this as an HTTP-contract inconsistency — until I read `LedgerApiTest`, which **deliberately asserts** `status().isCreated()` on the replay with the comment "idempotent: safe to retry". It is a tested design choice (201 = "the entry exists", defensible), not an accident. Overriding a deliberate, tested decision is manufacturing a finding, so I left it. *Verify the intent before calling something a bug — a sibling's different convention is not proof of a defect.*

**Verified clean (each a claim I tried to break and couldn't):**
- **`inventoryClient.release()` idempotency** — the saga calls it in five places (`cancel`, `onPaymentFailed`, `onPaymentRefunded`, `reconcile`) on the premise "release is a safe no-op if nothing was reserved". Confirmed end to end: inventory's `DELETE /reservations/{ref}` is `@ResponseStatus(NO_CONTENT)` and `ReservationService.release` is `findByOrderRef(...).filter(RESERVED).ifPresent(...)` — a missing or already-RELEASED reservation is a silent no-op, never a 404/throw. The client's lack of `onStatus` handling is therefore fine. The premise holds.
- **Saga status guards** — `onPaymentCaptured/Failed/Refunded` are all `filter(status)`-guarded, so duplicate/late/out-of-order deliveries are no-ops; the cancel/charge race (Walk 43) is explicitly handled by routing a captured-but-cancelled order back into the refund saga.
- **Money precision** — payment `amount` is `numeric(12,2)` and the entity declares `precision=12, scale=2` (match); amount is `price.multiply(quantity)` in `BigDecimal` (no float); ledger stores `amount_minor bigint check (>0)` with signed direction. No truncation surface.
- **No sibling of the Walk 100 bug** — checked all five services' `application.yml`: only order-service had `datasource` mis-nested; the rest have it correctly under `spring:`.
- **Walk 100 blast radius** — confirmed the k8s base and prod overlay inject `DB_URL` (not `SPRING_DATASOURCE_URL`), so the mis-nesting broke order-service in prod too, not only locally — the severity claim is real.

Also self-caught in CI: the Walk 101 `KC_HOSTNAME` comment was 237 chars and failed the yamllint `line-length` (160) gate — the one job that went red. Split into two comment lines; every other job (tests, images, validate, terraform, schema-vs-postgres, k6) was green. *My own doc change gets the same gate as code.*

Walk 102 lesson: **"verified clean" is a real outcome, and the way to earn it is to try to break each safety claim, not to admire it.** The temptation on a quiet sweep is to promote a style difference (201 vs 200) into a "bug" to have something to show; the honest move is to read the test that pins it and move on. The actual value produced was negative-space: five load-bearing assumptions now have a confirmation behind them instead of a comment.

## Walk 103: infra-layer sweep — a CRLF scare chased to ground, then the prod overlay's brittle positional patches verified (Nov 11, 2026)

CI first: confirmed the prior push (`970f505`) is green — both the `CI` and `shopflow` workflows `success`, closing the Walk 102 lint-fix thread. Then a fresh 30-min adversarial hunt, this time deliberately in the **infra layer** (k8s/Helm/compose/overlays) — the place CI only *syntactically* validates (kubeconform/yamllint check shape, not semantics), and exactly where Walks 100–101 had just drawn blood. Net result: **no new bug** — one real scare run down to clean, and the single most dangerous construct in the repo proven correct.

**The scare (chased to ground, not manufactured):** a first-pass `grep -c $'\r'` over every `*.sh` reported **14 CR chars in `k8s/base/postgres/init-db.sh`** — the exact file whose CRLF shebang was the Walk 101 postgres-crash bug. If true, the fix had regressed and the file docker-compose **bind-mounts** would again carry `#!/bin/sh\r`. I did *not* trust the grep (it could cut both ways) and nailed it at the byte level: `git ls-files --eol` → `i/lf w/lf`, `od -c` on the first line → `# ! / b i n / s h \n` (no `\r`), and an authoritative `python … .count(b'\r')` → **0 CR, 14 LF**. The "14" was the grep matching line *count*, not carriage returns — a false positive. The fix is intact. *A scary signal is a reason to measure, not to act; the byte count is the truth, the tool's summary is not.*

**Verified clean (each a claim I tried to break):**
- **The prod overlay's positional env patches** — `k8s/overlays/prod/kustomization.yaml` rewrites each service's DB_URL with JSON6902 `op: replace path: …/env/1` and inserts RDS_ENDPOINT at `…/env/0`. Positional index patches are the most fragile thing in the repo: if any service's base `env` list didn't have DB_URL at index 1, the patch would silently corrupt the *wrong* variable and kustomize/kubeconform would still pass. Checked all four base deployments: every one is `env[0]=DB_POOL_SIZE, env[1]=DB_URL`, so the patch is correct everywhere. Also confirmed the ordering trick works: RDS_ENDPOINT is inserted at index 0 so it is defined *before* DB_URL's `$(RDS_ENDPOINT)` K8s dependent-var expansion — and the `replace env/1` is sequenced before the `add env/0` within each patch, so it lands on DB_URL while it is still at index 1. (Latent fragility worth a STATE §4 note: reorder a base env list and prod breaks silently — CI can't see it.)
- **Walk 100 fix, end to end** — `order-service/application.yml` now has `datasource/jpa/mvc` under `spring:` and `spring.datasource.url: ${DB_URL:…}`; the base deployment and prod overlay both inject `DB_URL`. The shipped config and the manifests agree.
- **Reservation concurrency (inventory)** — `reserve`/`release` idempotency holds: `decrementStock` and `transition` are conditional single-UPDATEs (`WHERE … AND status/quantity`), the row lock serialises concurrent releases so exactly one caller gets `1` back and only it increments stock — no phantom double-restock. The entity deliberately has no in-memory status flip and no `@Version`; the conditional UPDATE *is* the guard.
- **Payment saga** — `charge` dedupes by eventId (Payment PK), `refund` by state (only a CAPTURED row refunds; REFUNDED/FAILED are no-ops). The load-bearing gateway-idempotency claim is honestly placed on the *real* adapter in the `PaymentGateway` contract; `FakePaymentGateway` is a documented stateless stand-in, so its lack of dedupe is not a defect. (Contract refined in **Walk 161**: the processor key must be *per-operation* — `orderRef:authorize`/`:capture`/`:refund` — not a bare shared `orderRef`, because Stripe rejects one Idempotency-Key reused across its three different endpoints.)
- **Network policies vs. reality** — egress is least-privilege and matches each pod's real callees (order→inventory/postgres/kafka/keycloak/otlp; payment/notification→postgres/kafka/otlp; inventory→postgres/redis/otlp). `postgres-backup-egress` allows only postgres:5432 — and the backup cronjob writes to a **PVC**, not offsite, so nothing is silently blocked. Kafka has no egress policy (only default DNS), but it is single-node (`replicas: 1`, no overlay scales it) so controller-quorum traffic is pod-loopback; a real gap only if Kafka is ever scaled in-cluster (it won't be — prod uses MSK).
- **Dockerfile + probes** — multi-stage on `eclipse-temurin:21`, non-root `USER 10001`, `MaxRAMPercentage=75` + `ExitOnOutOfMemoryError`; all five services' readiness group is `readinessState,db` (not kafka) so a Kafka outage never pulls a pod from the LB.

Walk 103 lesson: **the infra layer has its own "green that is red" — kustomize build and kubeconform pass on a patch that targets the wrong index or a selector that matches nothing.** The way to audit it is the same as code: pick the single most brittle construct (here, positional `env/N` patches) and prove the assumption it rests on, service by service. And the meta-lesson from the CRLF scare: when a cheap tool screams, drop to the byte level before you believe it — most of a senior's credibility is *not* crying wolf.

> Walks **104–105** were build increments, not bug hunts: the ledger→saga **inbox** wiring and the **reconciliation** control (fintech increments 2–3). They are logged in [`fintech/README.md`](fintech/README.md) + [`fintech/02-inbox-and-reconciliation.md`](fintech/02-inbox-and-reconciliation.md), and Walk 106 below is the adversarial walk over exactly that fresh code.

## Walk 106: adversarial walk over my own increment 2–3 code — two real self-invocation/ordering bugs (Nov 11, 2026)

Walk 99's rule is that new code gets the adversarial walk *too*, especially the parts that mirror a working pattern. So I turned the senior-reviewer lens on the ledger saga + reconciliation code I'd just written and green-lit. Two real bugs, both in the class "an annotation/lifecycle looks right but doesn't fire where you think" — the same family as Walk 99.

| Found | Why it mattered | Fix |
|---|---|---|
| **`ReconciliationService.reconcile()` was `@Transactional(readOnly=true)`, but its only in-bean caller `scheduledReconcile()` invokes it as a plain `this.reconcile(...)` — a self-invocation that bypasses the Spring proxy.** So on the *scheduled* (production) path the transaction annotation did **nothing**; it only took effect when called directly, e.g. from the test — which is exactly what hid it (tests green, prod path silently un-transactional). The same proxy/self-invocation trap as Walk 99. | Low *impact* (the reads are committed-read, no write, no lazy loading, and every CASH posting's entry is committed in the same unit as the posting, so the two reads can't see a posting with a missing entry) — but the annotation asserted a guarantee the real path never got, and "it works in the test" was proving the wrong path. Left as-is, the next person adds a lazy association or a second write "under the same read-only tx" that isn't there. | Removed the annotation rather than trying to make it fire: the reads genuinely need no transaction, and wrapping the scheduled path *would* be wrong anyway — it would pin a DB connection across the (potentially remote) settlement-statement fetch. Documented why. Tests still pass because the test class is `@Transactional`, so the reads join the test's own tx. |
| **Control accounts (CASH / SALES_REVENUE) were seeded by an `ApplicationRunner`, but the `@KafkaListener` that posts to them starts consuming earlier in the startup sequence.** `@KafkaListener` containers are `SmartLifecycle` beans started during context `finishRefresh()`; `ApplicationRunner` callbacks run *after* that, in `callRunners()`. So on a cold start the ledger consumer can pick up an `earliest`-offset `PaymentCaptured` and call `accounts.require("CASH")` **before** the runner created it → `AccountNotFoundException` → error-handler retry/backoff → a dead-letter if seeding loses the race. Invisible in tests (no real broker; the listener is never started — `auto-startup:false`). | A cold-start deploy replaying historical payment events could dead-letter the first ones for no real reason — a self-inflicted `KafkaMessageDeadLettered` page on a fresh ledger pod. Reference data that *must* exist before the first event does not belong in a post-refresh runner. | Seed the control accounts as **reference data in a Flyway migration** (`V2__control_accounts.sql`): migrations run during context initialization, before any `SmartLifecycle` listener consumes, so the accounts are guaranteed to exist first. Dropped the `ApplicationRunner`; `LedgerAccounts` is now just the code/currency constants. |

Walk 106 lesson: **the parts of fresh code most likely to be wrong are the ones that "obviously" work because a test is green — and the test is green precisely because it exercises a different path than production.** A `@Transactional` self-invocation fires from a direct test call but not from the real scheduler; a `@KafkaListener` never starts in a broker-less test, so it never races the seeder it races in prod. Both bugs live in the gap between *how the test reaches the code* and *how production reaches it*. Reviewing my own code the day I wrote it caught both — the Walk 99 discipline (new code gets the walk too) is the whole point.

## Walk 107: AWS Terraform security sweep — verified clean (Nov 11, 2026)

`tflint` (the CI gate) checks HCL validity and provider rules, not whether the infra is actually secure — so I took the senior/security-reviewer lens to `infra/terraform/aws/` and tried to break each security claim. Each one held.

**Verified clean (each a claim I tried to break):**
- **No open data-store ingress** — RDS/MSK/ElastiCache security groups allow their port only from `local.cluster_sg_ids = [module.eks.node_security_group_id]` (EKS nodes), never `0.0.0.0/0`. The only `0.0.0.0/0` anywhere is **egress** (standard), not ingress.
- **Encryption on everywhere** — RDS `storage_encrypted = true`; ElastiCache `at_rest_encryption_enabled` + `transit_encryption_enabled = true`; MSK `encryption_in_transit { client_broker = "TLS", in_cluster = true }`. The ElastiCache TLS flag specifically backs the prod k8s overlay's `REDIS_SSL=true` (Walk 90 cross-check: if transit encryption were off, the app's TLS handshake would fail into a silent dead cache — it is on, so the assertion holds).
- **Data stores are private + not public** — RDS `publicly_accessible = false` on a dedicated `database_subnet_group`; MSK `client_subnets` and ElastiCache `subnet_ids` are `module.vpc.private_subnets`; VPC public subnets hold only ALBs + NAT. Nothing with data is reachable from the internet.
- **IAM least-privilege** — the CI OIDC role's ECR policy grants `ecr:GetAuthorizationToken` on `Resource = "*"` (correct — it is an account-level action AWS cannot scope to a repo ARN) but every *mutating* action (`PutImage`, `UploadLayerPart`, …) is scoped to `[for r in aws_ecr_repository.service : r.arn]`. Not a `"*"`-on-everything policy.
- **RDS safety rails** — `deletion_protection = var.environment == "prod"` and `skip_final_snapshot = var.environment != "prod"`, so prod cannot be deleted without a final snapshot; lower envs stay cheap.

One re-confirmed (not new): `ci-oidc.tf`'s trust `sub = repo:…:ref:refs/heads/main` is one of the already-tracked **six copies of the main-branch gate** (STATE §4 publishing-disabled item) — the repo has no `main` branch, so CI OIDC has never assumed this role. Known, documented, not a Walk finding.

Walk 107 lesson: **a linter that passes tells you the Terraform is *valid*, not that the infrastructure is *safe*.** The security review of IaC is its own pass — open ingress CIDRs, unencrypted or public data stores, and wildcard IAM are the real-money bugs, and none of them are things `tflint` fails on. Here the author had already closed all of them; "verified clean" on infra is as real an outcome as on code, and earned the same way — by trying to break each control, not admiring it.

## Walk 108: the Helm prod path disabled JWT audience validation that Kustomize prod enforces (Nov 11, 2026)

Two deploy systems describe the same services — Kustomize (base + prod overlay, the Argo CD path) and the Helm chart (`helm/shopflow-service` + per-service values). Any security hardening added to one and not the other is a silent drift, and drift between two IaC paths is exactly where a prod control quietly goes missing. So I diffed the security-relevant env between the two prod paths.

| Found | Why it mattered | Fix |
|---|---|---|
| order-service validates the JWT **audience** only when `JWT_AUDIENCE` is non-empty (`JwtDecoderConfig`: blank → issuer-only validation, deliberately, for dev). The **Kustomize prod overlay injects `JWT_AUDIENCE`** from the `shopflow-endpoints` ConfigMap with an explicit "prod must pin the audience" note (Walk 73). The **Helm chart sets it nowhere** — `grep -rn JWT_AUDIENCE helm/` is empty. So a prod deploy via Helm (`order-service.yaml` + `order-service-prod.yaml`) runs order-service with **audience checking OFF**. | A token minted for **any** client of the Cognito user pool — not just this API's client — would pass order-service's auth. That is the exact vulnerability Walk 73 closed, reopened on the Helm path because the fix only landed on the Kustomize path. The chart ships a real `*-prod.yaml`, so this is a supported prod path, not a hypothetical. | Add `JWT_AUDIENCE` (from `shopflow-endpoints/jwt-audience`) to `order-service-prod.yaml`. Subtlety that makes the drift easy to introduce: **Helm replaces list values across `-f` files, it does not merge them** — so the prod `env` had to repeat the four base entries (INVENTORY_URL/KAFKA/JWT_ISSUER_URI/OTLP) *plus* the new one, or it would have wiped them. (payment-service needs no audience — it has no JWT path — so only order-service drifted.) |

Walk 108 lesson: **when two IaC systems describe the same system, every security control has to be checked in *both* — a fix applied to one is not applied to the system.** The Kustomize overlay was correct and well-commented; that is exactly what made the gap invisible, because a reviewer reads the good overlay and assumes the control exists. The only way to catch it is to diff the two paths for the specific control (here: `grep JWT_AUDIENCE` across both) rather than trust that a hardening "was done". And the Helm-specific trap underneath it — list values replace, they don't merge — is why the audience couldn't just be appended as a one-line delta.

## Walk 109: the Argo Rollouts path left its two services' HPAs targeting a scaled-to-zero Deployment (Nov 11, 2026)

Staying in progressive-delivery: `k8s/rollouts/` is a standalone kustomization (not wired into the prod overlay) that converts order-service (canary) and inventory-service (blue-green) to Argo `Rollout`s via `workloadRef`. The analysis template was already correct (the canary-hash filtering is the Walk 51 fix). The bug was one layer out — in how autoscaling survives the Deployment→Rollout switch.

| Found | Why it mattered | Fix |
|---|---|---|
| Both Rollouts use `workloadRef` to the base Deployment with `scaleDown: onsuccess`, so once the Rollout is healthy it **scales that Deployment to 0** and serves from its own ReplicaSets. But the base HPAs (`k8s/base/*/hpa.yaml`) point `scaleTargetRef` at the **Deployment**, and the rollouts README explicitly said "Services/**HPA**/PDB are reused" — i.e. keep the Deployment-targeting HPA. So after promotion the HPA autoscales a workload pinned at 0 replicas (no pods → no CPU metrics), while the real, Rollout-owned serving pods are **never autoscaled at all**. | Applying the documented `kubectl apply -k k8s/rollouts` leaves the canary/blue-green services with dead autoscaling — a load spike that should scale order-service from 2→6 does nothing, because the HPA is watching the empty Deployment, not the Rollout serving the traffic. Argo Rollouts exposes the `/scale` subresource specifically so the HPA can target the Rollout; pointing it at the Deployment is the documented migration foot-gun. | Ship `k8s/rollouts/hpa.yaml`: HPAs with the **same names** as the base ones but `scaleTargetRef` → `apiVersion: argoproj.io/v1alpha1, kind: Rollout`, so `kubectl apply -k k8s/rollouts` updates each HPA in place to follow the Rollout. Added to the kustomization; README corrected from "HPA reused" to "HPA retargeted". Only the two Rollout services need it; notification/payment stay Deployments with the base HPA. |

Walk 109 lesson: **migrating a workload type (Deployment → Rollout) silently orphans everything that referenced the old type by kind** — HPAs, and anything else with a `scaleTargetRef`/`workloadRef`/owner selector. The Rollout and its AnalysisTemplate were textbook; the defect was in the *seam* between the new workload and the autoscaler that was "reused" across the migration. When a resource takes over another's role, audit every controller that was pointing at the old one — the reused HPA looked harmless precisely because nothing about it changed, which is the problem.

## Walk 110: the `require-resources` Kyverno policy skipped initContainers that its two sibling policies cover (Nov 11, 2026)

The CI comments made this one findable: the kyverno block explicitly cites "init-container coverage (Walk 16)" for `disallow-latest-tag` and "init-container securityContext coverage (Walk 17)" for `require-non-root` — two policies that were each deliberately extended to cover `initContainers`. So I checked whether the third resource-governance policy got the same treatment. It did not.

| Found | Why it mattered | Fix |
|---|---|---|
| `require-resources` validates `spec.containers[].resources` (cpu+memory requests, memory limit) but has **no `initContainers` clause** — unlike `disallow-latest-tag` (Walk 16) and `require-non-root` (Walk 17), which were both extended to cover init containers. So a pod whose app containers are compliant but whose **initContainer has no requests/limits** passes the policy. | An unbounded initContainer schedules with no CPU/memory reservation and no memory cap — it can OOM the node or evade the scheduler's bin-packing, the exact failure the policy exists to prevent, just on the container type it forgot. No shopflow pod uses initContainers *today*, so it is a latent gap, not a live breach — but the policy is `Enforce` cluster-wide and is the only thing stopping an unbounded init container from ever landing. | Add a conditional-anchor `"=(initContainers)"` clause mirroring the `containers` one (and matching how the sibling policies did it). **Ephemeral containers deliberately excluded** — the Kubernetes API forbids setting `resources` on them, so requiring it would make every `kubectl debug` attach fail. Added a `bad-init-resources-pod` fixture (compliant app container, resource-less initContainer) and the matching `kyverno apply` assertion in CI, exactly as Walks 16/17 did. Verified safe: the conditional anchor skips the (init-container-free) prod overlay, so `/tmp/prod.yaml` still passes. |

Walk 110 lesson: **a hardening applied to a *family* of policies has to be applied to every member, and "two of three got it" is the most dangerous state — because the two that did lull you into assuming the rule is enforced.** The tell wasn't in `require-resources` itself (it looked complete); it was in the *other* policies' comments announcing an init-container pass that this one never received. When you see "we covered edge case X here", the next move is to grep every sibling for X — the one that is missing it is the bug.

## Walk 111: checkout SLI math + notification-service — verified clean (Nov 11, 2026)

Turned the adversarial lens on the two things most likely to hide a quiet semantic bug that `promtool`/tests pass over: the multi-window burn-rate SLI (PromQL semantics, not syntax) and the notification consumer (at-least-once side effects). Tried to break each; both held.

**Verified clean (each a claim I tried to break):**
- **The "slow 2xx" term can't go negative** — `sli:checkout_bad` = `rate(5xx)` + (`rate(2xx count)` − `rate(2xx bucket le=1.0)`). The subtraction is non-negative because `http_server_requests_seconds_count` ≡ `..._bucket{le="+Inf"}` ≥ `..._bucket{le="1.0"}`, so the slow-request term is always ≥ 0 — no transient negative "bad" rate.
- **The `le="1.0"` bucket is guaranteed to exist** — `application.yml` pins `distribution.slo.http.server.requests: 1s`, so the SLI's `le="1.0"` selector always matches (the exact fragility Walk 14 noted: a histogram-bucket retune could otherwise drop it and the SLI would silently read empty).
- **Label-matching is moot in the subtraction** — both the count and the bucket terms are fully aggregated (`sum(rate(...))`) before subtracting, so it is scalar − scalar; per-series label alignment can't skew it.
- **Budget denominator excludes the client's faults** — valid attempts are `status=~"[25].."` (2xx or 5xx); 4xx and 429 (our own rate-limiting) are in neither numerator nor denominator, so a flash-sale 429 burst neither breaches nor dilutes the SLO. Burn thresholds are `burn_rate × (1−SLO) = burn_rate × 0.005`, and both windows of each multi-window alert reference recorded series that actually exist.
- **notification consumer ordering is the correct at-least-once choice** — `notify()` (the email side effect) runs *before* `processedEvents.save()`, so a crash between them re-delivers and re-emails (a harmless duplicate) rather than the reverse (saving dedupe state then losing the email — a silent missing notification). The `processed_event` dedupe + the Walk 59 14-day retention (covering retention + segment-roll replay) bound the duplicates.

Walk 111 lesson: **the SLI is the one piece of monitoring whose bugs are invisible by construction — a wrong denominator or a dropped bucket doesn't error, it just reports a comfortable number.** The only way to trust it is to re-derive the arithmetic against what the app actually exports (does `le="1.0"` exist? is `count ≥ bucket`?) rather than read the PromQL and nod. Here the author had already closed the subtle ones (Walk 14's bucket pin, the 429 exclusion); earning "clean" meant reproducing each guarantee, not assuming it.

## Walk 112: Gatekeeper vs Kyverno disallow-latest — verified clean (Nov 11, 2026)

After Walks 108/110 (drift between two systems describing the same thing), the obvious next target was the OPA Gatekeeper policy set, which re-implements admission control alongside Kyverno. If one engine's `disallow-latest` covered init containers and the other didn't, that is the Walk-16 gap again. It didn't.

**Verified clean:**
- **Both engines cover all container types** — Kyverno's `disallow-latest-tag` uses conditional anchors on `=(initContainers)`/`=(ephemeralContainers)`; Gatekeeper's Rego unions `spec.containers`, `spec.initContainers`, `spec.ephemeralContainers` into one `all_containers` set and checks each. Neither can be slipped a `:latest` init container. The Gatekeeper rego even cites Walk 16 for the same reason.
- **Scope is intentional, not a gap** — Gatekeeper implements only `disallow-latest` (as a deliberate "here is the same control in OPA/Rego" demonstration), not non-root/resources/signature; that is a documented single-policy comparison, not a missing-policy drift.
- **The one shared limitation is theoretical and equal** — both treat "the image ref contains a `:`" as "has a tag", so an *untagged* image from a registry that includes a `:port` (e.g. `registry:5000/app`) would read as tagged in **both** engines. It is a known image-reference-parsing edge, identical on both sides (so not a drift), and shopflow uses port-less `ghcr.io` refs with CI-pinned SHA tags, so nothing in this repo hits it. Not manufactured into a "fix".

Walk 112 lesson: **when you've found drift twice, the discipline is to keep checking the *next* parallel system — and to be just as willing to write "clean" when the two actually agree.** The value of the pass is the confirmation that the second admission engine enforces the same init-container rule the first does; promoting the shared `:port` parsing quirk into a bug would have been exactly the manufactured finding Walk 102 warned against — a theoretical edge, equal on both sides, that no manifest in the repo can reach.

## Walk 113: the k6 flash-sale test whitelisted a 409 it can never see — masking a real anomaly (Nov 11, 2026)

CI only runs `k6 inspect` on `loadtest/flash-sale.js` (parses `options`, sends no traffic), so any *semantic* bug in the thresholds is invisible to CI forever — it only bites on a real `k6 run` against a live stack. So I re-derived what statuses the buy-only flood actually produces against order-service, instead of trusting the comments.

| Found | Why it mattered | Fix |
|---|---|---|
| `http.setResponseCallback(http.expectedStatuses({min:200,max:399}, 409, 429))` whitelists **409** as a non-failure, and two comments assert out-of-stock returns a 409. But tracing it: inventory-service returns 409 *internally* → `InventoryClient` maps it to `InventoryRejectedException` → `OrderService.placeOrder` catches it → `order.reject()` → `saveWithEvent` → `created=true` → controller returns **201 with body status=REJECTED**. So to the k6 client the 297 losers are **201s**, never 409s. order-service only emits an external 409 on the **cancel / idempotency-race** paths (`GlobalExceptionHandler`: OrderNotCancellable / DataIntegrityViolation / OptimisticLocking) — and this test sends no Idempotency-Key and never cancels. | Two defects. (1) The whitelist **masks a real anomaly**: if order-service ever returned a 409 in a pure-buy flood (a regression — e.g. an unintended constraint violation on the hot path), `expectedStatuses(...,409,...)` swallows it instead of breaching `http_req_failed: rate<0.01`. The load test would stay green on a genuine fault. (2) The comments state "out-of-stock = 409" — **factually wrong about his own system** (it's 201 REJECTED). In an interview-prep repo (CLAUDE.md §5: notes stay honest), that's exactly the claim that collapses under a follow-up question. | Drop 409 from the whitelist — `http.expectedStatuses({min:200,max:399}, 429)` — so the one deliberate non-2xx (429, the rate limiter) still passes but an unexpected 409 now **fails the run** as it should. Rewrite both comments to the truth: out-of-stock is a 201 REJECTED (order-service absorbs inventory's internal 409), and the only legitimate non-2xx here is 429. `orders_confirmed: count==3` was already correct — reservation is synchronous (`placeOrder` → `inventoryClient.reserve()` → `order.confirm()` in the 201 body), so exactly the seeded stock of 3 confirms. |

Walk 113 lesson: **a "lenient" whitelist is a silent test-coverage hole — every status you mark expected is a class of failure the test agrees in advance never to notice.** The 409 looked like harmless defense, but defense against a status the system-under-test can't legitimately emit in this scenario isn't defense, it's a blind spot. The tell was the mismatch between the comment's claim (out-of-stock=409) and the actual code path (out-of-stock=201 REJECTED): when a test's *justification* for a whitelist entry is wrong, the entry itself is usually wrong too. And because CI only syntax-checks the script, nothing but reading the real request path could have caught it.

## Walk 114: payment-service gets a real guarded state machine — auth ≠ capture (Nov 11, 2026)

Constructive walk (fintech increment 4, slice 1), not a bug hunt — but driven by the same honesty rule: add only states with a real driver, and make the new invariant impossible to violate rather than merely documented.

**The gap.** payment-service collapsed the whole card flow into one `gateway.charge()` → status `CAPTURED`/`FAILED`. Two things wrong for a payments story: (1) a real charge is *two* processor calls — AUTHORIZE (the issuer's funds check, where declines happen) then CAPTURE (money actually moves) — and conflating them means you can't model a declined auth vs a failed capture, or ever do delayed capture; (2) the one real state invariant ("only a CAPTURED payment may be refunded") lived as an `if` in the listener, not in the entity — so any other caller, or an out-of-order saga replay, could call `markRefunded()` on a FAILED payment and silently corrupt it.

**What shipped (payment-service only — order/ledger event contract unchanged):**
- `Payment.Status` is now a guarded graph: `AUTHORIZED → {CAPTURED, FAILED}`, `CAPTURED → {REFUNDED}`, `FAILED`/`REFUNDED` terminal. Every mutation goes through `transitionTo`, which throws `IllegalPaymentTransitionException` on an illegal move. `markRefunded()` (unguarded setter) is gone; `capture()`/`failCapture()`/`refund()` are the only ways to move, each a guarded transition.
- `PaymentGateway` split `charge` into `authorize` + `capture`; `FakePaymentGateway` puts the card-limit decline in `authorize` (where it belongs) and makes `capture` always succeed (a valid hold rarely fails to capture).
- The listener now authorizes → persists the `AUTHORIZED` hold → captures → transitions to `CAPTURED`, emitting the same `PaymentCaptured` the order saga already consumes. A declined auth still produces `FAILED` + `PaymentFailed` exactly as before. So **external behaviour is identical; the internal model is now two honest steps and a guarded machine.**
- No DB migration: `status varchar(16)` already holds `AUTHORIZED` (10 chars). 6 pure-Java `PaymentStateMachineTest` cases prove the illegal transitions throw and the happy path flows; the existing embedded-Kafka tests (capture, card-limit decline, refund, declined-refund, redelivery dedup) still assert the unchanged outward behaviour.

**Why this is interview gold, not refactor theatre.** "My payment-service models the card lifecycle as a guarded state machine with distinct authorize and capture operations — authorize is the issuer funds check where declines happen, capture moves the money — so an out-of-order or replayed saga event can never drive an illegal transition (you can't refund a payment that only authorized, or re-capture a refunded one); it throws instead of silently rewriting a terminal state. Delayed capture is now a one-line change." Every clause of that is true against the code.

Walk 114 lesson: **an invariant enforced by an `if` at the call site is enforced only at *that* call site — move it into the entity and it holds for every caller, forever.** The tell that it was in the wrong place: the refund guard (`if status != CAPTURED`) and the capture decision were both re-deriving "what state is legal next" in business code, while the entity happily exposed a setter that ignored all of it. Pushing the legal graph into `Status.next()` and routing every mutation through one `transitionTo` is what turns "we're careful about transitions" into "illegal transitions are unrepresentable." And the honest scoping — persisting `AUTHORIZED` even though shopflow captures immediately, instead of faking `SETTLED` with no driver — is what keeps the next slice (settlement from reconciliation) real.

## Walk 115: the Grafana RED+saga dashboard — verified clean (Nov 11, 2026)

A dashboard is the perfect place for a silent bug: a panel whose `expr` names a metric the code never registers, or a recording rule that drops the `{{application}}` label, renders as an empty graph or a blank legend — never an error, and `promtool`/CI never load the dashboard JSON. So I checked all 12 panels of `shopflow-red.json` against what the apps actually export and what the rules actually record.

**Verified clean (each a way it could have been silently broken, checked):**
- **Every raw-metric panel names a metric the code registers** — micrometer lowercases `.`→`_` and suffixes counters with `_total`, so `outbox.unpublished`→`outbox_unpublished` (gauge, OutboxRelay), `orders.stuck.confirmed`→`orders_stuck_confirmed` (gauge, OrderReconciler), `kafka.dead.lettered`→`kafka_dead_lettered_total`, `payments.refund.failed`→`payments_refund_failed_total`, `orders`/`payments`→`orders_total`/`payments_total`. All present; no "No data" panel.
- **Every recording-rule panel resolves** — `service:http_requests:rate5m`, `service:http_error_ratio:rate5m`, `service:http_latency_p99:5m`, `sli:checkout_error_ratio:rate5m`/`rate1h` all exist in `recording-rules.yml`/`slo-rules.yml` with those exact names.
- **Legends aren't blank** — panels 1–3 legend on `{{application}}`, and their rules keep it (`sum by (application) (...)`, `histogram_quantile(..., sum by (application, le) ...)`). A `sum()` without `by (application)` would have left every legend empty; it doesn't.
- **The per-pod gauge uses the right aggregator** — panel 11 is `max(orders_stuck_confirmed)`, not `sum`. Every order-service pod sets that gauge to the same global DB count, so `sum` would report N×(pods) stuck orders; `max` reports the true N. Correct.
- **Datasource uid matches provisioning** — all panels point at `datasource.uid: "prometheus"`, and `provisioning/datasources/datasources.yml` provisions exactly `uid: prometheus`. A mismatch here would blank the entire board; it lines up.
- **Units match the data** — p99 in `s` (histogram is in seconds), rates in `reqps`, ratios in `percentunit` against a `0.005` budget line (0.5% = 99.5% SLO). Consistent.

Forward note (not a defect): after Walk 114, `payments_total` now also carries `status="AUTHORIZED"`, so panel 6 ("Payments by status") will grow an AUTHORIZED line for free — which is exactly the auth-vs-capture visibility that increment wanted, no panel change needed.

Walk 115 lesson: **a dashboard's correctness is entirely in the join between its `expr` strings and two things outside the JSON — the metric names the code emits and the label sets the rules preserve — and nothing in CI validates that join.** The only way to trust it is to walk every target back to its registration (does this counter exist? does micrometer spell it `_total`? does the rule keep `application`?). Earning "clean" here meant resolving all 12; promoting the new AUTHORIZED series into a "missing panel" bug would have been manufactured, since the existing by-status panel already renders it.

## Walk 116: the ledger's whole lifecycle state machine was dead code — reconciliation now drives it (Nov 12, 2026)

Hunting the ledger side of increment 4, I grepped for callers of `JournalEntry.transitionTo`. There were **none**. `LedgerService.record()` created every entry as `INITIATED`, and nothing ever moved it — so the entire `INITIATED→AUTHORIZED→CAPTURED→SETTLED→RECONCILED` lifecycle, with its guarded `canTransitionTo` graph and the `@Version` column that exists *specifically* "for the status transitions", was modelled, tested at the enum level, and then never used. Two defects in one: (1) the birth status was wrong — an entry posted from a `PaymentCaptured` event records money that has **already moved**, so `INITIATED` misrepresents it; (2) the lifecycle had no forward driver, so SETTLED/RECONCILED could never happen.

| Found | Why it mattered | Fix |
|---|---|---|
| `transitionTo` has zero callers; saga-posted entries are born `INITIATED` and frozen there forever. The money-movement record never reflects capture, settlement, or reconciliation — the status column is a constant. | For a payments/post-trade story this is the core artifact: the ledger is supposed to show where each movement is in its lifecycle (captured → settled T+1/T+2 → reconciled). Frozen at INITIATED, it says nothing — and claiming "I model the trade lifecycle" while the code never leaves the first state is exactly the interview answer that collapses when someone reads the code. | **Reconciliation becomes the real driver** (the only authentic trigger for SETTLED/RECONCILED in the system). Saga entries are now born `CAPTURED` (via a `record(...)` overload; the generic REST path stays `INITIATED`). When `reconcile()` finds a reference that ties out — present on the statement (**settled**) *and* matching the ledger (**reconciled**) — it advances that reference's entries `CAPTURED→SETTLED→RECONCILED`. Mismatched / unmatched references are **not** advanced: they stay `CAPTURED`, flagged by the existing exception buckets + `LedgerReconExceptions` alert, until a human resolves them. New `ledger.recon.reconciled` gauge; 3 recon tests (settle closes a matched ref, a second run is idempotent on the terminal entry, a mismatch is never quietly closed). No schema change (`status varchar(16)`, no CHECK). |

The transaction boundary was the trap to avoid: `reconcile()` is called by `scheduledReconcile()` **in the same bean**, so a `@Transactional` on it would be a self-invocation that bypasses the proxy and runs the settlement writes with no transaction on the scheduled path — the exact Walk 99/106 failure, and it would have looked fine from the direct-call test. So the writes run in an explicit `TransactionTemplate` (proxy-independent: identical on the scheduled and the test path), while the comparison reads and the possibly-remote statement fetch stay outside it so no DB connection is pinned across them.

Walk 116 lesson: **a guarded state machine with no caller is more dangerous than no state machine — it reads as a solved problem.** The enum, the `canTransitionTo` graph, the `@Version` column "for status transitions", the lifecycle javadoc: every signal said "this entry has a lifecycle," and the one fact that mattered — that `transitionTo` was never once invoked — was invisible until you grepped for the caller. The discipline that found it is the same one from Walk 110: don't read the model and nod; verify the model is *driven*. And the fix had to bring its own honest driver (recon match = settled+reconciled) rather than sprinkle transitions wherever — a state only earns its place when a real event moves the entity into it.

## Walk 117: Jenkinsfile vs GitHub Actions — image matrix verified consistent (Nov 12, 2026)

The Jenkinsfile claims to mirror `.github/workflows/shopflow.yml`, and Walks 108/110 proved drift-between-two-definitions-of-the-same-thing is where real bugs hide. The highest-stakes place for drift is the build/push **image matrix**: if one pipeline images a service the other doesn't, a deploy can ship a stale or missing image. So I diffed the service lists.

**Verified clean:**
- Both matrices are exactly `[order-service, inventory-service, notification-service, payment-service]` (Jenkinsfile line 68 / `shopflow.yml` line 227 + the prod-overlay pin lines). No `ledger-service` in either — correct, because ledger imaging/deploy is increment 5 (still TODO); ledger currently runs only as reactor tests. The absence is consistent, not a gap.
- The two `when { branch 'main' }` gates (Push images, Pin prod overlay) match the documented six-copies publish-on-main gate (STATE §4), and the comment at line 89–90 already flags them as copies to flip together.

Honest caveat recorded, not inflated into a bug: the header comment says the stages are "identical," but the Jenkinsfile is a deliberately simplified mirror (it omits kyverno/helm-lint/terraform/ansible/k6/promtool-unit-tests that the GHA workflow runs). That is a demonstration file for "many shops still run Jenkins," and "identical in shape" is the fair reading — so it stays a note, not a finding. When increment 5 adds ledger-service to the GHA image matrix, **both** matrices and both prod-overlay pin blocks must gain it together — that is the drift this walk was guarding against.

Walk 117 lesson: **two pipelines for one system are only as trustworthy as their most-divergent line; the matrix is the line that moves money (which image ships), so that is the one to diff first.** Finding them already in sync is the point — and the forward note (add ledger to both at inc 5) is what keeps them from drifting the moment the next service is deployable.

## Walk 118: the Ansible deploy health-gated the OLD version, then restarted into the new one unguarded (Nov 12, 2026)

The Ansible role (`infra/ansible/roles/shopflow`) is the "old-school: compose stack on one VM" path — CI only `ansible-lint`s and `--syntax-check`s it, so a *runtime ordering* bug is invisible to CI. I traced the actual execution order, because Ansible handlers do not run when notified — they run at the END of the play.

| Found | Why it mattered | Fix |
|---|---|---|
| Single play, roles `[docker, shopflow]`. On a code-update run: `Check out the repository` (git, new `repo_version`) → **notifies** `Restart shopflow` (deferred to play-end). `Build images and start the stack` uses `state: started` — a **no-op when the service is already running**, so it does NOT pick up the new code. `Wait for order-service readiness` then polls `:8081/health/readiness` — but the restart has not happened yet, so it validates the **OLD** version. The real restart into the new code runs **last, as the handler, with no readiness check after it.** | The health gate — the whole point of which is to fail a bad deploy — validates the wrong version, and the version actually being shipped is never gated. A new build that crashes on boot passes the play (green) because readiness already succeeded against the old container; the broken restart happens afterward and nothing checks it. Silent broken deploy. | Insert `ansible.builtin.meta: flush_handlers` immediately before the readiness task. It forces the notified `Restart shopflow` to execute THEN — restarting into the new code first — so the readiness gate below validates the version just deployed, and a failed new version trips the `retries/until` gate and fails the play loudly. Idempotent: a no-change run notifies nothing, so the flush is a no-op and readiness checks the running version as before. |

Walk 118 lesson: **in Ansible, "notify" is not "do it now" — it is "do it at the end," and every health check written between a notify and the play's end validates the pre-change state.** The tasks *read* in deploy order (checkout → start → wait), which is exactly what hides the bug: the handler that does the real work is lexically at the bottom of a different file and runs after everything you can see. Whenever a play both notifies a restart and then health-checks, the flush has to sit between them — otherwise the gate is theater. CI's syntax-check can't catch it because the file is valid; only reading the handler-execution model does.

## Walk 119: Helm chart deployment template — DB wiring verified clean (Nov 12, 2026)

Walk 108 found a Helm *values* drift (JWT_AUDIENCE). The chart *template* that renders the DB connection is the next place the same class of bug could hide — only `helm lint` (syntax) runs in CI, never a render-vs-source diff. The sharpest line is `DB_USERNAME: {{ .Values.db.name }}` — the chart sets the DB username to the database name, which is wrong unless that is the actual convention.

**Verified clean (diffed against the source of truth):**
- **Username == database name is the real convention**, so `DB_USERNAME: {{ .Values.db.name }}` is correct. `k8s/base/*/deployment.yaml` set `DB_USERNAME=orders/inventory/notifications/payments` matching each `DB_URL` db name, and `k8s/base/postgres/init-db.sh` does `CREATE USER orders ... DATABASE orders OWNER orders` (and the same for each) — the user, the database, and the owner are all the service's name. Helm's `db.name` is `orders` (order-service) / `payments` (payment-service), so it renders identical username+dbname. No drift.
- **The per-service secret key is overridden, not left at the default** — `values.yaml` defaults `db.secretKey: orders-db-password`, and `payment-service.yaml` overrides it to `payments-db-password` (order-service keeps the matching default). So `DB_PASSWORD` pulls each service's own key from the shared `shopflow-db` secret; no service reads another's password.
- The template is otherwise hardened and correct: the `{{ fail }}` guard forbidding `replicas` + `hpa.enabled` together (Walk 68), `readOnlyRootFilesystem: true` with a writable `/tmp` emptyDir for the JVM, `runAsNonRoot`/seccomp/`drop: [ALL]`, topology spread, a `preStop` drain sleep, and `automountServiceAccountToken: false`.

Walk 119 lesson: **a templated value that looks like a bug (`username = dbname`) is only a bug against the real convention — so the verification is always a diff to the source of truth (the base manifests and the DB bootstrap), never a judgement of the template in isolation.** Here the three places that had to agree — the chart, the Kustomize base, and `init-db.sh` — all encode the same "each service owns a database, a user, and a password named after it," so the chart is right. Confirming that agreement is the whole value of the walk; the template reads suspicious precisely because the convention is compact.

## Walk 120: ledger-service was unrunnable — built and tested, but wired into nothing (Nov 14, 2026)

Fintech increments 1–4b added `ledger-service` as a full Maven module (double-entry posting, idempotent saga consumer, reconciliation lifecycle — Walks 110/114/116) with ~9 test classes. But I had only ever verified its *code*. This walk asked the deployment question: can it actually **run** next to the other services? Grepping the runtime story said no, in five places at once.

| Found | Why it mattered | Fix |
|---|---|---|
| `ledger-service` is in none of the runtime wiring: **not in `docker-compose.yml`**, **no `ledger` DB/user in `init-db.sh`**, **not in the CI image matrix** (`.github/workflows/shopflow.yml` + `Jenkinsfile`), and **no `PostgresSchemaValidationTest`** — so its Flyway migrations (`V1__ledger.sql`, `V2__control_accounts.sql`) had only ever been validated against **H2**, never real Postgres. | A service that compiles and passes unit tests but is in no compose file, no image build, and no Postgres schema check is **not deployable** — it exists only in the reactor. The interview claim "I built a ledger service into my payments stack" collapses the moment someone runs `docker compose up` and ledger isn't there. And H2-only schema validation is exactly the gap that ships a `timestamptz`/`numeric` mismatch to production (the reason every *other* service has a PG smoke test). The module's own `LedgerServiceApplicationTests` javadoc literally said the real-Postgres check "is increment 5 (add ledger to the CI postgres-smoke job)" — a TODO left in a comment. | **Wire it into the runtime, mirroring payment-service exactly (no new Dockerfile — the shared root `Dockerfile` is `SERVICE`-parameterised):** (1) `init-db.sh` + compose `postgres` env gain the `ledger` DB/user/password; (2) a `ledger-service` compose block (own DB `ledger`, port **8085**, `<<: *service-defaults`/`*service-env`, readiness healthcheck); (3) `ledger-service` added to the CI image matrix (GHA line 227) and the Jenkinsfile build-matrix + push-loop; (4) `ledger` added to the CI postgres-smoke DB-creation loop; (5) a new `PostgresSchemaValidationTest` + `application-pg.yml` (exact mirror of notification's) so the migrations now validate on **real Postgres** in CI. `docker compose config` validates locally (green). |

Deliberately **not** done here (kept honest, deferred to Walk 121): ledger-service is still **not in `k8s/base`, the overlays, or the Helm values**, so it is buildable/pushable/runnable-in-compose but not yet deployed to the cluster. Per Walk 117's forward note, the moment ledger gains a Deployment in the prod overlay, **both** prod-overlay image-pin blocks (GHA line 358 + Jenkinsfile line 111) must gain it together — that pin is intentionally left untouched now, because pinning an image for a Deployment that does not exist would add a dangling `images:` entry. Splitting the increment this way keeps each commit a coherent, verifiable unit: "it can be built and run" now, "it is deployed to k8s" next.

Verification honesty: the Java (`PostgresSchemaValidationTest`, the javadoc edit) could not be compiled locally — this machine has only JDK 17, and the modules target 21 (`release version 21 not supported`). It is a line-for-line mirror of notification-service's proven test, and the full check runs in CI (the `shopflow` workflow on JDK 21 + the postgres-smoke job, which now creates the `ledger` DB and boots ledger against real Postgres). The compose/YAML changes **were** verified here (`docker compose config -q` passes).

Walk 120 lesson: **"the tests pass" and "it runs in the system" are different claims, and a learning repo quietly conflates them.** Every signal around ledger-service said *done* — nine test classes, a reconciliation state machine, teaching notes — and the one fact that mattered, that no compose file, image build, or Postgres schema check ever referenced it, was invisible until you went looking for the service name in the runtime wiring instead of the source tree. A module in the reactor is a library; a row in a compose file and an image in the matrix is a service. The TODO-in-a-javadoc (`is increment 5`) is the tell: when the code documents its own missing wiring, believe it and go wire it.

## Walk 121: ledger-service promoted to a first-class deployable — k8s, Helm, prod/AWS, Terraform (Nov 14, 2026)

Walk 120 made ledger-service runnable (compose) and built in CI. But it was still absent from the orchestration story: not in `k8s/base`, neither overlay, no Helm values, no NetworkPolicy, no prod/AWS wiring, and not in Terraform's per-service enumerations. "Runs in compose" is not "deployable like the other four services." This walk closes that — mirroring payment-service exactly, so ledger is wired identically everywhere.

| Found | Why it mattered | Fix |
|---|---|---|
| `ledger-service` was in none of the cluster/infra wiring: no `k8s/base/ledger-service/` manifests, not in the base kustomization, no NetworkPolicy ingress/egress (and missing from the postgres + kafka ingress allow-lists), no Helm values, no prod RDS/IRSA/MSK patches, no `application-aws.yml` + MSK-IAM dependency, and absent from Terraform's `ecr.tf` / `irsa.tf` / `rds.tf` per-service lists. | A Kafka consumer that posts to the books but has no Deployment, no NetworkPolicy (default-deny would block its DB + Kafka traffic the moment policies are enforced), and no prod identity (IRSA role, RDS database, secret key) cannot actually run alongside the stack it claims to be part of. In prod specifically, a half-wired ledger would point `DB_URL` at the in-cluster Postgres that the prod overlay *deletes* — green manifests, dead service. And Terraform leaving ledger out of ECR/IRSA/RDS means no repo to push to, no IAM to authenticate to MSK, and no database to connect to. | **Full promotion, every surface mirrored on payment-service:** base `ledger-service/` (Deployment 8085, Service, HPA, PDB, kustomization) with env order identical to payment so the prod JSON6902 index-patches line up; base kustomization + postgres statefulset `LEDGER_DB_PASSWORD`; `ledger-service-ingress`/`-egress` NetworkPolicies + ledger added to the postgres & kafka ingress allow-lists; dev overlay (image `:dev` + `ledger-db-password` secret literal); prod overlay (image pin, DB_URL→RDS patch, `ledger-service` SA + `SPRING_PROFILES_ACTIVE=aws`, egress to VPC 5432/9092/9098 + 443 for STS, ExternalSecret `ledger-db-password`, ServiceAccount); Helm `values/ledger-service.yaml`; `application-aws.yml` + the `aws-msk-iam-auth` dependency; both prod-overlay image-pin blocks (GHA + Jenkinsfile) per Walk 117's forward note; Prometheus static target `ledger-service:8085`; Terraform `ecr.tf`/`irsa.tf` (SA + `ledger-service` consumer group ARN)/`rds.tf` (password + secret JSON + comment). |

Capacity re-check (the kind of thing a 5th service quietly breaks — Walk 65): all five services share one Postgres. Worst case = services × HPA-max × pool. Base: 5 × 6 × 5 = 150 < 200 (`max_connections`). Prod: 5 × 10 × 5 = 250 < RDS 300. Still inside the budget — but it is now 250/300, so a sixth service, or raising prod HPA-max past 12, would need a bigger RDS instance or PgBouncer. Recorded so the next person sees the headroom shrinking.

Verification honesty — this walk touches the layers this machine cannot run:
- **Verified locally:** every touched YAML parses (`yaml.safe_load_all`), and the JSON6902 patch indices were checked against ledger's base env array by hand (env[0]=DB_POOL_SIZE, env[1]=DB_URL — identical to payment, so `replace /env/1`=DB_URL and `add /env/0`=RDS_ENDPOINT are correct). `docker compose config` was green in Walk 120.
- **CI-gated (could NOT run here — no kustomize/kubeconform/helm/terraform binaries, and the Docker daemon is down so the dockerised versions the CI uses were unavailable):** `kustomize build` of both overlays + kubeconform, kyverno/gatekeeper against prod, `helm lint`/`template` (ledger values now in the CI loop), `terraform fmt`/`validate`, and the Java build (the new `aws-msk-iam-auth` dep + `application-aws.yml`). These ran green for payment-service, which every ledger change mirrors, so the expectation is green — but the push is the real test, and a red leg gets fixed before this is called done.
- **Genuinely external (same assumption as the other four services):** the RDS `ledger` database/user is created by the one-off job that runs the same SQL as `init-db.sh` (which now creates it), and AWS Secrets Manager's `shopflow/prod/db` JSON gains a `ledger` key (Terraform's `aws_secretsmanager_secret_version.db` now writes it).

Walk 121 lesson: **a service is "deployed" only when every per-service list in the repo contains its name — and those lists are scattered across five languages (kustomize YAML, NetworkPolicy, Helm values, Groovy, HCL).** The way to add one without missing a surface is not to invent it but to grep for an existing peer (`payment-service`) everywhere and mirror each hit; the places payment appears are exactly the places ledger was missing. The connection-budget recheck is the non-mechanical part: mirroring adds the service, but only arithmetic tells you the shared Postgres still fits — and at 250/300 it now barely does.

## Walk 122: the multi-burn-rate SLO was missing its slowest tier — chronic budget drain was invisible (Nov 14, 2026)

`slo-rules.yml`'s own header documents a **three-tier** multi-window multi-burn-rate design (Google SRE ch.5): 14.4×/1h → page, 6×/6h → page, **1×/3d → ticket**. But the file implemented only the two page tiers. The 1×/3d ticket tier was described and not built — a doc-vs-implementation mismatch in the one place it matters most.

| Found | Why it mattered | Fix |
|---|---|---|
| Only `CheckoutSLOBurnRateFast` (1h/14.4×, page) and `CheckoutSLOBurnRateSlow` (6h/6×, page) existed. No `rate3d` recording rule, no 1×/3d ticket alert — though the header lists it as part of the design. | The two page tiers only fire above **3%** error (6×0.005) and **7.2%** (14.4×0.005). A **chronic** error ratio *between the 0.5% budget and 3%* — say a steady 1-2% from one flaky dependency or a partial outage hitting a few % of traffic — trips **neither page**, yet it burns the 30-day budget at 2-4× and exhausts it in 1-2 weeks. That is exactly the failure mode the slowest tier exists to catch (alert *before* the outage, on the slow bleed), and it was the one tier missing. Promtool never caught the gap because you cannot test an alert that does not exist. | Add the tier, completing the design: (1) recording rule `sli:checkout_error_ratio:rate3d` (same SLI numerator/denominator, `[3d]` window); (2) alert `CheckoutSLOBurnRateTicket` — `rate3d > 0.005 AND rate6h > 0.005`, `for: 1h`, **severity: ticket** (not page), short-window partner 6h = 3d/12; (3) two promtool tests — a sustained 1% drain fires the ticket **and** trips neither page tier, and an in-budget 0.4% stays silent; (4) runbook updated with the Ticket tier (chronic-drain triage during working hours) + the README severity column now `page / ticket`. |

Verification honesty: the three monitoring YAML files parse locally; the promtool unit test was reasoned through by hand (ratio = 1/100 = 0.01 > 0.005 for both windows at `eval_time: 73h`, so the `and` holds and `for: 1h` is long satisfied; the 0.4% case gives 0.004 < 0.005 → silent) but **could not be run here** — no local promtool and the Docker daemon is down, so CI's promtool-unit-tests job (prom/prometheus) is the gate. The exact-string `exp_annotations.summary` was copied verbatim from the alert to avoid the classic promtool mismatch.

Walk 122 lesson: **a comment that describes a design is a claim, and the alert that is only in the comment is the one whose absence no test can detect.** The two page tiers looked complete — they cover the dramatic failures everyone pictures — but SLOs exist precisely to catch the *undramatic* drain that never pages, and that is the tier someone stopped before building. Reading the file's own stated design against what it implements is the whole technique here; the gap was written down, waiting, in line 5 of its own header.

## Walk 123: I added the ledger everywhere EXCEPT the one place that protects it — the nightly backup (Nov 14, 2026)

Immediately after Walks 120–121 wired `ledger-service` into every deploy/infra surface, I swept the postgres backup path (RPO/RTO). The nightly `pg_dump` CronJob loops `for db in orders inventory notifications payments` — and I had just added a fifth database, `ledger`, to compose, init-db, k8s, prod RDS and Terraform, but **not to this loop**.

| Found | Why it mattered | Fix |
|---|---|---|
| `k8s/base/postgres/backup-cronjob.yaml` dumps four databases; `ledger` (added in Walks 120–121) is not in the loop. Its file header even claims "logical backup of **every** database." | The ledger is the **book of record** — the immutable double-entry journal that says where every rupee moved. Of all five databases it is the *most* backup-critical, and it was the *only* one with no nightly dump. A dev-cluster Postgres loss would take the entire financial history with it, unrecoverable, while the four operational DBs restored fine — the worst possible asymmetry. (Prod is safe: RDS PITR covers all DBs and the prod overlay deletes this CronJob; the gap is the dev/in-cluster path.) | Add `ledger` to the dump loop (now `orders inventory notifications payments ledger`), making the header's "every database" true again. Restore runbook updated: the cronjob dumps all five, and `ledger` is called out as restore-first in a full recovery. No PVC change (2Gi holds five small logical dumps × 7 days); the `postgres-backup-egress` policy + `postgres-ingress` allow-list already permit the dump (same instance, 5432). |

Walk 123 lesson: **the "grep every per-service list and mirror the peer" discipline from Walk 121 had one more list than I grepped — and it was the backup.** I checked compose, init-db, kustomize, overlays, Helm, NetworkPolicies, CI, Terraform — the *deploy* surfaces — and missed the one *data-protection* surface, because it loops over database names inline in a shell script rather than appearing as a `ledger-service` token the way the others did. The lists that protect data (backups, retention, DR) are the ones whose omissions stay invisible until the day they are catastrophic, so they deserve the *first* grep when adding a stateful component, not the last. A service you added but did not back up is a liability you added, not a feature.

---

> **Merge note (Nov 19, 2026):** Walks 124-130 below come from a parallel CLI self-walk line (built comprehension 25-31 + drills, originally numbered Walks 36-42 against an older base) merged into this 123-walk log. Drill numbers were rebased to D17-D21 (origin keeps D16 = phantom-stock).

## Walk 124: audit the newest fast-built docs + make them discoverable (Nov 4, 2026)

Scope: self-improve pass over the same-day additions — `ARCHITECTURE.md`, `RAPID-REVISION.md`, and comprehension **21–24** (External Secrets, Cognito, MSK, NetworkPolicies), all written fast and grounded-while-building. Verify, then improve.

Verified correct (no change): `RAPID-REVISION.md`'s dense facts table matches source exactly — DB pool **5/pod**, `max_connections` 200, Kafka 3/6, mem 512/384, rate 50/s, breaker **50%/10/10s**, retry **3×/200ms**, cache TTL 60s, HPA **2–6/70%/300s**, k6 3/300. Topics 21–24's config claims match the manifests they cite — ESO `refreshInterval 1h` + IRSA read-one-secret-ARN (`external-secret.yaml`/`irsa.tf`), Cognito `generate_secret=false` + access **15m**/refresh **30d** + `cognito:groups` (`cognito.tf`), MSK **RF3/minISR2/6-part/auto-create-false** + producer `acks=all` (`msk.tf`/`application.yml`), NetworkPolicy `default-deny-ingress` + per-service allows + CNI-enforced (`network-policies.yaml`).

| Found | Why it mattered | Fix |
|---|---|---|
| **The summary docs stopped at topic 20.** `RAPID-REVISION.md`'s per-topic table and `ARCHITECTURE.md`'s prod section didn't list the newer topics 21–24, so a reader revising from the one-pager would miss External-Secrets/Cognito/MSK/NetworkPolicies entirely | A rapid-revision sheet that omits a quarter of the security/prod topics is a silent gap exactly where it's used last-minute | Added rows 21–24 to the RAPID table and linked bullets (secrets/auth/kafka/network) into the ARCHITECTURE prod section. 24-topic link check clean. |

Walk 36 lesson: **a summary doc goes stale the moment you add a topic it doesn't list.** When the content grows, sweep the aggregators (rapid-revision, architecture, index tables) — the same "the thing that enumerates the series must be updated with the series" rule as the D07 indexing miss (Walk 24).

### Honest status (Walks 22–36)
- Docs/review only; **not executed** (no Docker/JDK). Comprehension **01–24**; debugging **D01–D15** (each with Reproduce/test); + `ARCHITECTURE.md`, `RAPID-REVISION.md`. All claims verified against source; links clean (0 broken across all docs). Walks 22–35 + drills pushed; the newest batch (ARCHITECTURE/RAPID/21–24 + this record) committed **locally** (push pending Abhishek's word).

## Walk 125: capstone sync + topic 26 (scaling-100x) — the throughput capstone (Nov 4, 2026)

Scope: self-decided. After building topic 25 (correctness capstone), the natural pair was missing — **correctness ≠ throughput**. A Google-architect comprehension round asks *both* "is it correct?" and "where does it break at scale?". Topic 25 answered the first; nothing answered the second. So: (a) finish wiring 25 into the aggregators, (b) build 26 as the scaling capstone, grounded in the repo's **real** limits.

Sync first (25 wiring that was pending):
- Added a **Capstone reverse-link** from the 7 component topics (01/02/03/04/05/11/23 comprehension.md) up to 25, so a reader on any piece finds the synthesis.
- Added **topic 25 row** to `RAPID-REVISION.md` (its per-topic table had stopped at 24).
- Re-verified 25's citations against source (clean): `Order.java:58 @Version`, `ProductRepository` atomic `UPDATE ... WHERE quantity >= :qty`, `OrderService` `TransactionTemplate` (order+outbox one txn), `OrderConfirmedListener` refund `filter(status==CAPTURED)` + stays-CAPTURED-on-decline.

Built **topic 26 — Scaling 100x: where it breaks first** (`comprehension.md` + `notes.md`). Grounded, with each ceiling file-cited:
- **DB connections** — `DB_POOL_SIZE: 5`/pod (`k8s/base/order-service/deployment.yaml`) × pods vs `max_connections`; 60 pods = 300 conn → payment also starved, CPU idle (DB-wait). Fix = PgBouncer + read replicas (component, not more pods).
- **Hot-row lock** — `ProductRepository.decrementStock` one row lock serializes a single-SKU flash sale; pods don't help. Fix = waiting-room + Redis admission-gate, **Postgres still final** (topic 05 rule intact; eventual consistency enters at the Redis↔PG gate).
- **Per-pod limiter** — `limit-for-period: 50`/pod → cluster cap = 50×replicas, drifts with HPA (2–6). Global SLA → shared limiter.
- **Relay** — `OutboxRelay` `BATCH_SIZE=100`, `fixedDelay 1s`, **SKIP LOCKED** = the multi-pod scale-out seam; knob→pods→Debezium CDC. Verified exact values in `shopflow-outbox/OutboxRelay.java`.
- Plus: Kafka `num.partitions=6` caps consumer parallelism; `ProductController` `@Cacheable` has **no `sync=true`** → stampede (D10/D12).
- **Honesty discipline:** every "fix" is explicitly marked **architect-proposal, not yet in the repo** — the comprehension's header, the notes' alternate table, and the interview line all say "aaj X / 100x pe Y (not built)". Matches CLAUDE.md "notes honest, don't exaggerate."

Indexed 26 everywhere: comprehension `README.md` (row + status "25 correctness capstone + 26 scaling capstone"), `RAPID-REVISION.md` (row 26), `INDEX.md`, `STATE.md` §1. Topic-26 link check clean (0 broken).

Walk 37 lesson: **a correctness capstone needs a throughput capstone beside it** — "is it right?" and "where does it break?" are the two halves of an architect round, and answering only one looks like you don't know the other exists. The strongest signal in 26 isn't any single fix — it's the framing "**3 of 4 ceilings don't move when you add pods**," which forces naming the bottleneck by number instead of reaching for "scale horizontally."

### Honest status (Walks 22–37)
- Docs/review only; **not executed** (no Docker/JDK). Comprehension **01–26** (25 = correctness capstone, 26 = scaling capstone); debugging **D01–D15**; + `ARCHITECTURE.md`, `RAPID-REVISION.md`. All new claims verified against source; links clean. Committed **locally** (push pending Abhishek's word).

## Walk 126: debugging twin for topic 26 — D17 (connection exhaustion) (Nov 4, 2026)

Scope: self-decided. Topic 26 (scaling) teaches the *mechanism*; the "real-time debugging" half of the goal needs a **live symptom** to diagnose. The debugging README itself had listed "Postgres connection-pool exhaustion" as a planned drill — built it.

**D17 — "You scaled pods to fix load, now payment-service throws connection errors."** Operator bumps order-service HPA 6→60; at 50x, order-service 500s **and** untouched payment-service logs `too many clients already`, orders stuck CONFIRMED, yet pods sit at **30% CPU**. Root cause: 60 pods × `DB_POOL_SIZE 5` = 300 conns past the **shared Postgres `max_connections`** → cross-service starvation. Deliberately distinct from **D03** (D03 = organic surge saturates *one* service's pool → slow-not-broken; D17 = operator action → *shared* instance ceiling → refused *across* services, CPU idle). Fix: scale back now; PgBouncer (txn-pooling) + read replicas (decouple pods from conns) = component, not a knob. Includes a laptop Reproduce block (`max_connections=20` + `pg_stat_activity`). Fix-path marked architect-proposal (not in repo).

Indexed: debugging `README.md` (row D17 + status D01–D17), comprehension `README.md` pairing (26↔D17), `RAPID-REVISION.md` symptom table (D17 row), `STATE.md` + `INDEX.md` (D01–D17). Link check clean.

Walk 38 lesson: **every architect-level mechanism topic earns a debugging twin** — "know how it scales" (comp 26) and "recognize it failing at 2am" (D17) are different skills, and the strongest drill is the one where the *operator's own fix* (add pods) is the cause. Pattern reinforced: a service you didn't touch failing → hunt the **shared resource**, and CPU is a liar when the limit is a connection/lock.

## Walk 127: observability capstone (27) + concurrency-control (28) (Nov 4, 2026)

**Topic 27 — observability SLI/incident-model** (3rd architect capstone; trilogy 25 correctness / 26 scale / 27 observability). The checkout SLI is availability+latency in one number: `bad = 5xx + (2xx − 2xx@le=1.0)` over `2xx+5xx` (4xx excluded), multi-window multi-burn (1h+5m > 14.4×0.005 → page). Verified against `monitoring/{recording-rules,slo-rules,alert-rules,tests}.yml` — `alerts_test.yml` case 7 (slow 429s, NO 5xx → **no page**) directly proves the 4xx-excluded claim; case 5/6 prove the fast-burn/latency thresholds. Adds metric→trace→log incident-reasoning + monitor-the-monitor (le=1.0 bucket must exist, the topic-06 bug).

**Topic 28 — concurrency control (locks/no-locks, DB vs JPA)** — built on Abhishek's explicit ask ("millions of requests, different APIs, locks/no-locks, DB level vs JPA level, how they interact per case"). Anchored on ShopFlow's **three real** mechanisms (verified in source):
- **No-lock atomic conditional UPDATE** — `inventory/ProductRepository.decrementStock` (`@Modifying`, `where quantity>=:qty`, rows-affected signal, `clearAutomatically/flushAutomatically`).
- **Optimistic `@Version`** — `Order.java:58`; Hibernate `UPDATE ... WHERE version=?`; loser → `OptimisticLockException` → 409 (`GlobalExceptionHandler`).
- **Pessimistic `FOR UPDATE SKIP LOCKED`** — `shopflow-outbox/OutboxRepository.findUnpublished` (`@Lock(PESSIMISTIC_WRITE)` + `jakarta.persistence.lock.timeout=-2`).
Core teaching: a **JPA↔DB translation table** (annotation → actual SQL → lock → fail mode), a **contention-profile decision tree** (rare→optimistic/retry-storm, hot-row-short→pessimistic/convoy-deadlock, 1-col→atomic), **isolation levels** (READ COMMITTED default → 2-statement lost-update; SERIALIZABLE/SSI for write-skew; MVCC snapshot for big reads not `FOR UPDATE`), and a **per-API case table**. `[NEW]` cases (wallet debit, transfer deadlock + lock-ordering, reporting isolation) explicitly marked reasoned-not-in-repo. The E-question ties back to D17/topic-04: **holding a lock across a remote call = pool-starvation outage** (data correct, resource wrong).

Indexed 27+28 everywhere (comprehension README trilogy+28 row, RAPID-REVISION rows 27/28, INDEX 01..28, STATE). Pairings 27↔D03/D05. Link checks clean.

Walk 39 lesson: topic 28 is the one where **ShopFlow already demonstrates all three lock families** — so it teaches by pointing at real code (`@Version` / atomic `UPDATE` / `FOR UPDATE SKIP LOCKED`) and only *reasons* the gaps (wallet/transfer/SERIALIZABLE). The honesty discipline matters most here: the three are real, the `[NEW]` four are labelled — exactly the "in my project X does Y" vs "I'd design Z" split an interview rewards.

### Honest status (Walks 22–39)
- Docs/review only; **not executed** (no Docker/JDK). Comprehension **01–28** (25/26/27 capstone trilogy, 28 concurrency); debugging **D01–D17**; + `ARCHITECTURE.md`, `RAPID-REVISION.md`. All new claims source-verified; links clean. Committed **locally**, push pending Abhishek's word.

## Walk 128: D18 — the concurrency debugging twin (Nov 4, 2026)

Topic 28 teaches the three lock families; D18 is its **live** twin (as D17 is to 26). **D18 — "after a 'make it safe' change, the flash sale throws a storm of 409s":** someone replaces the atomic stock `UPDATE` with load-modify-save guarded by `@Version`; under 300-buyers/3-units the hot row sees a flood of `OptimisticLockingFailureException` — **correct data, collapsed throughput** (O(crowd) read-compute-fail-retry per sold unit, high DB CPU, low goodput). Distinct from D06 (that = *oversold* from too-little control; D18 = *thrash* from the **wrong** control). Fix: restore the atomic conditional `UPDATE` (check inside the write, µs row lock, rows-affected-0 = clean sold-out, no exception). Teaches topic 28's thesis live: **the contention profile, not the table, picks the concurrency control** — and `@Version` (rare admin edit) + atomic `UPDATE` (hot reserve) can coexist on one row.

Indexed: debugging README (row D18 + status D01–D18 + pairing note), comprehension README (28↔D18/D06), RAPID-REVISION symptom table, INDEX (D01..D18), STATE (D01–D18). Reproduce block uses the real 20-parallel-reserve burst (3×201/17×409, zero optimistic-lock errors on the shipped design). Links clean.

Walk 40 lesson: the most memorable concurrency drill is the one where a **plausible "hardening" PR de-scales the system** — "correct but thrashing" is a distinct signal from "wrong data," and recognizing a flood of optimistic-lock failures on one hot row as *wrong-tool-for-contention* is the skill. Pairs the whole 28 theory to a 2am symptom.

## Walk 129: silent-data-bug + replication/topology cluster (29, 30, D19, D20) (Nov 4, 2026)

Scope: Abhishek's ask — (a) prod scenarios where data silently goes wrong / can't be debugged even in prod (JPA/index/lock), (b) replication strategies at DB level, multi-microservice DB updates, multi-instance same-DB/diff-DB issues. Built two topics + two drills, grounded in what ShopFlow does **right** (so the trap is "if you didn't").

Source audit first (honest grounding):
- Enums all `@Enumerated(EnumType.STRING)` (Order/Payment/Reservation) → ORDINAL-bomb is a `[TRAP]`, not present.
- **No `@DynamicUpdate` anywhere** → Hibernate full-row UPDATE; `Order` relies on `@Version`. Real latent lesson.
- `OrderService.saveWithEvent` uses `TransactionTemplate` *on purpose* with a "bypasses the proxy" comment → self-invocation trap is one ShopFlow consciously dodged.
- Indexes are thoughtful: `idx_orders_customer_created (customer_id, created_at desc)`, `idx_orders_status_updated`, `idx_orders_created_at`, `idx_outbox_pending (published_at, created_at)` (comment notes a partial index would be better but H2 can't parse it).
- Topology: dev = 4 logical DBs (orders/payments/inventory/notifications) on one Postgres; prod = RDS Multi-AZ + PITR (`ARCHITECTURE.md`); HLD §5 = read-replicas/multi-region as scale steps.

**Topic 29 — silent wrong-updates & prod Heisenbugs:** 5 no-exception bugs — full-row overwrite (lost update w/o `@Version`), enum ORDINAL bomb, index cliff, `@Transactional` self-invocation + `readOnly=true` no-flush, stale read-your-writes. Central skill = **detection-first** (primary re-read splits lost-write vs stale-read; `EXPLAIN` for the cliff; node-tagged traces).

**Topic 30 — replication / DB-per-service / multi-instance:** data boundary = failure mode. DB-per-service → no cross-service txn/JOIN → outbox/saga (the data-side *why* of 01/25); many-pods-one-DB → concurrency at DB + connection ceiling (28/26); replication strategies — **sync standby (Multi-AZ, HA/zero-loss, not for reads)** vs **async replica (read-scale, lag→read-your-writes)** vs **logical/CDC (Debezium)** vs **multi-primary (conflict/split-brain)**; sync-vs-async = the Kafka minISR dial (23) / CAP (25). Match mode to data (payments sync, counter async); idempotency = replay-safe, not conflict-resolution.

**D19 — stale read-your-writes** (replica lag): "placed order, list empty, ~1-3%, staging clean, no error" → async replica behind; fix = primary-pin / LSN-wait, not a sleep. The archetypal undiagnosable-in-prod Heisenbug (needs replica + sub-second race, which single-node staging structurally can't show). **D20 — index cliff**: 2ms staging / 4s prod / same SQL → Seq Scan from missing-or-defeated index; `EXPLAIN (ANALYZE, BUFFERS)` is the one command; index-present-but-unused traps (implicit cast, function, composite leading column, stale stats, low selectivity).

Indexed 29/30 + D19/D20 everywhere (comprehension README rows+pairings, debugging README rows+status D01–D20, RAPID-REVISION §1 rows + §2 symptom rows, INDEX 01..30/D01..D20, STATE). All link checks clean.

Walk 41 lesson: the "tagde" prod bugs are the **no-exception** ones, and teaching them demands pairing a *mechanism* topic with a *detection* drill — the fix is often one line, but the skill is **how you'd even see it** (primary re-read, EXPLAIN, node-tagged traces, lag gauges). Honesty mattered doubly here: ShopFlow's data layer is well-built, so most bugs are `[TRAP]`/`[NEW]` "if you didn't" — clearly labelled against the three it genuinely guards (`@Version`, `STRING`, `TransactionTemplate`, real indexes).

### Honest status (Walks 22–41)
- Docs/review only; **not executed** (no Docker/JDK). Comprehension **01–30** (25/26/27 capstone trilogy; 28 concurrency; 29 silent-data; 30 replication/topology); debugging **D01–D20**; + `ARCHITECTURE.md`, `RAPID-REVISION.md`. All new claims source-verified; links clean. Committed **locally**, push pending Abhishek's word.

## Walk 130: two-row deadlock drill (D21) + JPA-at-scale (31) (Nov 4, 2026)

Self-walk continuation of the data/concurrency thread. Source audit first:
- **No entity relationships** anywhere (`grep @OneToMany/@ManyToOne` = none) — `Order` is flat (`sku`/`quantity` columns) → **N+1 is structurally absent** (a design choice, not luck).
- **`open-in-view: false`** in all four services (`application.yml`, comment "no lazy loading in the web layer") → OSIV anti-pattern deliberately off.
- List pagination is **OFFSET `Page`**: `OrderController` `PageRequest.of(page, size, Sort DESC createdAt)` + `OrderRepository.findByCustomerId(... Pageable)` → the deep-page cliff the HLD §5 already flags for 50M orders (keyset is the fix).
- `ProductController.findAll()` unbounded (fine for small catalog, trap if it grows).

**D21 — two-row deadlock:** random `deadlock detected` only under load, unreproducible single-threaded. Mirror-image transactions (A→B vs B→A) lock two rows in **opposite order** → cycle; Postgres aborts one. Primary fix = **consistent global lock order** (min id first, cycle impossible); secondary = **retry on deadlock**; anti-fix = a table/global lock (removes deadlock, creates a serialization convoy). Reproduce block uses two psql sessions on `product` rows. `[NEW]` transfer scenario (ShopFlow has none) — lock-ordering lesson applies to any multi-row write.

**Topic 31 — JPA/Hibernate at scale:** the ORM traps that bite only in prod — **OSIV** (ShopFlow off; links to D17 pool), **N+1** (flat entities → none; `[TRAP]` if you add a lazy collection), **OFFSET-vs-keyset** (real current limitation; OFFSET scans+discards + `count(*)`, keyset seeks via `idx_orders_customer_created`), **unbounded `findAll`** (whale-customer OOM via data skew), **first-level cache in big loops** (relay is bounded-100 + `clear/flush`). Thesis: **see the generated SQL** — Java reads innocent while SQL does O(n); N+1's signature is "query-count ∝ rows."

Indexed 31 + D21 everywhere (comprehension README row+pairings, debugging README row+status D01–D21, RAPID-REVISION §1 row 31 + §2 D21, INDEX 01..31/D01..D21, STATE). Fixed a botched sed on STATE's topic-30 description (restored + appended 31). Link checks clean.

Walk 42 lesson: ShopFlow's data layer is a *positive* teaching asset — OSIV-off, flat entities, bounded relay are the "done right" baseline, and the one genuine limitation (OFFSET pagination) is stated honestly against the HLD's own keyset recommendation. Deadlocks and N+1 are the two canonical "load-only, unreproducible, no-corruption" prod bugs — both diagnosed by their *shape* (timing-dependence; query-count ∝ rows), not by an error message.

### Honest status (Walks 22–42)
- Docs/review only; **not executed** (no Docker/JDK). Comprehension **01–31** (25/26/27 capstones; 28 concurrency; 29 silent-data; 30 replication; 31 JPA-scale); debugging **D01–D21**; + `ARCHITECTURE.md`, `RAPID-REVISION.md`. All new claims source-verified; links clean. Committed **locally**, push pending Abhishek's word.

## Walk 131: topic 32 (distributed locks/fencing) + D22, on the merged shopflow-lock module (Nov 19, 2026)

After pulling origin (parallel session had added a whole ledger-service + modules: shopflow-lock, -id, -sketch, -balance, -ratelimit, -cache, -merkle, -skiplist, -stream, -resilience), built a comprehension topic on the **real** `shopflow-lock` code — continuing the concurrency thread (28 = DB locks → 32 = cross-node locks).

**Topic 32 — distributed locks: TTL, ownership & the fence token.** Grounded in `DistributedLock.java` (tryAcquire/extend/release, jittered backoff), `LockToken.java` (token + `fenceToken`, with the Kleppmann comment), `LockStore.java` (atomic acquire/release/extend; InMemory + Redis+Lua), `RedLock.java` (majority quorum `N/2+1` across N independent stores, release-minority, honest Kleppmann-vs-antirez caveat). Core teaching: a lock alone is never safe — **TTL** handles crash, **ownership token** handles wrong-release, but only a **fence token checked at the resource** handles a **stalled** holder (GC pause > TTL → two holders); and for money, **idempotency > lock** (lock-independent no-op). Efficiency-vs-correctness locking distinction throughout.

**D22 — the job that ran twice despite the lock:** the GC-pause double-holder, live — per-node logs look fine, rare, correlates with GC; fix = fence the resource (pass `LockToken.fenceToken()`) or make the op idempotent; a bigger TTL is NOT a fix (hides the race + slows crash recovery).

Indexed 32 + D22 everywhere (comprehension README row+pairing 32↔D22, RAPID §1 row 32 + §2 D22, INDEX 01..32 / D01..D22, STATE). Links clean.

Walk 131 lesson: the merge turned my planned *hypothetical* distributed-lock topic into one grounded in **real, well-commented code** — the `LockToken.fenceToken` Javadoc literally states the drill. Build comprehension topics on the new modules (lock/id/sketch/balance/ratelimit) the other session shipped, rather than inventing — that's the honesty rule paying off at scale.

### Honest status
- Docs/review only; **not executed** (no Docker/JDK). Comprehension **01–32**, debugging **D01–D22**. Post-merge with origin (its 1–123 walks + my 124–131). All new claims grounded in real `shopflow-lock`; links clean. Committed **locally**, push pending Abhishek's word.

## Walk 132: topic 33 (distributed ID generation) on real shopflow-id (Nov 19, 2026)

Continuing to build comprehension topics on the merged modules. **Topic 33 — distributed unique IDs**, grounded in `shopflow-id`: `SnowflakeIdGenerator` (41ms+10node+12seq layout, 4096/ms/node, ~69y epoch, clock-backwards **refusal**, seq-exhaust spin), `UlidGenerator` (48ms+80rand Crockford base32, lexicographically sortable, **same-ms monotonic via suffix increment**), `Uuidv7Generator` (RFC 9562 standard UUID, time-ordered), `SegmentIdGenerator`+`SegmentAllocator` (Hi/Lo: one atomic `UPDATE..RETURNING` per block, dense, not time-sortable, restart gaps OK). Central teaching that ties into topic 31/29: **the id's *shape* affects the DB index** — a random UUIDv4 PK scatters inserts across the B-tree (page splits, cache misses, degrades at scale/over weeks), a time-ordered id keeps inserts at the hot tail. Node-id assignment hazard for Snowflake (lease vs stable ordinal). Honest grounding: ShopFlow's `orders` PK is actually DB identity + UUID `order_ref`; the module is the toolkit for coordination-free time-sortable ids.

Indexed 33 (comp README row+status, RAPID §1 row 33, INDEX 01..33, STATE). No drill pairing (pure library). Links clean.

Walk 132 lesson: id generation is a top HLD interview topic and the merge handed over real, idiomatic implementations with the exact hazards (clock-backwards, same-ms ordering, node-id reuse) — so the topic teaches from code, not a blog. The strongest through-line is the non-obvious "uniqueness isn't the key's job, *locality* is" — linking id choice straight to the index-cliff of topic 31.

### Honest status
- Docs/review only; **not executed** (no Docker/JDK). Comprehension **01–33**, debugging **D01–D22**. Post-merge. Grounded in real `shopflow-id`/`shopflow-lock`. Links clean. Committed **locally**, push pending Abhishek's word.

## Walk 133: topic 34 (rate limiting) on real shopflow-ratelimit (Nov 19, 2026)

**Topic 34 — rate limiting: five algorithms, local vs distributed, fail-open.** Grounded in `shopflow-ratelimit`: `RateLimitAlgorithm` (fixed/sliding-log/sliding-counter/token/leaky with trade-off comments), the five `local/*Limiter.java` (atomic via `ConcurrentHashMap.compute`/`synchronized`), `redis/RedisRateLimiter.java` (one Lua script per algorithm, atomic, `[allowed,remaining,retryAfterMs]`, PEXPIRE reap), and `FailOpenRateLimiter.java` (fail-open vs fail-closed + `ratelimit.backend.errors`). This **closes the loop topic 26 opened** — the per-pod `@RateLimiter 50/s` drifts with replicas; the Redis backend is the global shared-counter fix. Three-decision framing (algorithm / backend / limiter-down), token-vs-leaky (burst vs smooth), fixed-window boundary burst, sliding-counter O(1) estimate, lazy refill, and fail-open sharing the topic-12 cache idea.

Indexed 34 (comp README row+status, RAPID §1 row 34, INDEX 01..34, STATE). Links clean.

Walk 133 lesson: the merged `shopflow-ratelimit` turns topic 26's hand-wave ("you'd want a shared/distributed limiter") into a concrete, five-algorithm, two-backend module — so topic 34 answers the exact open question an interviewer would ask after topic 26. Building on the real modules keeps the whole series honest and interconnected (26→34, 12→34 fail-open, 32→34 Lua-atomic).

### Honest status
- Docs/review only; **not executed** (no Docker/JDK). Comprehension **01–34**, debugging **D01–D22**. Post-merge; 32–34 grounded in real `shopflow-lock`/`-id`/`-ratelimit`. Links clean. Committed **locally**, push pending Abhishek's word.

## Walk 134: topic 35 (Bloom & Count-Min) on real shopflow-sketch (Nov 19, 2026)

**Topic 35 — probabilistic structures: Bloom & Count-Min.** Grounded in `shopflow-sketch`: `BloomFilter` (k bits/key, no false negatives, sizing `m=-n·ln p/(ln2)²` / `k=(m/n)·ln2`), `CountingBloomFilter` (counters not bits → deletable, remove-what-you-added caveat), `CountMinSketch` (depth×width, add per row, estimate = min across rows → never underestimates; `w=⌈e/ε⌉`, `d=⌈ln(1/δ)⌉`). Central teaching: **error-direction is the design** — Bloom never false-negatives (so trust only its "absent" → safe skip-gate, the cache-penetration defence of topic 12 and a pre-dedupe gate for 03/25), Count-Min never underestimates (so trust its "at least" → safe heavy-hitter/abuse detector feeding topic 34's limiter). E-question nails the classic misuse: a Bloom as the payment-dedupe source of truth silently drops legit payments on a false positive.

Indexed 35 (comp README row+status, RAPID §1 row 35, INDEX 01..35, STATE). Links clean.

Walk 134 lesson: these structures are only as safe as the *direction* of their error, and the interview signal is "which answer may I trust" (Bloom's no, Count-Min's at-least) — never the structure as a source of truth. The merge's clean implementations (sizing formulas + guarantees in the Javadoc) make the topic teach from first principles.

### Honest status
- Docs/review only; **not executed** (no Docker/JDK). Comprehension **01–35**, debugging **D01–D22**. Post-merge; 32–35 grounded in real `shopflow-lock`/`-id`/`-ratelimit`/`-sketch`. Links clean. Committed **locally**, push pending Abhishek's word.

## Walk 135: topic 36 (consistent hashing + load balancing) on real shopflow-balance (Nov 19, 2026)

**Topic 36 — distributing data & load.** Grounded in `shopflow-balance`: `HashRing` (consistent hashing, next-clockwise, ~1/N movement, **virtual nodes ~150** for even balance + spread), `RendezvousHash` (HRW — minimal movement without a ring, O(nodes) lookup), and the four balancers `lb/{RoundRobin,WeightedRoundRobin(smooth nginx),LeastConnections(global-view + release),PowerOfTwoChoices}`. Two distinct problems framed cleanly — **key→shard** vs **request→server** — with the shared theme "what happens when the set changes/is uneven." Highlights: `hash%N`'s full-reshuffle → sharded-cache cold-miss → DB herd (E-question, ties to topic 12/26); the P2C result (one extra sample → `O(log log n)` max load, **no global view**) as the scalable answer where least-connections can't share state.

Indexed 36 (comp README row+status, RAPID §1 row 36, INDEX 01..36, STATE). Links clean.

Walk 135 lesson: consistent hashing and P2C are the two "one clever twist" classics — vnodes make key-movement minimal *and even*; one extra random sample makes load near-optimal *without coordination*. Both are exactly the kind of "why not the naive thing (%N / pure-random)" question a Google HLD round asks, and the merged module implements both with the guarantees in the Javadoc.

### Honest status
- Docs/review only; **not executed** (no Docker/JDK). Comprehension **01–36**, debugging **D01–D22**. Post-merge; 32–36 grounded in real `shopflow-*` modules. Links clean. Committed **locally**, push pending Abhishek's word.

## Walk 136: topic 37 (Merkle trees / anti-entropy) on real shopflow-merkle (Nov 19, 2026)

**Topic 37 — Merkle trees.** Grounded in `shopflow-merkle/MerkleTree.java`: leaves→`hash(left||right)`→root, `ProofStep` inclusion proofs, domain separation (`0x00` leaf / `0x01` node, the Certificate-Transparency second-preimage defence), Bitcoin-style odd-level duplication. Three powers from one idea: **tamper-evidence** (one root certifies the whole set — Git/Bitcoin/image layers), **O(log n) inclusion proofs** (log₂(n) sibling hashes), and **O(log n) anti-entropy diff** (compare roots → descend only the differing subtree → ship only divergent leaves — Dynamo/Cassandra replica repair). Ties directly to topic 30 (replica reconciliation) and the fintech ledger recon, and to topic 08 (content-addressed image layers = integrity + incremental pulls). E-question nails why the *tree shape* (not just the root) is the point: a flat concat gives tamper-evidence but loses the log(n) proof and diff.

Indexed 37 (comp README row+status, RAPID §1 row 37, INDEX 01..37, STATE). Links clean.

Walk 136 lesson: Merkle is the data-integrity backbone under half the systems topics already covered (replication repair, supply-chain digests, reconciliation) — teaching it explicitly ties them together, and the "trust the root separately" caveat is the subtle interview point (a proof is only as good as root authenticity).

### Honest status
- Docs/review only; **not executed** (no Docker/JDK). Comprehension **01–37**, debugging **D01–D22**. Post-merge; 32–37 grounded in real `shopflow-*` modules. Links clean. Committed **locally**, push pending Abhishek's word.

## Walk 137: topic 38 (streaming top-K & sampling) on real shopflow-stream (Nov 19, 2026)

**Topic 38 — one-pass streaming: heavy hitters & uniform sampling.** Grounded in `shopflow-stream`: `MisraGries` (frequent items `> n/k` with k-1 counters, decrement-all cancellation, over-approximation → confirm pass, ancestor of CMS), `SpaceSavingTopK` (K counters, evict-min + `count=min+1`, `error` field → true count `[count-error, count]`, never underestimates heavy), `ReservoirSampler` (Vitter's Algorithm R — uniform size-k sample, i-th replaces with prob `k/i`, each item final prob `k/n`, one pass O(k)). Completes the streaming pair with topic 35 (Count-Min answers "how many for this key"; Space-Saving answers "which keys are heavy" — compose them). Central practical point: **O(K) not O(cardinality)** — the fix for the HashMap-of-everything OOM at high key cardinality (the E-question). Feeds the limiter (34/26: heavy-hitter detection → throttle) and trace sampling (13: reservoir = unbiased 1% over bursty unknown volume, why "every 100th"/"first N" are biased).

Indexed 38 (comp README row+status, RAPID §1 row 38, INDEX 01..38, STATE). Links clean.

Walk 137 lesson: with 35+38 the streaming/sketch family is complete — membership (Bloom), frequency-of-key (Count-Min), which-keys-heavy (Space-Saving/Misra-Gries), fair-sample (reservoir) — each trading exactness for fixed memory, each with the invariant that makes it safe. Together they're the standard toolkit an interviewer probes with "how would you find the top-K / sample / dedup at firehose scale in fixed memory."

### Honest status
- Docs/review only; **not executed** (no Docker/JDK). Comprehension **01–38**, debugging **D01–D22**. Post-merge; topics 32–38 grounded in real `shopflow-*` modules (lock/id/ratelimit/sketch/balance/merkle/stream). Links clean. Committed **locally**, push pending Abhishek's word.

## Walk 138: the ledger's daily reconciliation fails on every pod but one (multi-pod @Scheduled race) (Nov 21, 2026)

Back to hunting real bugs in money code after a run of teaching walks. `ReconciliationService.scheduledReconcile()` is `@Scheduled` with no leader election / scheduler lock, so with the service's usual >1 replica (HPA minReplicas 2/3) the 04:00 run fires on EVERY pod at once. The settle step advanced all matched references in ONE transaction and relied on `@Version` to "guard a concurrent run".

| Found | Why it mattered | Fix |
|---|---|---|
| `settle()` wrapped every tied-out reference in a single `transactionTemplate.execute`, and nothing caught `OptimisticLockingFailureException`. With two pods running the daily cron together, both read the same CAPTURED entries and both try to advance them; `@Version` lets one win, the other's commit fails the **whole batch** and the exception propagates out of the `@Scheduled` method. | Two problems, same root (no handling of the expected multi-pod race): (1) **noise/false failure** — every day with >1 pod, N−1 pods log an ERROR and their scheduled run "fails", which looks like a recon outage when the data is actually fine; (2) **wasted/incomplete work** — because it's one transaction, a loser that conflicts on reference #50 rolls back references #1–49 it had already advanced, so a single run can leave references un-reconciled until the next day. The code even *documented* relying on `@Version` — but `@Version` makes the loser **throw**, not gracefully skip. order-service's reconciler already treats this identical race as normal (Walk 53: catch `OptimisticLockingFailureException`, log info, skip); the ledger did not — an inconsistency between the two reconcilers. | Advance **each reference in its own transaction** and catch `OptimisticLockingFailureException` **per reference**, logging it at info ("reconciled concurrently by another pod, skipping"). A loser now skips only the contended reference and still advances everything it won; the race never throws out of `@Scheduled`; the winner already took the entry to RECONCILED so a skip loses no work. Mirrors order-service exactly. (Smaller per-reference transactions also shrink the lock scope of what was one giant batch tx.) |

Walk 138 lesson: **`@Scheduled` with no lock runs on every replica — so any scheduled job that writes must treat a concurrent sibling-pod run as the normal case, not an error.** The tell was a javadoc that said "`@Version` guards a concurrent run": `@Version` *detects* the race but resolves it by throwing, so "guarded" without a catch means "fails loudly every day in multi-pod". The fix wasn't new machinery — the same per-item transaction + optimistic-failure catch order-service already uses; the bug was that the ledger's reconciler and the order reconciler had drifted apart on a race they both face. (A scheduler lock / leader election — ShedLock — is the alternative; catching the race keeps it correct even without one, and is what the codebase already does elsewhere.)

## Walk 139: the settlement feature can't authenticate to MSK in prod — IRSA policy never learned about it (Nov 21, 2026)

Right after Walk 138 in the same reconciliation/ledger area, I checked whether the settlement feature I added earlier (`SettlementConsumer` on a NEW `settlements` topic with a NEW `ledger-settlement` consumer group, plus the `/publish` demo that produces to it) was actually permitted in prod. It is not.

| Found | Why it mattered | Fix |
|---|---|---|
| `infra/terraform/aws/irsa.tf` — the `kafka-clients` IRSA policy (MSK IAM auth for the pods) scopes `ReadData`/`WriteData` to `topic/.../orders.events*` + `payments.events*` ONLY, and `AlterGroup`/`DescribeGroup` to the four existing consumer groups. The `settlements` topic and the `ledger-settlement` group were never added. | Dev/compose uses PLAINTEXT Kafka so it "works" there and in CI — but in **prod on MSK with IAM auth**, the ledger pod's role would be **DENIED** on `topic/settlements` (so the `@KafkaListener` can't ReadData / the `/publish` can't WriteData) and on `group/ledger-settlement` (so it can't join its own consumer group). The settlement consumer would fail to start consuming with an authorization error — invisible until a real MSK deploy. Same class as Walk 123 (added a thing everywhere except the one place that gates it) — least-privilege IAM is exactly where a new topic/group silently falls through. | Add `topic/.../settlements*` to the ReadData/WriteData resource list and `group/.../ledger-settlement` to the group resource list — mirroring how Walk 121 added `ledger-service` when the ledger first consumed MSK. `terraform fmt/validate` in CI covers the HCL. |

Walk 139 lesson: **a new Kafka topic or consumer group is also a new IAM resource — least-privilege means every one of them has to be named, and the place that enforces it (the MSK IAM policy) is the quietest to forget because nothing local fails.** PLAINTEXT dev + a tiny `@KafkaListener(groupId=...)` hide it completely; only the prod MSK-IAM path would deny it. The discipline is the same as the DB/backup lists (Walk 121/123): when you add a stateful edge — a topic, a group, a database, a secret — grep the *authorization* surface, not just the wiring.

## Walk 140: a transient Maven Central 429 turned the legacy CI build permanently red (cache-poison) (Nov 21, 2026)

Chasing a red leg on my own Walk 138/139 commit (my Java + Terraform were green): "Build & test microservice01" failed — unrelated to my change, but worth running down rather than shrugging at a red master.

| Found | Why it mattered | Fix |
|---|---|---|
| The CI job (`.github/workflows/ci.yml`, the legacy `Devops` + `microservice01` matrix) does `mvn -B verify` with `cache: maven`. A transient Maven Central **429 Too Many Requests** while fetching `spring-boot-starter-parent:3.1.1` wrote a `*.lastUpdated` FAILURE marker into `~/.m2`; `actions/setup-java` then **saved that poisoned cache**. Every later run restores it, and the second failure said not "429" but "Could not find artifact ... in central" — because **Maven never re-attempts a failed RELEASE artifact** (release updatePolicy) without `-U`. | A one-off network blip became a **permanent** red: the build can't resolve an artifact that plainly exists on Central, and re-running does nothing (the restored cache keeps the failure marker). CI that can't self-heal from a transient dependency hiccup blocks every subsequent commit's green — exactly the "flaky infra masquerading as a code failure" that erodes trust in the signal. | `mvn -B -U verify` on the legacy jobs. `-U` forces re-resolution, ignoring the cached `.lastUpdated` marker, so the next run fetches `3.1.1` fresh (Central no longer throttling) and saves a healthy cache — and the build self-heals from any future Central blip instead of staying red. |

Walk 140 lesson: **a cached dependency failure is stickier than the failure that caused it — the 429 lasted seconds, the poisoned `.lastUpdated` lasts forever.** The giveaway was the error CHANGING between runs (429 → "could not find"): same missing artifact, but the second message proves Maven stopped even trying, which points at the cache + release updatePolicy, not the network. Any CI that both caches `~/.m2` and builds offline-of-a-retry needs `-U` (or a cache-key that excludes failure markers), or one bad minute on Maven Central wedges the pipeline until someone clears the cache by hand.

## Walk 141: prod MSK can't create its topics — auto-create off, no provisioning in the repo (verified gap, documented) (Nov 21, 2026)

Following the settlement/MSK thread from Walks 139-140, I checked how topics actually come into existence on prod MSK, and reviewed the Order state machine along the way.

**Verified clean:** `Order` has unguarded setters (`markPaid`/`cancel`/`requestRefund`/…) — but every caller in `OrderService` guards on status first (`onPaymentCaptured`: `if isConfirmed … else if isCancelled`; `cancel`: `isPaid`/`isCancellable`; the reconciler: FAILED/PENDING only). So the state machine is enforced at the service layer and no illegal transition is reachable today. It is less defensive than the *guarded* `JournalEntry`/`Payment` entities (Walk 114/116), but it is correct — not a bug, so left as is (hardening it into a guarded entity is a maybe-later, not a fix).

**Real gap, documented (not fixed):** `infra/terraform/aws/msk.tf` sets `auto.create.topics.enable=false`, and a repo-wide grep finds NO `NewTopic`/`KafkaAdmin`/topic-provisioning anywhere. So on prod MSK the topics — `orders.events`, `payments.events`, the new `settlements`, and the `*.DLT`s the error handler publishes to — have nowhere to be created from; they'd have to be made out-of-band (the same unstated assumption as the RDS databases, "created by a one-off job"). Dev/compose hides it entirely (auto-create on; `KAFKA_NUM_PARTITIONS=3`). It affects ALL topics equally, so it is not a settlement regression and not caused by my change. I deliberately did NOT ram in a fix: a single `NewTopic` bean can't carry RF=1 for compose's one broker AND RF=3 for prod MSK (`min.insync.replicas=2`), so declarative creation needs profile-aware config or a provisioning Job — a real change not worth shipping half-right on a prod overlay that's a never-applied template. Recorded in STATE §4 so a real MSK bring-up creates topics first.

Walk 141 lesson: **"it works in dev" and "it works in prod" diverge exactly at the settings dev leaves on by default** — compose's Kafka auto-creates topics, prod MSK (correctly) does not, so a whole class of "where does this topic come from?" is invisible until a real cluster. The honest move when the proper fix is systemic and the environment is a template is to *verify and document the gap precisely* (which topics, why dev hides it, why the one-line fix is wrong) rather than manufacture a change that looks like progress but would break the single-broker dev path.

## Walk 142: the prod Cognito client was a free username-enumeration oracle (security hardening) (Nov 21, 2026)

Continuing the prod-security sweep from the MSK/ElastiCache reviews into the auth surface — `cognito.tf` is what issues the JWTs order-service trusts, so a weakness here is an attacker's front door.

**Verified clean (left as is):** public client with `generate_secret=false` + authorization-code flow + PKCE (not implicit), `explicit_auth_flows` is SRP + refresh only (no `ALLOW_USER_PASSWORD_AUTH`), 15-min access/id tokens, email-verified account recovery, MFA optional, groups→roles via `cognito:groups`. The `aud`/issuer cross-config with order-service was already swept clean (Walk 56). A `http://localhost:3000/callback` redirect URI sits in the prod client (a dev convenience) — low risk under code+PKCE (an intercepted code is useless without the verifier), noted but not changed.

| Found | Why it mattered | Fix |
|---|---|---|
| `aws_cognito_user_pool_client.web` did not set `prevent_user_existence_errors`, so it defaults to **LEGACY**: a failed sign-in returns a *different* error (and timing) for "no such user" vs "wrong password". | The hosted login page becomes a **username-enumeration oracle** — anyone can probe which emails have accounts, the first step of credential-stuffing / targeted phishing against a surface that fronts real customer orders and payments. It's the kind of thing a security review flags every time, and it's invisible in functional testing (login still works). | `prevent_user_existence_errors = "ENABLED"` — Cognito now returns one generic failure for both cases. One line, no behavioural change for legitimate users. |

This is **hardening, not a bug** (nothing was broken) — labelled honestly as such. Walk 142 lesson: a sweep that's been finding functional bugs (138-140) has to switch lenses for an auth surface — the question stops being "does it work?" and becomes "what does a *failure* leak?". The enumeration oracle only shows up when you read the config as an attacker reads the *error path*, not the happy path.

## Walk 143: the settlement DEMO controller shipped into prod — unauthenticated, mutates balances (Walk 142's twin, found by the same lens) (Nov 21, 2026)

Right after the Cognito enumeration finding I turned the same "read the attack surface, not the happy path" lens on my OWN recent code — the `SettlementDemoController` I added for the broken-vs-fixed live walkthrough.

| Found | Why it mattered | Fix |
|---|---|---|
| `SettlementDemoController` (`/api/settlement/{accounts,broken,fixed,publish}`) had **no `@Profile` guard**, so it is a bean in EVERY profile including prod (`aws`). ledger-service has **no Spring Security** at all, so those endpoints are unauthenticated: `/accounts` seeds/overwrites an account balance, `/publish` injects an arbitrary event onto the real `settlements` Kafka topic, `/broken` runs the non-atomic anti-pattern path. | A teaching/demo harness that mutates financial state with zero auth, present in prod. ledger is not internet-facing (not in the Ingress — only order/inventory are), so it's not an open-internet hole, but in the project's own zero-trust posture (NetworkPolicies everywhere, Walk 46/121) any pod that can reach ledger's ClusterIP could seed balances or inject settlement events. A test harness is not attack surface worth shipping. It passes every functional test precisely because the tests call `fixed.settle(...)` directly, never the controller — so the extra prod surface was invisible. | `@Profile("!aws")` on the controller: present in dev (the curl walkthrough still works) and in tests (all ledger tests run under `test`/`pg`, verified — none use `aws`), absent in prod. The bean simply isn't registered there. |

Walk 143 lesson: **the fastest place to apply a new review lens is your own last feature.** Walk 142 taught me to read the error/abuse path on an auth surface; one hop later the same question ("what can an unauthenticated caller do with this?") caught a demo endpoint I'd added myself three walks ago and never profile-guarded. Convenience endpoints added "just to hit it live" are exactly the ones that slip into prod, because they work identically in dev and the test suite never exercises the HTTP surface that carries them.

## Walk 145: notification's email send is a dual-write waiting to duplicate; order reconciler verified consistent with Walk 138 (Nov 21, 2026)

Swept the two remaining "side-effect vs transaction" surfaces.

**Verified clean — `OrderReconciler` + `OrderService.reconcileFailedOrders`:** the scheduled `run()` wraps the reconcile in try/finally so the `orders_stuck_confirmed` gauge stays fresh even if a pass throws (Walk 53), and `reconcileFailedOrders` iterates stale orders with a PER-ITEM `TransactionTemplate` + per-item `catch (OptimisticLockingFailureException)`. That is exactly the multi-pod-safe shape I had to RETROFIT into the ledger reconciler in Walk 138 — confirming the two reconcilers are now consistent (order-service had it right all along; Walk 138 brought ledger up to it). No change.

**Documented latent trap — `OrderEventListener.notify()`:** the dedup is correct for today (eventId PK, single consumer group so per-partition sequential — no race, unlike the multi-pod settlement path), but `notify()` carries the comment "real life: SES / SNS / FCM call here". That send would be an irreversible external side-effect running INSIDE the `@Transactional` method, BEFORE the `ProcessedEvent` row commits. Kafka is at-least-once; if the send succeeds and the DB commit then fails, the row never lands, the event re-delivers, and the customer gets a second email — the classic dual-write hole the `existsById` check narrows but cannot close. I did NOT restructure (a stub log line is genuinely safe — a duplicate log harms nothing), but I added a precise caution at the call site: when a real provider is wired, key the send on `event.eventId()` for provider-side idempotency, or outbox the send to a worker — never trust the in-transaction ordering.

Walk 145 lesson: **the same defect wears different clothes depending on the delivery guarantee.** The settlement consumer's duplicate came from MULTIPLE pods racing (fixed with a DB-truth dedup + PK); notification's would come from ONE consumer re-delivering after a commit failure (fixable only by provider idempotency or an outbox, because the side-effect leaves the database entirely). A dedup table is necessary but not sufficient once the effect is external — that's the line between "idempotent consumer" and "exactly-once side-effect," and it's exactly the interview follow-up to "just use an inbox table."

## Walk 146: wired shopflow-ratelimit into order-service — shared, per-customer, config-driven (Nov 22, 2026)

Not a bug hunt — the §4 "shared (Redis) rate limit instead of per-pod" item, built. `shopflow-ratelimit` (5 algos × LOCAL/REDIS, previously standalone) is now a consumable library and order-service limits `POST /api/v1/orders` PER CUSTOMER (JWT sub) via `OrderRateLimitFilter` in the security chain (before `AuthorizationFilter`, so the principal is set). Algorithm + backend are config: dev/test `LOCAL` (no infra), prod `REDIS` (cluster-shared) — wired in the prod overlay (`RL_BACKEND`/`REDIS_HOST`/`REDIS_SSL` + 6379 on `order-service-egress`). The old per-pod `resilience4j.ratelimiter.orders` stays as a coarse flood cap (layered). Deterministic `OrderRateLimitFilterTest`.

Two real self-inflicted breaks caught + fixed by reading each CI failure to its root (never blind-retried):
  - **compile:** `HttpServletResponse.SC_TOO_MANY_REQUESTS` does not exist (429 postdates the Servlet `SC_` set) → `HttpStatus.TOO_MANY_REQUESTS.value()`.
  - **slice context-load:** `@Import`-ing `RateLimitConfiguration` via SecurityConfig made the `RateLimiter` bean (and its hard `MeterRegistry` dep) required in a consumer's `@WebMvcTest` slice, where no metrics bean exists → `ApplicationContext` failed to load for `OrderControllerWebTest` (2 tests). Fix: `MeterRegistry`/`StringRedisTemplate` are now `ObjectProvider` with a `SimpleMeterRegistry` fallback, so the config loads in any slice.

Walk 146 lesson: adding a shared library to a service is not just a `<dependency>` — the hard-wired `@Bean` collaborators leak into every test slice that imports the touched config. A library meant to be embedded anywhere should take its optional infra (metrics, Redis) as `ObjectProvider`, or it dictates what context every consumer's slices must provide.

## Walk 147: kubeconform's runtime schema fetch had no retry — one network blip failed the whole validate job (Nov 22, 2026)

Right after 146 went green, the shopflow `Validate K8s + monitoring config` job failed — not on anything I changed: `kubeconform` downloads the k8s JSON schemas from `raw.githubusercontent.com` at run time and the HPA schema fetch "gave up after 3 attempts" (a transient blip), failing the helm-template validation of a service I hadn't touched.

| Found | Why it mattered | Fix |
|---|---|---|
| All three `kubeconform` steps (overlays, rollouts+Kyverno, helm templates) pipe into `kubeconform ... -` and rely on the remote **default** schema location, which has no retry. | A single transient network error on any schema download fails the entire validate leg — exactly the "flaky infra masquerading as a code failure" the repo already guards against for tool DOWNLOADS (`curl --retry`, Walk 44), but the schema FETCHES inside kubeconform were unguarded. | Render each manifest set to a temp file, then run kubeconform through a small `retry()` (3×, 5s) wrapper. Re-reading the same file means a genuinely invalid manifest still fails (just slower) — the retry only absorbs the transient fetch, it never masks a real validation error. |

Walk 147 lesson: the same hardening has to reach every place that touches the network, not just the obvious one. Walk 44 retried the binary downloads at the top of this very job; the schema downloads kubeconform does *mid-run* were the same risk one layer down, invisible until a blip hit them.

## Walk 148: Money.fromMajor hardcoded a 2-digit minor unit — silently 100x-wrong for JPY (FX inc-4c, first step) (Nov 22, 2026)

The settlement currency-blindness flagged in Walk 141 pointed at FX (inc-4c). The smallest honest first step, and a real latent bug: `Money.fromMajor` scaled every currency with `movePointRight(2)`.

| Found | Why it mattered | Fix |
|---|---|---|
| `fromMajor` assumed 2 minor-unit digits for every currency (the comment even admitted "a 0-dp currency like JPY ... arrive[s] with FX in increment 4"). | The moment a non-2dp currency flows in, the amount is silently wrong at the boundary: 500 JPY becomes 50000 minor units (100x — yen has no sub-unit), 1.234 BHD becomes 123 instead of 1234 (fils are 3dp). In a ledger that's not a rounding nit, it's a 100x booking error that balances (both legs wrong by the same factor) so the double-entry invariant wouldn't even catch it. | `minorUnitDigits(currency)` — ISO-4217 exponent (JPY/KRW…=0, BHD/KWD…=3, default 2); `fromMajor` scales by it, plus a symmetric scale-correct `toMajor()`. 3 new MoneyTest cases (JPY 0dp, BHD 3dp, unknown→2, round-trip). INR stays 2dp so nothing in the live saga changes. |

Walk 148 lesson: a wrong-but-consistent scale is the dangerous kind — because BOTH legs of the double entry are inflated by the same factor, the `sum == 0` invariant still holds, every existing test (all INR) still passes, and the error is invisible until the first foreign-currency trade. The guardrail (balanced entries) can't catch an error in the shared unit itself. This is the FX foundation; the conversion leg + rate capture is the next inc-4c step.

## Walk 149: FxRate — a captured, auditable conversion value type (FX inc-4c, second step) (Nov 22, 2026)

Built on Walk 148's currency-correct Money: the rate-capture half of FX. `FxRate(base, quote, rate, capturedAt)` is an immutable value type whose `apply(Money)` converts a base-currency amount into quote currency, rounding ONCE in the target currency's minor unit (reusing `Money.fromMajor`/`toMajor`, so JPY 0dp and BHD 3dp come out right). Converting the wrong currency throws (like `Money.plus`), and degenerate rates (same base/quote, non-positive rate, no timestamp) are rejected at construction.

The design point it encodes (the interview answer): the rate is **captured with the trade, not re-fetched at settlement**. FX rates move continuously, so a rate looked up again later is a different number and a settlement computed from it won't tie out against what the customer was quoted — capturing `rate` + `capturedAt` on the trade is what makes the conversion reproducible and auditable, which is exactly what reconciliation and reg-reporting depend on. Pure domain + 5 unit tests (conversion, HALF_EVEN at the quote minor unit, target-currency exponent, wrong-currency guard, degenerate-rate rejection); not yet wired into the journal.

Walk 149 lesson: a value type that *refuses* to be constructed wrong (no timestamp, zero rate, base==quote) moves a whole class of "we booked an FX trade with no record of the rate we used" incidents from a 2am reconciliation mystery to a compile-time/boundary error. The next inc-4c step is the journal conversion leg (DR presentment / CR settlement at the captured rate, residual to FX gain-loss) — now that the money + rate primitives are both currency-correct.

## Walk 150: FxConversion — booking a cross-currency move without breaking the single-currency invariant (FX inc-4c, third step) (Nov 22, 2026)

The payoff of 148+149, and the real interview question: a cross-currency transaction CAN'T be one journal entry, because `DoubleEntry` only accepts legs that share the entry currency ("debits == credits" is only meaningful within one currency). `FxConversion.convert(from, to, fxClearing, amount, rate)` answers it: TWO balanced single-currency entries joined through an FX clearing account —
  - SELL leg (base): CR `from`, DR `FX_CLEARING` — the base amount leaves the source into clearing;
  - BUY leg (quote): DR `to`, CR `FX_CLEARING` — the converted amount (via the captured `FxRate`) arrives at the target out of clearing.
Each leg sums to zero in its own currency, so each passes `DoubleEntry.validate` independently (asserted in the test). The clearing account is deliberately left holding +base and -quote: that two-currency residual IS the FX position, and realised gain/loss is recognised when it's squared off at a different rate — not invented inside a single conversion. Pure domain + 3 tests (converts at the captured rate, each leg single-currency and balanced, clearing carries both sides).

Walk 150 lesson: the invariant you refuse to weaken is what forces the right model. It would have been easy to "fix" cross-currency by relaxing `DoubleEntry` to allow mixed-currency legs — and that one relaxation would have destroyed the "sum of all balances is zero" property the whole ledger (and reconciliation) rests on. Keeping the invariant strict pushed the FX into the shape real ledgers actually use: two single-currency entries and a clearing account that openly carries the position. This closes the FX domain primitives (money / rate / conversion), all currency-correct and tested; persisting them (seed `FX_CLEARING`, a posting path, realised gain/loss) is the next, cleanly-scoped step.

## Walk 151: my Walk-150 FxConversion used ONE clearing account — it would not have persisted (Nov 22, 2026)

Before building FX persistence I read the posting path, and it immediately caught a latent flaw in the primitive I'd just shipped. `LedgerService.persist` enforces `account.getCurrency().equals(entryCurrency)` on every leg (an account has exactly one currency). Walk 150's `FxConversion` put the SAME `fxClearingAccount` on both the base (USD) sell leg and the quote (INR) buy leg — so persisting it would throw at that check for whichever leg's currency didn't match the single clearing account's currency.

| Found | Why it mattered | Fix |
|---|---|---|
| `FxConversion.convert(..., fxClearingAccount, ...)` used one clearing account code across a USD entry and an INR entry. `DoubleEntry.validate` (the only thing the Walk-150 unit test exercised) checks leg-vs-ENTRY currency, not account currency, so the test was green — but the ledger's real persistence rule (account currency == entry currency) would have rejected it. | A primitive that passes its unit test but can't be persisted is worse than no primitive: it reads as "done". The gap was exactly the invariant the pure-domain test couldn't see — the account-currency rule lives in the service layer, not in `DoubleEntry`. | `convert(..., fxClearingBase, fxClearingQuote, ...)` — two distinct single-currency clearing accounts (e.g. `FX_CLEARING:USD` / `FX_CLEARING:INR`). Test updated to assert each clearing leg is single-currency on its own entry. |

Walk 151 lesson: a pure-domain test only sees the invariants that live in the domain. The account-currency constraint lives in `LedgerService`, so a `DoubleEntry`-only test could "pass" a model the database would reject — the reason to read the persistence boundary BEFORE trusting a primitive is ready to persist. Catching it now (reading the enforcement) beat catching it as a failed migration later. Persisting the (now correct) conversion — seed the two `FX_CLEARING:*` accounts, write both entries atomically — is the next step.

## Walk 152: a "hit it live" FX preview endpoint — the foundation made demonstrable (FX inc-4c) (Nov 22, 2026)

The FX primitives (148-151) were all unit-tested but not exercisable end-to-end. `FxController` (`@Profile("!aws")`, read-only) adds `POST /api/v1/fx/preview`: hand it an amount + a rate and it returns the converted amount and the TWO balanced single-currency legs `FxConversion` produces — so the whole FX stack (currency-correct Money → captured FxRate → double-entry booking) can be seen with one curl, the same "hit it live" pattern as the settlement demo. It does NOT persist (that's the next increment); `@Profile("!aws")` keeps a demo surface out of prod (Walk 143's rule). Degenerate input (same base/quote, non-positive rate) is a 400 via a local handler, not a 500. `@WebMvcTest` slice test: a valid preview returns 835000 INR for 100.00 USD @ 83.50 with both 2-leg entries, and same-currency is a 400.

Walk 152 lesson: a pile of correct-but-unwired primitives reads as "unfinished" until there's one place a human can poke it and watch it work — a thin read-only endpoint turns four domain commits into something you can demonstrate in an interview or a review without a database. That's distinct from persisting it: making it *visible* is cheap and safe; making it *durable* (atomic two-entry write, clearing-account lifecycle) is the deliberate next step.

## Walk 153: FX conversion persisted — atomic two-entry write, the half-conversion window closed by design (FX inc-4c) (Nov 22, 2026)

The durable step, and it dissolved the risk I'd flagged. I'd worried a cross-currency conversion persisted as two entries had a "half-conversion window" (base leaves, quote never arrives). It doesn't — because both `persist` calls go in ONE `transactionTemplate.execute`, so it's all-or-nothing. `LedgerService.convertCurrency(key, ref, from, to, amount, rate)`:
  - computes the two balanced legs via `FxConversion`, validates each with `DoubleEntry` before any write;
  - writes both entries in a single transaction (atomic), keyed `:fx-sell`/`:fx-buy`, idempotent on replay, with the unique-key race recovery OUTSIDE the transaction — the exact Walk-99 structure `record` uses;
  - ensures the `FX_CLEARING:<ccy>` accounts on first use. These are DERIVED from the FxRate-validated currency, not user input, so auto-ensuring them carries none of the "a typo'd account silently absorbs money" risk the deliberate-creation rule guards business accounts against — which is why no Flyway seed-every-currency migration was needed.
`@SpringBootTest`: 100.00 USD @ 83.50 moves CUSTOMER_USD -10000 / FX_CLEARING:USD +10000 / CASH_INR +835000 / FX_CLEARING:INR -835000, and a same-key replay leaves those unchanged.

Walk 153 lesson: a risk you name precisely often turns out to be designed-away by an invariant you already have. The "half-conversion window" was real for TWO independent `record` calls, but the ledger already had the tool to erase it — one transaction around both writes — so the honest move was to reach for that, not to ship the window and document it as a known gap. The remaining FX work (realised gain/loss when the clearing position is squared off at a new rate) is a genuinely separate concept, not a loose end of this one.

## Walk 154: FX convert endpoint — the whole multi-currency stack hittable end-to-end (FX inc-4c capstone) (Nov 22, 2026)

The durable twin of /preview: `POST /api/v1/fx/convert` delegates to `LedgerService.convertCurrency`, so a real cross-currency booking happens over HTTP (create the two business accounts via `POST /api/v1/accounts`, then convert). `@Profile("!aws")` keeps it a dev/teaching surface (a real prod FX booking goes through the saga, not a manual endpoint). Unknown business account -> 404, degenerate rate -> 400 (local handlers, not a 500). The slice test grew a `@MockitoBean LedgerService` so `@WebMvcTest(FxController.class)` still loads now that the controller has a service dependency; the preview tests don't touch the mock, and the convert test stubs it and asserts the returned entry ids + amounts.

Walk 154 lesson: giving a controller a new collaborator silently raises the bar for every slice test that loads it — `@WebMvcTest` only wires the web layer, so the moment `FxController` depended on `LedgerService` its slice needed that bean mocked or the context fails to load (exactly the shape that broke `OrderControllerWebTest` back in Walk 146). Adding the `@MockitoBean` in the same change kept the lesson from repeating. This closes FX inc-4c's core end to end: Money (currency-correct) → FxRate (captured) → FxConversion (double-entry) → convertCurrency (atomic persist) → /preview + /convert (hittable). Realised gain/loss and delayed-capture remain as separate, clearly-scoped concepts.

## Walk 155: FX teaching note — the whole multi-currency stack as one interview-ready walkthrough (Nov 22, 2026)

Docs, not code: `docs/fintech/fx-multicurrency.md` ties Walks 148–154 into one page — the problem (cross-currency in a single-currency double-entry ledger), the 4 primitives each with its interview Q&A ("500 JPY = 500 minor units, not 50000, and the sum==0 invariant can't catch the 100x because both legs inflate equally"; "capture the rate with the trade or it won't tie out"; "a conversion is two single-currency entries + clearing, never a relaxed invariant"; "both entries in one transaction so there's no half-conversion window"), and a copy-paste curl walkthrough (create accounts → /fx/preview → /fx/convert → check the four balances → replay proves idempotency). The curl uses the real endpoint paths/shapes verified against `LedgerController`/`FxController`.

Walk 155 note: a feature built across seven commits is only as useful to the owner as their ability to explain and demonstrate it — this repo's whole point is interview-defensibility, so the walkthrough that turns "I wrote an FX ledger" into "here's exactly how it books a USD→INR trade, and here's the curl" is part of shipping it, not an afterthought.

## Walk 156: FxPnl — realised FX gain/loss, the number crystallised at square-off (FX inc-4c) (Nov 22, 2026)

The last core FX concept, built domain-first like the others. After a conversion the `FX_CLEARING` accounts hold a position (+base, -quote) locked at the trade rate; the base keeps moving, so when the position is finally settled the base you hold is worth a different amount of quote than booked. `FxPnl.realised(baseHeld, quoteBooked, squareOffRate)` is that difference, in quote currency: `(baseHeld valued at squareOffRate) − quoteBooked` — positive is a gain (base strengthened), zero at the booked rate, and it reuses `FxRate.apply`/`Money` so rounding and currency rules are the same everywhere. A square-off rate that settles into the wrong currency throws (programming error). Pure domain + 4 tests (gain, loss, zero-at-booked-rate, wrong-currency).

Walk 156 lesson: realised P&L is the moment an FX position stops being a position and becomes money — and it's computed, not stored-and-drifted, from exactly two rates (the one captured on the trade and the one at square-off). Keeping it a pure function of those two rates is what makes "why did we book a 50-rupee FX gain?" answerable from the data instead of a guess. This completes FX inc-4c's concepts (money / rate / conversion / persist / realised P&L); what's left — booking the square-off entry and delayed-capture — is wiring and a separate payment-side feature, not new FX math.

## Walk 157: the Helm deploy path bypassed the Kyverno gate the kustomize path gets (Nov 22, 2026)

Adversarial sweep of the Helm chart. The template itself is **clean** — it mirrors the kustomize base exactly (runAsNonRoot/10001/seccomp, container `readOnlyRootFilesystem:true` + the `/tmp` emptyDir, `drop: ["ALL"]`, `automountServiceAccountToken:false`, the three probes, topology spread, preStop) and the per-service values inherit compliant `resources` + a non-`:latest` tag from `values.yaml`. So the Helm-rendered pods ARE policy-compliant today. But reading the validate job turned up a real coverage gap around them.

| Found | Why it mattered | Fix |
|---|---|---|
| CI ran Kyverno only on the KUSTOMIZE output (`kyverno apply $POLICIES --resource <kustomize build prod>`). The Helm chart — an alternate deploy path (Walk 68/108/119) — was only `helm lint`'d and `kubeconform`'d, both STRUCTURAL. So a future Helm template/values edit that dropped `runAsNonRoot`, `resources` or the probes, or set image `tag: latest`, would pass CI even though the same change to the kustomize base would be rejected. | The two deploy paths had asymmetric safety enforcement: kustomize manifests were gated on the security policies, Helm manifests weren't. The hardening is only as good as the weakest path that can reach the cluster, and nothing was watching the Helm one. | In the Kyverno step, render each service's Helm chart and run `kyverno apply $POLICIES` on the output, failing the job on any violation — the same gate the kustomize output already gets. (Confirms today's chart is compliant AND catches tomorrow's regression.) |

Walk 157 lesson: a policy gate is scoped to whatever you point it at, and it's easy to point it at only the deploy path you were thinking about the day you wrote it. Two ways to produce the same manifests means the guardrail has to cover both, or the uncovered one quietly becomes the easy way to ship a non-compliant pod. The chart being clean today is exactly why this is a cheap fix now rather than an incident later.

## Walk 158: the VPC had no flow logs — a payments network with no audit trail (security hardening) (Nov 22, 2026)

Continuing the prod-infra sweep into `vpc.tf`. The topology is sound (3 AZs, workloads/RDS/MSK/ElastiCache in private subnets, public holds only LBs + NAT, one NAT per AZ for HA, separate database subnets). The gap was what it did NOT have.

| Found | Why it mattered | Fix |
|---|---|---|
| The VPC enabled no flow logs — no record of accepted/rejected network connections. MSK, RDS and ElastiCache each log their own activity, but the network layer itself was a black box. | For a payments/OSTTRA-style platform, VPC flow logs are a baseline control: the audit trail you need to investigate an incident, prove what did (and didn't) talk to the database, or spot data exfiltration. Absent, there is nothing to look at after the fact — and "we have no network logs" is the kind of finding that fails a security review on its own. | `enable_flow_log = true` with the module creating the CloudWatch log group + IAM role, `traffic_type = ALL`, a 60s aggregation interval and a 14-day retention. Additive; `terraform validate` (post-init) checks the arg names against the module. |

This is **hardening, not a bug** (nothing was broken) — labelled honestly. Walk 158 lesson: the prod-security questions keep being about the *absence* of a control, not a wrong line — the enumeration oracle (142), the demo endpoint in prod (143), and now a network with no audit trail. Reading infra adversarially means asking "when something goes wrong here, what will I have to look at?" — and for the network the honest answer was "nothing", which is itself the finding.

## Walk 159: Redlock skipped the validity-time check — a majority could hand back an already-expired lock (REAL BUG) (Nov 22, 2026)

Switched from infra to the concept libraries (`shopflow-id`, `shopflow-sketch`, `shopflow-skiplist`, `shopflow-lock`) — hand-written algorithms are where off-by-one / overflow / concurrency bugs hide. Snowflake (clock-backwards refuse, sequence-wrap spin), Count-Min (min-across-rows, double-hash column), SkipList (descend/update, level-drop on remove), and CountingBloom all read **clean**. `shopflow-lock/RedLock` did not.

| Found | Why it mattered | Fix |
|---|---|---|
| `RedLock.tryAcquire` acquired the lock on each node with a TTL, then returned "held" the instant a **majority** granted it — with no check on how long acquiring the quorum took. It also set the token's `expiresAtMillis` to `System.currentTimeMillis() + ttl` measured at the **end** of the loop. | This drops steps 3–5 of antirez's Redlock — the non-disputed core of the algorithm (separate from the Kleppmann GC-pause debate the javadoc already owns). The TTL starts ticking on the **first** node when you lock it, not when the loop ends. If acquiring the quorum takes longer than the TTL (slow/partitioned nodes), the lock has **already expired on the earliest nodes** by the time the majority is counted — so a second client can acquire it while the first still believes it holds it: **two holders, mutual exclusion gone.** And the end-of-loop expiry **overstates** validity, so the holder trusts the lock past the point it is safe. | After the loop compute `validity = ttl − (now − start) − drift` (drift = 1% of TTL + 2ms, antirez's allowance). Acquire **only if** `majority AND validity > 0`; otherwise release everything (the no-majority path already did). Set `expiresAtMillis = start + ttl − drift`, measured from when acquisition *started*, so the token never claims more validity than it has. Clock injected (`LongSupplier`, like `InMemoryLockStore`) so the timing is deterministically testable. |

Verified: local JDK is 17 but the module targets 21 (so `make test`/CI runs the module build) — compiled the touched sources with `javac` and ran a standalone harness driving the real `RedLock` through a clock-advancing `SlowStore`: quorum-that-outlasts-TTL now returns **empty** (was "held" before the fix), modest acquisition still succeeds, and the returned expiry is `~9898` (from start) not `now+ttl`. Two JUnit tests added (`failsWhenAcquiringTheQuorumOutlastsTheTtl`, `stillAcquiresWhenAcquisitionIsWellInsideTheTtl`).

Walk 159 lesson: a distributed-lock implementation that stops at "did a majority say yes?" looks complete and passes the happy-path tests — the bug only shows when acquisition is *slow*, which is exactly when a lock matters. The validity-time subtraction isn't an optimization or a disputed safety nicety; it's the step that makes "I hold the lock" mean "and it hasn't expired underneath me". The javadoc honestly flagged the famous GC-pause caveat but silently omitted the plain arithmetic the same algorithm requires — a reminder that citing the hard, disputed part of a design is not proof the easy, mandatory part is present.

## Walk 160: the FX convert endpoint echoed the *replay* body's amounts, not what was actually booked (idempotency response-consistency) (Nov 27, 2026)

Swept the newest, most logic-heavy surface — the FX multi-currency stack (`Money`, `FxRate`, `FxConversion`, `FxPnl`, `FxController`, `LedgerService.convertCurrency`) and the settlement package (Walks 148–156, 143). The domain core is **clean**: `Money` is overflow-safe (`addExact`/`negateExact`), rounds HALF_EVEN exactly once at the boundary, and scales by the ISO-4217 minor-unit exponent not a hardcoded 2; `FxRate`/`FxConversion`/`FxPnl` guard every cross-currency op; the settlement consumer keeps dedup + money in one DB transaction behind a PK. `convertCurrency` is correct on **every money path** — but its *response* was not.

| Found | Why it mattered | Fix |
|---|---|---|
| `LedgerService.convertCurrency` is idempotent on `idempotencyKey` (legs keyed `:fx-sell`/`:fx-buy`). On a replay — and in the race-recovery `catch` — it returned the persisted sell/buy entries but paired them with `r.sold()`/`r.bought()`, which are **recomputed from THIS call's `amount`+`rate`**, not read from what was booked. | The money is always right (balances never double-post — the unique key guarantees that, and the existing test proves it). But a replay carrying the **same key with a different body** (a buggy client, a proxy-mutated retry) got back the **original entry IDs** alongside the **new body's amounts** — a response describing a conversion that was never posted. An idempotent write must return the result of the *first* call, exactly as `record()` returns the persisted `JournalEntry` rather than re-deriving it. Here the FX path re-derived. (Blast radius is modest: `/fx/convert` is `@Profile("!aws")` — a dev/teaching surface — and no downstream money movement trusts the echoed amounts. This is response-consistency hardening, **not** a money bug.) | On the replay fast-path and in the `catch`, derive `sold`/`bought` from the **persisted** legs via a new `bookedAmount(JournalEntry)` helper (`postings.findByJournalEntryId(...)` → the leg's own `Posting.getAmount()`; both postings of a single-currency leg share magnitude+currency). The response now always reflects the booked truth regardless of the replay body. |

Verified: local JDK is 17, module targets 21, so the full build + this Spring-context test run in CI (STATE §3) — the change is small and type-only (returns `Money` where `Money` was returned), uses existing APIs (`findByJournalEntryId`, `Posting.getAmount`), and touches no money path. Added `FxLedgerPersistenceTest.replayingTheSameKeyWithADifferentBodyReturnsWhatWasActuallyBooked`: a second call with the same key but `55555 USD @ 90.00` must echo the first booking (`10000 USD -> 835000 INR`) and the original entry IDs, and leave exactly one conversion on the books.

Walk 160 lesson: "idempotent" has two halves and it's easy to ship only one. The *write* side here was airtight — the unique key makes double-posting impossible. The *read-back* side quietly recomputed the answer from whatever the caller sent on the retry, so the endpoint could truthfully say "I didn't post twice" while handing back numbers for a trade that never happened. When an operation is idempotent, the response is part of the contract too: a replay should return the stored outcome, never a fresh computation over the replay's inputs. The tell was the asymmetry with `record()` — the sibling path returned the persisted entity, this one returned a freshly-built value object; whenever two paths that should behave the same are written differently, one of them is usually wrong.

## Walk 161: the gateway idempotency contract would break on a real Stripe adapter — one key can't cover authorize + capture + refund (Nov 27, 2026)

Swept the payment-service money boundary (`Payment` state machine, `OrderConfirmedListener` charge/refund, `PaymentGateway` + `FakePaymentGateway`). The code is **clean**: the `Payment` lifecycle guards every transition (a replayed/out-of-order saga event can't refund a FAILED or re-capture a REFUNDED payment); `charge` dedupes by `eventId` (the Payment PK) and `refund` by state (only a CAPTURED row refunds); the `isNew()==true` INSERT-once pattern holds because every *update* goes through managed-entity dirty-checking, never a second `save()`. The flaw was in the one piece that isn't code yet — the `PaymentGateway` **contract** a real adapter must implement.

| Found | Why it mattered | Fix |
|---|---|---|
| The `PaymentGateway` javadoc (Walk 71) told a real adapter to use a **bare `orderRef` as the processor idempotency key on every call** — `authorize`, `capture`, AND `refund` — citing "Stripe: `Idempotency-Key` header; Razorpay: `receipt`". | `authorize` (create PaymentIntent), `capture` (capture it), and `refund` (create a Refund) are **three different Stripe endpoints**. Stripe returns an **`idempotency_error` when one `Idempotency-Key` is reused on a request whose endpoint or parameters differ from its first use** (verified against Stripe's docs + the 2015 changelog that made endpoint-mismatch an error). So a real adapter following this contract literally would not dedupe — it would make the **capture fail outright** (same key as the authorize, different endpoint), and the refund too. The contract meant to *guarantee* at-most-once money movement across the crash/rebalance retry window; as written it would *break* the happy path on the first real integration. (`Razorpay: receipt` was also wrong — `receipt` is a merchant reference field, not an idempotency guarantee.) | Refine the contract: the processor key is **derived from `orderRef` but scoped to the operation** — `orderRef:authorize` / `orderRef:capture` / `orderRef:refund` — so each endpoint gets its own idempotent key and no key is ever reused across endpoints. Each method knows which operation it is, so the adapter derives the suffix with no new argument. This is the exact per-leg keying the ledger already uses (`:fx-sell`/`:fx-buy`). Dropped the inaccurate `Razorpay: receipt` claim. Updated every copy: `PaymentGateway` contract, `OrderConfirmedListener` caveat, `docs/EASY-NOTES.md`, and the Walk-100-sweep note. |

Verified: this is a **contract/documentation** correctness fix — `FakePaymentGateway` is a stateless stand-in that models no processor idempotency, so there is no runtime behaviour or test to change (honest: no code path executes the key today). The claim rests on Stripe's published idempotency semantics, confirmed by search before changing anything — not assumed. No Java logic changed, so nothing new to run; `make lint`/markdown stays green in CI.

Walk 161 lesson: the most dangerous wrong note is the *confident, specific* one. "`orderRef` is the idempotency key, send it as Stripe's `Idempotency-Key`" reads like someone who knows the integration — which is exactly why nobody re-checks it, and why the first engineer wiring the real adapter would copy it straight into a broken scheme. Idempotency keys dedupe *one operation*, so a system with N distinct money operations on one aggregate needs N keys scoped per operation, never one shared id — the same lesson the ledger's `:fx-sell`/`:fx-buy` split already encodes. A contract that points other people at a processor's behaviour has to be right about that behaviour; "sounds plausible" is not the bar when the failure mode is a card charged twice.

## Walk 162: HyperLogLog added to shopflow-sketch — distinct-count in a few KB, and mergeable across shards (build, not a bug) (Nov 27, 2026)

This is an *autonomous build* iteration (Abhishek: "khud decide kr … net se search kr … implement kr … next same iteration"), not a bug fix: the sketch module had Bloom / Counting-Bloom / Count-Min but no **cardinality** estimator, so I researched the HyperLogLog algorithm (confirming the α constants and the small-range correction against the literature before writing a line) and implemented it.

| Added | What it buys | How it's verified |
|---|---|---|
| `HyperLogLog` (pure Java, `shopflow-sketch`) — `create(precision)`, `add`, `cardinality`, `mergeFrom`, `standardError`. 64-bit hash (reuses `Hashes.hash64`); top `precision` bits index one of `m=2^precision` registers; each register keeps the max leading-zero run ρ; estimate = `α_m·m²/Σ2^(−reg)` with **linear counting** (`m·ln(m/V)`) in the small-range regime. No 32-bit large-range correction (we hash to 64 bits — that correction is a known 32-bit artefact). | Count distinct items (customers, cards, IPs, counterparties) in constant memory instead of a `HashSet` that grows with cardinality — precision 14 = 16 KB for ~0.8% error. The headline property is **mergeability**: `a.mergeFrom(b)` = element-wise max = the distinct count of the UNION, so each shard sketches its own slice and a roll-up needs no central set and ships no ids (associative + commutative + idempotent). Re-adding an item is a no-op, so it's safe under at-least-once replay. | 8 JUnit tests (large-cardinality within the standard error, empty = 0, small-range linear-counting exact, idempotent re-add, merge of disjoint + of overlapping streams estimates the true union, out-of-range precision + mismatched-precision merge rejected). Also ran a **standalone harness** on this machine (JDK 17; the module build itself is JDK-21/CI): 100k distinct → 100 978 (0.98% err, inside the 0.81% 1σ band at 3σ tolerance), 50 distinct → 50 exact, disjoint merge 100k → 99 959 (0.04%), overlap merge 75k → 75 494 (0.66%). |

Walk 162 lesson: the right way to extend a "systems techniques" library is to fill a *category gap*, not pile variants on what's there — membership (Bloom), deletable membership (Counting-Bloom), frequency (Count-Min) were present; **cardinality** (HLL) was the missing fourth corner, and it's the one with the distributed superpower (mergeable sketches). And an approximate algorithm must be *checked against its error model*, not just "does it compile": a HyperLogLog with a transposed α constant or a wrong leading-zero count still runs and still returns plausible-looking numbers — only a cardinality test across the small-, large-, and merged-range paths catches it. Verify the math before trusting the output.

## Walk 163: new module shopflow-crdt — conflict-free replicated data types (G-Counter, PN-Counter, OR-Set) (build, not a bug) (Nov 27, 2026)

Second autonomous build iteration, continuing the "mergeable state" thread from HLL: HyperLogLog merges distinct-counts across shards; CRDTs generalise that to counters and sets that any replica can mutate locally — no lock, no leader, even under a partition — and still converge. Added a new pure-Java module `shopflow-crdt` with the three canonical **state-based** CRDTs (CvRDTs), registered in the parent `pom.xml` reactor like the other concept libraries.

| Added | What it buys | How it's verified |
|---|---|---|
| `GCounter` (grow-only): per-replica slots, value = sum, merge = per-slot **max**. `PNCounter`: two G-Counters (P−N) so it can decrement while each half stays monotonic. `ORSet<E>` (observed-remove, **add-wins**): every `add` tags the element with a unique id, `remove` tombstones only the *observed* tags, present iff an add-tag isn't tombstoned; merge = union of adds ∪ union of tombstones (unique tags injectable for deterministic tests). | A value every replica can read/write with no coordination and converge by a **join** (commutative + associative + idempotent), so gossip order / re-delivery / offline replicas don't matter. G-Counter's max-merge means replayed gossip never double-counts; the OR-Set's tag trick makes a concurrent add survive a concurrent remove *and* lets a removed element be re-added (the bug a naive 2P-Set can't fix). Explicit boundary documented: shopflow's **money stays strongly consistent** in `ledger-service` (a CRDT counter can oversell) — CRDTs are for soft counts / carts / presence / collaborative sets one layer out. | 15 JUnit tests across the three types (convergence, commutativity, idempotent re-merge, G-Counter max-merge-no-double-count, decrement-rejected, PN net + negative + converge, OR-Set add→remove→re-add, concurrent-add-wins, bidirectional convergence). Also a **standalone JDK-17 harness** confirming the lattice behaviour before CI: g-sum 8, max-merge 8 (not 13), pn net 7 / converge 2,2, OR-Set re-add + add-wins true, convergence identical in both merge orders. |

Walk 163 lesson: a CRDT is only correct if its `merge` is genuinely a join — commutative, associative, idempotent — and the cheapest way to get that wrong is to pick a merge that *looks* right for the happy path but double-counts on replay (summing G-Counter slots instead of max-ing them) or loses a concurrent update (a 2P-Set that can't re-add). So the tests that matter aren't "add then read", they're "merge the same state twice" and "concurrent add vs remove" and "merge A-then-B equals B-then-A" — the algebra, not the API. And the honest architectural note earns its place: the reflex "CRDTs give lock-free distributed state, use them everywhere" is wrong for money, and saying so (ledger stays DB-consistent; CRDTs for soft state) is the senior judgment the structure is really teaching.

## Walk 164: new module shopflow-clock — Lamport + vector logical clocks (build, not a bug) (Nov 27, 2026)

Third autonomous build iteration, going one layer *under* the CRDTs: a CRDT's "did this add happen-before that remove, or concurrently?" is a logical-clock question, so the primitive deserves its own module. Added `shopflow-clock` (registered in the parent reactor) with the two classic logical clocks.

| Added | What it buys | How it's verified |
|---|---|---|
| `LamportClock`: one counter; local event `++time`, receive `time = max(local, received) + 1`. `VectorClock`: one counter per node; local event bumps own component, receive takes element-wise max then bumps own; `compareTo` returns `BEFORE` / `AFTER` / `EQUAL` / `CONCURRENT` (missing components read as 0), with `happenedBefore` / `isConcurrentWith` helpers. | Order events across machines by **causality**, not by wall-clocks (which drift / jump on NTP). Lamport gives a total order consistent with causality (a→b ⇒ L(a) &lt; L(b)) for deterministic tie-breaks — with the honest limit, documented, that the converse is false so it **cannot detect concurrency**. Vector clocks close that gap: `CONCURRENT` is exactly the "two independent writes, resolve a conflict" signal (a Dynamo sibling, an OR-Set add-vs-remove). | 8 JUnit tests (Lamport monotonic + receive-advances-past-both + a→b ⇒ L(a)&lt;L(b); vector EQUAL / causal-chain BEFORE+AFTER / independent-events CONCURRENT / element-wise-max merge / unknown node = 0). Standalone JDK-17 harness confirmed each path before CI: Lamport 1,2 then receive→11; vector BEFORE/AFTER/CONCURRENT/EQUAL correct; merge `{n1=2,n2=1,n3=1}`. |

Walk 164 lesson: the value of the vector clock is entirely in the one answer the cheaper tool can't give — `CONCURRENT`. A Lamport clock will happily hand back "a &lt; b" for two events that never influenced each other, and a system that treats that as "a caused b" silently drops conflicts (last-writer-wins when it should have kept a sibling). So when you reach for an ordering primitive, the real question is "do I need to *detect* concurrency or just *break ties*?" — tie-breaks take the one-integer Lamport clock, conflict detection needs the per-node vector, and conflating them is a correctness bug that only shows up under genuine concurrency, exactly when it's expensive. The module documents that choice rather than just shipping both.

## Walk 165: CuckooFilter added to shopflow-sketch — membership you can delete from (build, not a bug) (Nov 27, 2026)

Fourth autonomous build iteration, filling a gap inside the membership family: `BloomFilter` can't delete and `CountingBloomFilter` can but costs a counter per slot — the cuckoo filter deletes in less space with cache-friendly two-bucket lookups. (Added to the existing `shopflow-sketch` module — no reactor change — after learning from Walks 163/164 that pushing a new commit before CI finishes just *cancels* the previous run's image jobs via the concurrency group; so this one was fully built + harnessed locally and pushed only once the prior run went green.)

| Added | What it buys | How it's verified |
|---|---|---|
| `CuckooFilter` (pure Java, `shopflow-sketch`) — `create(capacity[, Random])`, `add`, `mightContain`, `remove`, `size`. Stores an 8-bit fingerprint in one of two buckets (size 4); the **partial-key** trick makes the alternate bucket `i2 = i1 XOR hash(fp)` — XOR-reversible, so a cuckoo eviction relocates a fingerprint to its other bucket without the original key. `add` returns `false` (not corruption) when a kick chain exceeds 500 — the "size up" signal. | Approximate set membership **with delete**, which a Bloom filter cannot do, in less space than a counting Bloom at the same false-positive rate, and with only two (cache-local) bucket reads per lookup. Fits a "seen recently, and expire it" gate — session/dedup windows where entries must leave again — an upgrade over the Bloom cache-penetration gate that can only grow. | 6 JUnit tests (no false negatives over 5000 inserts; FP rate &lt; 5%; remove makes absent + a second remove is false; removing one of two identical inserts leaves the other; size tracks add/remove; non-positive capacity rejected). Standalone JDK-17 harness: 5000/5000 inserted + all found (no false-neg), FP rate **0.0102**, remove→absent, dup-safe, ~1987 inserts before the first `add()=false` near capacity. |

Walk 165 lesson: two process lessons as much as an algorithm one. (1) The partial-key cuckoo trick is the whole reason a *filter* (fingerprints only, no keys) can still cuckoo-hash — and it only works because `(i XOR h) XOR h = i`, so the test that matters is "insert past the happy path until eviction chains actually run, then confirm no false negatives", not a couple of adds. (2) Don't out-run your own CI: rapid successive pushes to one branch cancel each other's jobs under the Actions concurrency group, so "commit each iteration" has to mean "commit when the previous run is green", which is also just honest — you haven't really finished an iteration until its CI proves it.

## Walk 166: GCRA added to shopflow-ratelimit — the token bucket as one timestamp (build, not a bug) (Nov 27, 2026)

Fifth autonomous build iteration. The ratelimit module had five algorithms but not **GCRA** (the Generic Cell Rate Algorithm) — the token bucket's identical twin computed from the other direction: instead of a token count that refills, it stores a single timestamp (the Theoretical Arrival Time) and allows a request iff the projected arrival sits no more than a full bucket ahead of now. Wired it in as a first-class, configurable algorithm on BOTH backends (local + Redis), not a bolt-on.

| Added | What it buys | How it's verified |
|---|---|---|
| `GcraLimiter` (local, `implements RateLimiter`): `T = 1000/rate`, allow iff `newTat − now ≤ capacity·T` where `newTat = max(storedTat, now) + permits·T`; on allow store `newTat`, on deny the overflow `(newTat−now) − capacity·T` is the exact `Retry-After`. Wired into the `RateLimitAlgorithm` enum, `RateLimiterFactory.local`, `RateLimitProperties.toRule` (bucket params), and the Redis path (`RedisRateLimiter` + a new `gcra.lua` mirroring the Java, returning the same `{allowed, remaining, retryMs}` shape). | Same burst-to-capacity behaviour as a token bucket, but **O(1) state = one `long`** (no token count, no `lastRefill`), and "decide + update" is a single compare-and-set of that timestamp — which is exactly why it's the algorithm of choice for a **single-key distributed** limiter (redis-cell's `CL.THROTTLE`). It also yields an exact `Retry-After` for free. Completes the rate-limit module's algorithm family. | 2 new JUnit tests in `RateLimiterLocalTest` (bursts to exactly capacity then paces at the rate — same shape as the token-bucket test; denied result carries an exact 1000 ms `Retry-After`). Standalone JDK-17 harness: cap-3 → `TTTF` then `+1s TF`, cap-1 denied `retryMs=1000`, cap-5 first allow `remaining=4/limit=5`. The `gcra.lua` runs against real Redis in integration (same unit-test status as the other five scripts). |

Walk 166 lesson: "we already have a token bucket, why add GCRA?" is the wrong question — they're the same *policy* but different *representations*, and the representation is the point. A token bucket needs two fields (tokens, lastRefill) and a read-modify-write to update both; GCRA needs one timestamp and a single CAS, which is the difference between "awkward to make atomic across a cluster" and "one Redis key, done". Choosing a data structure for how it *updates under concurrency*, not just what it computes, is the actual engineering — and wiring the new algorithm through every layer (enum, factory, properties, both backends) rather than bolting on a parallel path is what keeps "configurable algorithm" an honest claim instead of a lie with an asterisk.

## Walk 167: new module shopflow-histogram — DDSketch streaming quantiles (build, not a bug) (Nov 27, 2026)

Sixth autonomous build iteration. The concept libs answered membership / frequency / cardinality over a stream, but not its **distribution** — "what's my p99?" — which is the question latency SLOs live on. Added `shopflow-histogram` (registered in the parent reactor) with DDSketch (Masson, Rim & Lee, VLDB 2019), confirming its formulas against the paper before writing.

| Added | What it buys | How it's verified |
|---|---|---|
| `DDSketch` (pure Java) — `create(alpha)`, `add`, `quantile(q)`, `mergeFrom`, `count`, `relativeError`. `γ = (1+α)/(1−α)`; value `x` → bucket `⌈log_γ x⌉`; quantile returns the bucket's geometric midpoint `2γ^i/(γ+1)`, accurate to `(γ−1)/(γ+1) = α`. A `TreeMap<index,count>` is the only state; dedicated zero counter; negatives rejected. | Streaming quantiles (p50/p99/p999) in memory = number of distinct buckets (log in the value range), not stream length, with a **relative**-error guarantee: p99 within α whether it's 8 ms or 8 s — which matches how SLOs are written ("p99 &lt; 200 ms" is a percentage world), unlike fixed-width buckets that are too coarse for the fast path or waste resolution on the tail. **Mergeable** (add per-bucket counts) → a global p99 across shards with no raw samples shipped. | 6 JUnit tests (1..100000 quantiles within the α bound at p50/p90/p99/p999; same % accuracy at both ends of a 1000× range; zeros handled; merge of two halves; reports α + count; rejects bad α / negative / out-of-range q / empty query). Standalone JDK-17 harness: p50=49529 (0.94%), p90=90249 (0.28%), p99=99741 (0.75%); wide-range p25=5.05 / p75=4919; zeros p25=0; merge count=100000, p99≈99741. |

Walk 167 lesson: the accuracy MODEL is a design decision, not a tuning knob. A fixed-bucket histogram asks you to guess the latency range up front and then is wrong at the ends; DDSketch picks *relative* error precisely because latency spans orders of magnitude and SLOs are phrased as percentages — so the structure's error profile matches the question. That's the recurring theme across these sketch iterations (Count-Min never-underestimates, Bloom no-false-negatives, HLL ±relative, DDSketch relative-at-every-scale): for an approximate structure, **which direction and shape the error takes is the whole engineering choice**, and the test must pin that profile (here: accuracy at both ends of a wide range), not just a happy-path median.

## Walk 168: BoundedLoadHashRing added to shopflow-balance — consistent hashing that's also fair (build, not a bug) (Nov 27, 2026)

Seventh autonomous build iteration. `shopflow-balance` had `HashRing` (minimal movement) and `RendezvousHash`, but neither bounds a node's LOAD — a hot key range can pile onto one node while a neighbour idles. Added Google's "Consistent Hashing with Bounded Loads" (2016; HAProxy/Vimeo).

| Added | What it buys | How it's verified |
|---|---|---|
| `BoundedLoadHashRing<N>` (`shopflow-balance`, pure Java) — `addNode`, `assign(key)`, `release(key)`, `load(node)`. Places a key at the first clockwise node like normal consistent hashing, but if that node is at `cap = ceil((1+ε)·total / nodes)` it continues clockwise to the next node with room; stateful (tracks each key's assignment so it can enforce the cap and free a slot on `release`). | Consistent hashing's ~1/N movement on a node change **plus** a hard fairness bound: no node holds more than `(1+ε)·average`. Smaller ε = tighter balance, more keys bumped off their first choice. Unlike the stateless `HashRing.route`, this models routing live requests/connections to backends where you also want no backend overloaded. | 5 JUnit tests (no node exceeds the cap over 300 keys; `assign` idempotent + stable per key; `release` frees capacity; tighter ε still respects its cap; bad args / empty ring rejected). Standalone JDK-17 harness: 3 nodes, ε=0.25, 300 keys → cap 125, loads 86/111/103 (all ≤ cap, sum 300); idempotent; release 2→1. |

Walk 168 lesson: consistent hashing's famous property (minimal movement) and fairness (bounded load) are *different* guarantees, and plain hashing gives only the first. The bounded-load variant shows the general move — keep the cheap structure, add the smallest stateful overlay (a per-node counter + a cap check during the clockwise walk) that buys the second guarantee without giving up the first. The test that matters isn't "keys get assigned" but "the cap is never exceeded under skew", because the whole value is the bound, and a bound you don't assert is a bound you don't have.

## Walk 169: MaglevHash added to shopflow-balance — even-load, O(1)-lookup consistent hashing (build, not a bug) (Nov 27, 2026)

Eighth autonomous build iteration, completing the consistent-hashing family. `HashRing`/`RendezvousHash` give minimal movement but uneven load + O(log n)/O(n) lookup; `BoundedLoadHashRing` caps load but is stateful. Maglev (Google, NSDI 2016 — the hash in Google's L4 LB and in Envoy) is the fourth corner: near-perfectly even load AND O(1) lookup from a precomputed table.

| Added | What it buys | How it's verified |
|---|---|---|
| `MaglevHash<N>` (`shopflow-balance`, pure Java, immutable) — builds a prime-size (default 65537) lookup table: each backend gets a permutation from `offset = h1(node) % M`, `skip = h2(node) % (M-1) + 1`, `perm[j] = (offset + j·skip) % M` (prime M ⇒ skip coprime ⇒ every slot visited); backends round-robin claim their next free preferred slot until the table is full. `lookup(key) = table[hash(key) % M]`. | Near-perfectly even load (every backend owns ~M/N slots, even to ±1) **and** O(1) routing — a single array read, vs a ring's O(log n) tree walk. Removing a backend reshuffles only ~1/N of the table (a touch above a ring's strict minimum), rebuilt on membership change — the right trade for a *stateless L4 balancer* that regenerates its table and wants constant-time routing with no hot backend. | 4 JUnit tests (100k keys within ±10% of ideal across 5 backends; lookup stable per key; removing a backend moves &lt;30% of keys; non-prime / too-small size / empty rejected). Standalone JDK-17 harness: 5 backends → counts 19726/20104/20095/19845/20230 (ideal 20000, all within ±1.5%); removing one backend moved **20.3%** of keys (≈ its 1/5 share; mod-N would move ~100%); lookup stable; M=65537. |

Walk 169 lesson: there is no single "best" consistent hash — each point on the design space trades movement, load evenness, lookup cost and statefulness differently, and the four now in this module map the corners: ring (minimal movement, needs vnodes, O(log n)), rendezvous (minimal movement, naturally even, O(n)), bounded-load (hard fairness cap, stateful), Maglev (even + O(1), slightly-above-minimal movement, immutable table). The engineering isn't "implement consistent hashing", it's knowing which property your caller actually needs — a sharded cache wants minimal movement, a stateless L4 balancer wants even load + O(1), and picking Maglev for the cache or the ring for the L4 balancer would be the real mistake. The harness proof that matters is the *disruption measurement* (20.3% ≈ 1/N), because the whole reason to use any of these over `hash % N` is that number.

## Walk 170: HybridLogicalClock added to shopflow-clock — physical-ish time that's also causal (build, not a bug) (Nov 27, 2026)

Ninth autonomous build iteration, completing the clock module. Lamport gives a logical total order (meaningless in seconds, can't detect concurrency); Vector detects concurrency (but grows per node, no wall-clock meaning). HLC (Kulkarni, Demirbas et al., 2014 — CockroachDB / YugabyteDB) is the third point: a compact total order that stays close to wall-clock time AND preserves causality across clock skew.

| Added | What it buys | How it's verified |
|---|---|---|
| `HybridLogicalClock` (`shopflow-clock`, pure Java, injectable physical clock) — state `(l, c)`: `now()` (local/send) sets `l = max(l, pt)`, `c++` if physical time didn't advance `l` else `c = 0`; `update(msg)` (receive) sets `l = max(l, msg.l, pt)` and `c` so the result strictly dominates both local state and the message. `Timestamp(logical, counter)` is a `Comparable` total order. | A timestamp within the clock skew of real wall-clock time (human-meaningful, good for "roughly when" and for last-writer-wins) that is ALSO monotonic with causality (`a→b ⇒ HLC(a) < HLC(b)`) even when machines' physical clocks are skewed — the combination a bare physical clock can't give (drift/NTP-jump reorders causal events) and a Lamport clock can't give (its counter means nothing in seconds). Compact: one `(l, c)` pair (real systems pack it into a single int64), no per-node vector. | 5 JUnit tests (successive local events strictly increase, counter climbs under frozen physical time then resets when it advances; `l` never runs behind the wall clock; a receive from a skewed-ahead peer comes out strictly greater — causality across skew; same-`l` receive beats the larger counter). Standalone JDK-17 harness: frozen pt → (1000,0)(1000,1)(1000,2); pt→2000 → (2000,0); recv (5000,7) at pt=1000 → (5000,8) and dominates; same-`l` recv (3000,5) vs local (3000,1) → (3000,6).

Walk 170 lesson: the clock trio is a clean illustration that "what time is it?" has three different right answers in a distributed system. Lamport answers "give me *an* order" (cheap, but the number is meaningless and ties to nothing real); Vector answers "did these actually relate, or were they concurrent?" (precise, but O(nodes) state); HLC answers "give me a total order that's also roughly the wall-clock time and survives skew" (the one a database uses for MVCC/LWW). Shipping all three with the trade-offs documented — rather than one "clock" class — is the teaching: the honest senior answer to "which clock?" is "for what?", and the module now makes that choice concrete instead of abstract.

## Walk 171: new module shopflow-wal — write-ahead log, the durability primitive (build, not a bug) (Nov 27, 2026)

Tenth autonomous build iteration, deliberately diversifying away from more sketches/hashers to a different kind of primitive: durability. A WAL is the pattern under databases, Kafka, and this project's own transactional outbox — so building one in ~150 lines makes the outbox's "why" concrete.

| Added | What it buys | How it's verified |
|---|---|---|
| `WriteAheadLog` (`shopflow-wal`, pure Java `java.nio`, `Closeable`) — `append(payload)` frames `[len][lsn][crc32][payload]`, writes at end, `FileChannel.force` (fsync), returns the LSN; `replay()` reads records in order and **stops at the first torn/CRC-failing frame** (the crash boundary); opening runs recovery — finds that boundary, **truncates the torn tail**, resumes appending; LSNs continue across reopens. CRC32 covers `lsn`+payload. | Durability: a record is on disk before `append` returns, and after a crash you replay the valid prefix — never half-applying the record that was mid-write. The CRC is what catches a *torn* write (right length, wrong bytes) that a short-read check alone would miss; truncating the tail on open makes a crashed append self-heal. This is exactly `shopflow-outbox`'s model (an outbox table is a WAL in a DB), and a DB redo log, and Kafka's partition log — one shape of durability shown in the small. | 4 JUnit tests with a `@TempDir` (append/replay round-trip with LSNs; records survive a reopen and LSNs continue; a torn tail appended after a clean close is discarded on recovery + a fresh append lands cleanly; a flipped byte in a committed record fails its CRC so replay stops there). Standalone JDK-17 harness on a temp file: appends 0/1/2 → replay 3; reopen → replay 3, nextLsn 3, next append = lsn 3; 5 garbage bytes appended → recovery drops them (replay unchanged), fresh append replays back; flip byte@20 → replay 0 (stops at the corrupt first frame). |

Walk 171 lesson: durability is "append-then-fsync, replay the valid prefix" — and the subtle, load-bearing half is *valid prefix*. A naive log replay that trusts whatever bytes are on disk will happily feed a half-written final record into recovery; the CRC per frame plus "stop at the first failure" is what turns "some bytes" into "the records that were actually committed". It's the same lesson as the idempotency and quantile-error walks: the correctness is in the failure/edge path (the torn tail, the replay body, the small-range quantile), not the happy path — so the test that earns its place is the one that corrupts the tail and asserts recovery draws the line in the right place. And naming it next to `shopflow-outbox` is the teaching: the outbox isn't a bespoke trick, it's a WAL wearing a database table.

## Walk 172: AimdConcurrencyLimiter added to shopflow-resilience — a self-tuning concurrency limit (build, not a bug) (Nov 27, 2026)

Eleventh autonomous build iteration, a different *category* again — adaptive control, not a data structure. The module's `Bulkhead` caps concurrency at a hand-tuned `N`; but real capacity moves with load and with a slowing dependency, so a fixed `N` is either wastefully low or dangerously high. AIMD finds it automatically.

| Added | What it buys | How it's verified |
|---|---|---|
| `AimdConcurrencyLimiter` (`shopflow-resilience`, pure Java) — `tryAcquire()` (false = shed, at limit), `onSuccess(rttMillis)`, `onDropped()`. Rule (TCP congestion control): while a completed request is under the latency timeout AND the limit was being pressed (`inflight*2 >= limit`), `limit += 1`; on a slow success (`rtt > timeout`) or a drop, `limit = max(min, limit*backoffRatio)`. Clamped to `[min, max]`. | A concurrency limit that tracks the *real* capacity — it rides just below where latency starts climbing and retreats fast on stress — instead of a fixed `Bulkhead` guess. The additive-up / multiplicative-down asymmetry is the point (like TCP): probe gently so you don't cause the overload, retreat hard so you relieve the downstream now. The "only grow while pressing" guard keeps an idle service from inflating its limit to the max and then admitting a stampede. | 8 JUnit tests (starts at initial; sheds at the limit; healthy pressing load grows it; a slow success backs it off ×backoff; a drop backs it off; clamped at min and max; idle healthy traffic does NOT inflate it; bad config rejected). Standalone JDK-17 harness: pressing+fast 10→21; slow-success/drop 50→25; cap→100; floor→2; idle healthy stays 10. |

Walk 172 lesson: the most interesting number in a resilience config is the one you shouldn't set by hand. A fixed concurrency cap is a guess that's wrong twice — too low wastes a healthy dependency, too high melts a sick one — and the fix isn't a better guess, it's a controller that measures and adjusts. The asymmetry (gentle up, hard down) is the whole design: it encodes "the cost of overshooting is much worse than the cost of under-probing", which is exactly true when overshoot means an outage. And the guard that matters in the tests is the *negative* one — that idle healthy traffic does NOT inflate the limit — because a limiter that quietly ratchets to max while under-used isn't adaptive, it's just a delayed fixed limit that admits a stampede the moment load arrives.

## Walk 173: wove the 11 new technique libs into the interview-notes series — the capstone that serves the actual goal (docs, not a bug) (Nov 27, 2026)

Twelfth autonomous iteration, deliberately NOT a 12th algorithm. Walks 162–172 added a lot of genuinely-new, tested, CI-green systems-technique code (HyperLogLog, CRDTs, Lamport/Vector/HLC clocks, Cuckoo, GCRA, DDSketch, bounded-load + Maglev hashing, WAL, AIMD limiter) — but each lived only in its own README + SELF-WALK. The repo's *purpose* is interview mastery, and none of it was in the interview-notes series Abhishek actually revises from. So this iteration consolidates: a new `docs/interview-notes/13-distributed-systems-primitives.md` mapping each primitive to the interview question it answers, in the series' standard format (concept → where in ShopFlow with module paths → Q&A → common mistake), plus a rapid-fire "how would you…" table, and a `#13` row in the interview-notes README.

| Done | Why it mattered |
|---|---|
| New interview-notes topic 13 covering all 11 new primitives as senior / system-design Q&A, grounded in the real `shopflow-*` module paths; README index row added. | Turns a burst of standalone libraries into *interview-usable* material — the difference between "I wrote a HyperLogLog" and "when you need a distinct-count across shards, here's the mergeable sketch, here's the file, here's the trade-off I'd defend". Without this the code served the goal only accidentally; with it, each module has a question it answers and a one-line map for the rapid-fire round. |

Walk 173 lesson: shipping the artifact isn't finishing the job when the job is *someone learning from it*. Eleven immaculately-tested modules that a candidate can't find or frame are worth less, for this repo's stated goal, than the same modules indexed against the questions they answer. Knowing when to stop adding and start integrating — to make the existing work *legible* rather than pile on more — is itself the senior judgment; "non-stop" doesn't mean "always a new module", it means always moving the actual goal forward, and here the goal was interview readiness, not library count.

## Walk 174: PeakEwmaBalancer added to shopflow-balance — latency-aware load balancing (build, not a bug) (Nov 28, 2026)

Thirteenth autonomous build iteration. Chosen to *complete a concept*, not open a new one: `shopflow-balance` already had P2C, but P2C scores by in-flight **count**, which is blind to a backend that's slow rather than deep (a GC-paused node holding 3 connections looks identical to a healthy one holding 3). PeakEwma (Finagle / Linkerd / Envoy `peak_ewma`) is the production answer — same cheap two-choices sampling, but scored by observed latency. It's the missing peer to Maglev/bounded-load (which pick by *key*): this picks by *health*.

| Added | What it buys | How it's verified |
|---|---|---|
| `PeakEwmaBalancer<N>` (`shopflow-balance`, pure Java) — P2C selection scored by `cost = ewmaRtt · (pending+1)`. The RTT estimate is a *peak* EWMA: a sample higher than the estimate snaps the cost **up instantly**; a lower sample is blended `cost·w + rtt·(1−w)` with `w = exp(−Δt/τ)` and the estimate decays on idle. New backends start at a configurable default RTT. Clock injected (`LongSupplier`) for deterministic tests; `System::nanoTime` in prod. `acquire()` / `complete(node, rttNanos)`. | A balancer that flees a backend which just got *slow*, not just one that's *busy* — count-based P2C/least-connections can't see latency at all. The peak asymmetry (snap up, decay down) encodes "distrust a spike immediately, re-trust a recovery cautiously", which is exactly right when the spike means a degrading node you must shed away from *now*. The default-RTT baseline stops a freshly-added node being flooded before it's proven itself. | 3 JUnit tests + standalone JDK-17 harness (both green): a 500ms spike snaps the estimate straight to 500ms (no smoothing); 10s later a 50ms sample blends down to ~216ms (`500·e⁻¹ + 50·(1−e⁻¹)`), NOT snapped; over 1000 picks across a fast node and a 10×-slower node it steers 745 (~75%, the P2C ceiling for 2 nodes) to the fast one; bad args rejected. |

Walk 174 lesson: "load" is not one number. The whole point of PeakEwma over plain P2C is that **depth (in-flight count) and speed (latency) are different failure signals**, and a balancer that watches only depth is blind to the more dangerous one — a node that's answering slowly is about to answer with errors, and it may be holding *fewer* connections precisely because it's slow to accept them. The design detail that carries the idea is the asymmetry: symmetric smoothing would average a latency spike away over several samples (too slow to react), so you snap up on the bad news and only smooth the good news. Same lesson as Walk 172's AIMD from the other side — overshooting toward a sick dependency costs far more than under-reacting, so the math is deliberately biased to retreat fast.

## Walk 175: PhiAccrualFailureDetector added to shopflow-resilience — suspicion as a number, not a timeout (build, not a bug) (Nov 28, 2026)

Fourteenth autonomous build iteration. The module's `CircuitBreaker` answers "is this dependency sick?" from *my own* calls; this answers its mirror — "is that *peer* alive?" from its **heartbeats** — the failure detector Cassandra / Akka-Pekko / ScyllaDB run for cluster membership (Hayashibara et al. 2004). Chosen as a deliberately distinct *category* (liveness/membership detection), and placed next to the breaker it conceptually pairs with.

| Added | What it buys | How it's verified |
|---|---|---|
| `PhiAccrualFailureDetector` (`shopflow-resilience`, pure Java) — tracks a sliding window of heartbeat inter-arrival times (running mean + variance) and emits a continuous suspicion level `φ = −log10(1 − F(Δt))`, F = normal CDF(μ, σ). Mirrors Akka: logistic approximation of the Gaussian tail (no erf), `minStdDeviation` floor, `acceptableHeartbeatPause` added to the mean, seeded first estimate. Time passed in for determinism. `heartbeat(now)` / `phi(now)` / `isAvailable(now, threshold)`. | Replaces the brittle fixed-timeout liveness check ("no beat for T ms ⇒ dead" — too small convicts a healthy node mid-GC and triggers costly churn, too large hides a real crash, and no single T fits both a quiet LAN and a jittery WAN) with a **gradient** that auto-scales to each peer's own heartbeat regularity: a metronome-steady node is suspected almost the instant it's late, a jittery one is given slack. Thresholding φ cleanly separates *measuring doubt* from *tolerating it* (low threshold = faster detection, more false positives). | 4 JUnit tests + standalone JDK-17 harness (both green): φ=0 before any heartbeat; a steady 1s heartbeat keeps φ=0.301 right on time but drives φ=37.6 when 2s overdue (> convict-at-8); at the *same* 0.5s lateness a tight-σ history gives φ=37.6 (dead) while a loose-σ one gives φ=1.32 (trusted); `acceptableHeartbeatPause=3s` keeps a lenient detector available at 2.5s overdue where a strict one convicts; bad config rejected. |

Walk 175 lesson: a failure detector's job is to turn a binary, badly-conditioned decision into a well-conditioned continuous one, and the key move is that the yardstick is *learned per-peer*, not configured globally. The same 0.5-second delay should mean "dead" for a node that has never once been late and "fine" for one that routinely jitters — a single timeout can't express that, φ does, because σ carries the peer's own history. The two guards that make it usable in production are the unglamorous ones: the σ-floor (without it a perfectly-regular peer has σ→0 and the tail collapses, so one slightly-late beat reads as φ=∞ — certain death from noise) and `acceptableHeartbeatPause` (so an *expected* GC/scheduler pause isn't charged against the node). It's the same asymmetry theme as Walks 172/174 seen once more: tune the thing to not over-react to the common, benign case, because the cost of a false "it's dead" (re-replication, rejoin, churn) is paid constantly, while a real crash is rare.

## Walk 176: CodelQueue added to shopflow-resilience — shed by delay, not by queue length (build, not a bug) (Nov 28, 2026)

Fifteenth autonomous build iteration, closing the overload-control trio in `shopflow-resilience`: `Bulkhead` caps concurrency outright, `AimdConcurrencyLimiter` (Walk 172) *tunes* that cap, and now `CodelQueue` decides *which queued work to give up on* when the cap is still overwhelmed. CoDel (Controlled Delay, Nichols & Jacobson, RFC 8289) — adapted from packets to requests. Control law confirmed verbatim against RFC 8289 §5 before writing.

| Added | What it buys | How it's verified |
|---|---|---|
| `CodelQueue<T>` (`shopflow-resilience`, pure Java) — request-level active-queue management. `offer(req, now)` timestamps; `poll(now)` returns the request to serve **plus the list CoDel shed**. Sheds only once **sojourn time** (how long the head waited) has stayed ≥ `target` (default 5ms) for a full `interval` (default 100ms); then drops on the control law `dropNext = t + interval/√count`, with the RFC's count-resume heuristic on quick re-entry. Time injected for determinism. | Overload shedding that keys off **delay, not queue length** — the bufferbloat insight that length lies (a deep queue draining fast is fine; a short one barely moving is a disaster) and only the user-visible wait matters. The good-queue/standing-queue split means a transient burst is *absorbed* (shed nothing) while a persistent backlog is *attacked* — and shedding those requests fast (503) beats letting them wait behind a standing queue and time out anyway, having consumed capacity for nothing. | 5 JUnit tests + standalone JDK-17 harness (both green): a 10-item burst drained within the interval sheds 0; a 30-item standing queue sheds nothing at 50ms/120ms (armed but inside the interval) but sheds at 160ms and again at ~270ms (control law); after the backlog drains the controller recovers and serves a fresh healthy request without shedding; empty poll returns nothing; bad config rejected. |

Walk 176 lesson: the overload signal you reach for first is usually the wrong one. Queue length is easy to read and intuitive, and it's a trap — it conflates "deep but fast" with "shallow but stuck", and those need opposite responses. CoDel's whole contribution is picking a signal (sojourn time) that *can't* lie about user pain, then adding one more idea on top — that a queue is only bad if it's bad *for a while* — so a healthy burst isn't punished for existing. Note what it does once it decides to shed: it doesn't dump the whole backlog (that just moves the overload to the retry storm), it drops on a `1/√count` schedule that leans in only as long as the pain persists and lets go the moment it doesn't. Same restraint-under-stress discipline as AIMD (Walk 172) and PeakEWMA (Walk 174): react decisively to the dangerous case, but don't over-correct the common benign one. The three now compose — concurrency cap (Bulkhead), self-tuned cap (AIMD), and delay-based shedding of what the cap can't absorb (CoDel).

## Walk 177: new module shopflow-lsm — a log-structured merge-tree, the write-optimised storage engine (build, not a bug) (Nov 28, 2026)

Sixteenth autonomous build iteration, a deliberately new *category* — write-optimised storage, the thing under RocksDB/Cassandra/LevelDB/HBase/Scylla and one of the most-asked backend-interview questions ("how does a DB absorb a million writes/sec?"). Modelled in memory so the algorithm is the focus. Read-path / tombstone / compaction semantics confirmed against the LSM literature before writing.

| Added | What it buys | How it's verified |
|---|---|---|
| New module `shopflow-lsm`: `LsmTree` (pure Java, registered in the parent reactor) — sorted `memtable` → flush to immutable sorted `segments` (newest-first) → size-tiered compaction. `put`/`delete`/`get`/`flush`. Writes append to the memtable; a full memtable flushes sequentially to a new segment; reads check memtable then segments newest→oldest and **stop at the first hit** (tombstone = not-found); `delete` writes a tombstone; compaction merges all segments keeping the newest version per key and **purges tombstones**. | The core intuition every storage-system interview probes: an LSM turns random in-place updates (B-tree) into **sequential appends**, trading write-amplification-later for write-throughput-now; reads pay *read amplification* (a missing key may be sought in every segment — mitigated by a per-segment Bloom filter, exactly `shopflow-sketch`); deletes are **tombstones** whose space is reclaimed only at compaction (Cassandra's "tombstone problem"). Grounds the abstract answer in runnable mechanics with the real trade-offs named. | 6 JUnit tests + standalone JDK-17 harness (both green): memtable overwrite newest-wins + missing empty; a full memtable flushes a segment and reads scan newest→oldest (newer shadows older); delete tombstone shadows an older value until a later write resurrects the key; compaction merges segments keeping the newest version per key; compaction purges tombstones (key fully reclaimed, one segment left); bad config / null args rejected. |

Walk 177 lesson: immutability is what buys the write throughput, and almost every quirk of an LSM is the bill for it. You can't update a segment in place, so an overwrite becomes "write a newer copy and let the read path prefer it" (hence newest-first scan), a delete becomes "write a tombstone" (you can't remove what you can't mutate), and reclaiming the space those superseded copies and tombstones hold becomes a whole separate background job (compaction). Understanding that one constraint — segments are immutable — lets you *derive* the read-amplification, the tombstone problem, and the write-amplification of compaction rather than memorise them, which is exactly what an interviewer is checking. It also shows why the pieces in this repo compose: the Bloom filter (`shopflow-sketch`) that makes the read path affordable and the WAL (`shopflow-wal`) that makes the memtable durable aren't separate trivia — they're the parts an LSM is assembled from.

## Walk 178: new module shopflow-btree — a B+tree, the read-optimised foil to the LSM (build, not a bug) (Nov 28, 2026)

Seventeenth autonomous build iteration, deliberately *completing the pair* opened by Walk 177 rather than opening a new topic: a B+tree is the read-optimised, update-in-place index behind every relational DB (PostgreSQL/InnoDB/Oracle), and "LSM vs B-tree?" is the single most common storage-interview question — now the repo answers it with both, runnable. Leaf-copy-up vs internal-push-up split semantics confirmed against the literature before writing.

| Added | What it buys | How it's verified |
|---|---|---|
| New module `shopflow-btree`: `BPlusTree<K,V>` (pure Java, registered in the parent reactor) — high-fanout index with all values in the leaves, leaves chained for range scans. `put` (descend → insert → cascading splits → root growth), `get`, ordered `range(from,to)` over the leaf chain, simple `delete`. Leaf split **copies** the right half's first key up (stays in the leaf); internal split **pushes** the median up (leaves the child); a root split grows height — balanced without rotations. | The read-side of the storage story: high fanout → height ~log_fanout(n) → a lookup is a few page reads not ~log₂(n) random I/Os (why DBs use it on disk); all-values-in-leaves + a linked leaf chain → cheap ordered range scans (`ORDER BY`/`BETWEEN`). The README's B-tree-vs-LSM table makes the trade explicit (in-place/random-write/1-read-path vs append/sequential-write/read-amp) — exactly what an interviewer wants: *when* to pick which, not just what each is. | 5 JUnit tests + standalone JDK-17 harness (both green): put/get + overwrite-doesn't-grow-size; 20 sequential inserts cascade splits and grow height (to 5 at order 3) while all keys stay findable; 50 **shuffled** inserts still range-scan in sorted order (window, full, empty); delete removes once and leaves the rest + range intact; bad order/null rejected. Harness adds a **2000-key shuffled stress test** verifying a fully ordered 0..1999 scan — strong evidence the splits/routing/leaf-chaining are correct. |

Walk 178 lesson: the deepest version of "know a data structure" is knowing the *workload* it's for, not its mechanics. A B+tree and an LSM are both ordered key-value indexes with the same API; what separates them is that one optimises the read path (one descent, in-place updates) and the other the write path (sequential appends, deferred compaction), and the *entire* design of each falls out of that one choice — the B+tree's high fanout and page-sized nodes exist to make reads shallow on disk, the LSM's segments and tombstones exist to make writes sequential. An interviewer asking "LSM or B-tree?" isn't testing whether you can recite either; they're testing whether you can map a workload (read-heavy OLTP with range scans vs write-heavy ingest/time-series) to the right trade. Building the two side by side, with the comparison table between them, is what turns two structures into one decision you can defend. Same "complete the family, make it legible" instinct as Walks 169 (Maglev completing the hashing four) and 173 (interview-notes consolidation): the value is in the *set* and its map to real choices, not the count.

## Walk 179: wove Walks 174–178 into the interview-notes series — keeping the index in sync (docs, not a bug) (Nov 28, 2026)

Eighteenth autonomous iteration, deliberately a consolidation (the same judgment as Walk 173). Walk 173 mapped the first 11 technique libs into `interview-notes/13`, but the five modules added since (PeakEWMA, φ-accrual, CoDel, LSM, B+tree) were sitting only in their own READMEs — orphaned from the series Abhishek actually revises from, re-opening exactly the gap 173 closed. Rather than add a module #19, this iteration re-syncs the index so every module serves the stated goal.

| Done | Why it mattered |
|---|---|
| Added four sections to `docs/interview-notes/13-distributed-systems-primitives.md` (8 latency-aware balancing/PeakEWMA, 9 φ-accrual failure detection, 10 CoDel overload shedding, 11 LSM-vs-B-tree storage engines), in the series format (concept → ShopFlow module path → Q&A → common mistake), + five rows in the rapid-fire "how would you…" table; broadened the README `#13` index description. | The difference between "I wrote a B+tree" and "ask me LSM-vs-B-tree and I'll map it to the workload and point at both in my repo". The code only serves the interview goal once it's framed as the question it answers; five modules were accidentally-useful at best until indexed. Keeps the Walk-173 invariant alive: when you add technique libs, the interview index is part of "done", not a later chore. |

Walk 179 lesson: consolidation isn't a one-off — it's a standing debt that every new module re-incurs. Walk 173 "finished" the integration, then Walks 174–178 silently un-finished it, because the series doesn't update itself. The discipline worth keeping is treating the interview-notes entry as part of a build walk's definition of done (like the README and the STATE sync), so the index never drifts more than one batch behind the code. "Non-stop iteration" has to include non-stop *integration*, or the pile of modules quietly stops serving the one goal the repo exists for. Noting this as a process rule: a new `shopflow-*` technique module should land its interview-notes mapping in the same walk, not wait for a sweep.

## Walk 180: new module shopflow-mvcc — snapshot isolation, the concurrency layer above storage (build, not a bug) (Nov 28, 2026)

Nineteenth autonomous build iteration, deliberately building *up* from the storage engines (Walks 177/178): MVCC/snapshot isolation is the transaction-concurrency layer above a B-tree/LSM, one of the deepest interview areas, and until now present in the repo only as comprehension notes + the ledger's `@Version`. First iteration to follow the Walk-179 process rule — its interview-notes mapping (topic 13 §12) landed in *this same walk*. SI semantics (snapshot read, first-committer-wins, write-skew) confirmed against the literature before writing.

| Added | What it buys | How it's verified |
|---|---|---|
| New module `shopflow-mvcc`: `MvccStore<K,V>` (pure Java, registered in the parent reactor) — `begin()` captures a start timestamp; `get` reads the version committed as of that timestamp (read-your-writes for its own buffered writes); `put`/`delete` buffer locally; `commit()` installs them under **first-committer-wins** (abort if any written key got a newer committed version since start); `rollback()`. Logical-counter timestamps for determinism. | The two rules that define snapshot isolation made runnable — readers never block writers (multiversion), and lost updates are prevented (first-committer-wins) — plus the crucial negative result: SI is **not serializable**, and the write-skew demo shows why (disjoint write-sets slip past the conflict check). Makes the model the services already lean on explicit: `@Version` optimistic locking *is* row-level first-committer-wins, and a failed `commit()` is the retry-the-transaction loop. Composes with `shopflow-lsm`/`shopflow-btree` for a top-to-bottom transactional-store story. | 6 JUnit tests + standalone JDK-17 harness (both green): stable snapshot read across a later commit; read-your-writes (others don't); first-committer-wins aborts a concurrent same-key write; disjoint-key writes both commit; **snapshot isolation permits write skew** (on-call-doctors invariant broken); delete is a snapshot tombstone (gone for new txns, visible in an older snapshot) + rollback discards + use-after-finish rejected. |

Walk 180 lesson: the most valuable thing to understand about an isolation level is precisely what it *fails* to prevent, and SI is the cleanest example — it stops lost updates but allows write skew, and a candidate who can produce the on-call-doctors counterexample on demand understands it at a level reciting "readers don't block writers" never reaches. The implementation makes the boundary concrete: first-committer-wins checks only the *write-set*, so the anomaly isn't an accident to be patched, it's a direct consequence of where the check looks — which is exactly why serializable-SI has to add *read*-set tracking on top rather than tweak the write check. Building it also retired a loop in the repo's own story: the ledger's `@Version` retries and the order/inventory races the earlier self-walks fixed are all this one model at row granularity, and now there's a runnable version to point at. And it's the first module to honour the Walk-179 rule — the interview-notes mapping shipped in the same commit, so the index didn't drift even by one.

## Walk 181: new module shopflow-2pl — two-phase locking, the pessimistic foil to MVCC (build, not a bug) (Nov 28, 2026)

Twentieth autonomous build iteration, completing the concurrency-control *pair* opened by Walk 180 exactly as B+tree (178) completed the storage pair for LSM (177): MVCC/SI is optimistic, two-phase locking is pessimistic, and "optimistic vs pessimistic — which and when?" is the concurrency-control dichotomy every senior DB interview walks through. Interview-notes mapping (topic 13 §13) landed same-walk. Lock-compatibility, 2PL phases, and wait-for-graph deadlock detection confirmed against the literature before writing.

| Added | What it buys | How it's verified |
|---|---|---|
| New module `shopflow-2pl`: `LockManager<T,K>` (pure Java, registered in the parent reactor) — shared/exclusive locks with the S/X compatibility matrix (only S/S compatible), S→X upgrade when sole holder, strong-strict semantics (hold to `release` = commit/abort), and **wait-for-graph deadlock detection** (`deadlock()`/`deadlockVictim()` via DFS cycle detection). Non-blocking `lock()` returns GRANTED/BLOCKED for deterministic testing. | The pessimistic half of the concurrency story made runnable, and the sharpest possible contrast with `shopflow-mvcc`: 2PL takes *read* (shared) locks too, so the read-write conflict that SI's write-set-only check misses becomes a block — which is *why* 2PL is serializable and SI isn't. The README's optimistic-vs-pessimistic table turns it into a when-to-use decision (high contention → 2PL/blocking; read-heavy → SI). Grounds Postgres `SERIALIZABLE`/`SELECT … FOR UPDATE` and the "deadlock detected" error. Kept distinct from `shopflow-lock` (distributed mutex) explicitly. | 6 JUnit tests + standalone JDK-17 harness (both green): S/S compatible but S/X and X/X conflict; S→X upgrade only when alone; releasing a holder unblocks the waiter; a wait-for **cycle is detected** and clears on victim release; the **exact doctors interleaving that write-skews under SI deadlocks under 2PL** (so 2PL serializes it); null args rejected. |

Walk 181 lesson: the two ways to make concurrency correct are the same choice as everywhere else in this run — pay now or pay later. 2PL pays *up front* (block before you touch, so conflicts can't happen), MVCC/SI pays *at the end* (run freely, detect at commit) — the identical pessimistic/optimistic axis as B-tree-vs-LSM (update-in-place vs append-then-compact). Seeing the pair side by side makes the "which?" answer fall out of the *workload*: high contention wastes optimistic retries, so lock; low contention wastes pessimistic blocking, so version. And the reason to build 2PL right after MVCC rather than something unrelated is that the contrast is the lesson — the single schedule that write-skews under one and deadlocks under the other teaches more about both than either in isolation, which is the same "value is in the set, not the count" instinct as Walks 169/173/178.

## Walk 182: new module shopflow-2pc — two-phase commit, and why ShopFlow runs a saga instead (build, not a bug) (Nov 28, 2026)

Twenty-first autonomous build iteration, extending the transactions theme from *local* (MVCC/2PL, Walks 180/181) to *distributed*: two-phase commit is the textbook atomic-commit protocol, and "why not 2PC across microservices?" is a staple interview question the repo already answers *implicitly* with its Kafka saga — this makes the comparison explicit and runnable. Interview-notes mapping (topic 13 §14) landed same-walk. Protocol + the blocking problem confirmed against the literature before writing.

| Added | What it buys | How it's verified |
|---|---|---|
| New module `shopflow-2pc`: `TwoPhaseCommit` (pure Java, registered in the parent reactor) — `execute` (prepare-all → commit iff all YES else abort), and `prepare`/`decide` exposed separately so the **in-doubt blocking problem** can be observed (coordinator "crashes" between the phases → prepared participants stuck). `Participant` interface (prepare/commit/abort), `Vote`, `Decision`. | The distributed-transaction baseline the services are measured against — and the *reason* ShopFlow uses a saga + transactional outbox instead. The README's 2PC-vs-saga table makes the trade a decision: 2PC = atomic + isolated but a blocking coordinator SPOF (short txns, one trust domain); saga = non-blocking + available but eventually-consistent with no isolation and compensations to write (long-running cross-service). Grounds the order→inventory→payment saga, the outbox, and "why not XA?" in one place. | 4 JUnit tests + standalone JDK-17 harness (both green): all-YES commits everyone; any-NO aborts everyone including those that had prepared; the **blocking problem** — after phase 1 participants sit PREPARED/in-doubt until a decision arrives, then `decide` resolves them (recovery); null args rejected. |

Walk 182 lesson: the most useful thing a protocol teaches is sometimes why you'd *refuse* to use it. 2PC is correct and simple, and a junior answer stops there; the senior answer is that its correctness is bought with a blocking coordinator, and across services that single property is disqualifying — which is the entire motivation for the saga + outbox the repo already runs. Building the thing you rejected, next to the thing you chose, is what lets you defend the choice instead of just asserting it: the saga isn't "the easy option", it's the deliberate trade of isolation for availability, and you can only say that convincingly if you can show what the isolated option would have cost (a prepared participant holding locks while the coordinator is gone). That closes the transactions arc — single-node optimistic (MVCC) and pessimistic (2PL), then distributed atomic (2PC) vs the saga ShopFlow runs — as one connected story in interview-notes 13, not four loose modules.

## Walk 183: new module shopflow-search — an inverted index for product search (build, not a bug) (Nov 28, 2026)

Twenty-second autonomous build iteration, a deliberate *pivot* out of the storage/transactions territory (which was thoroughly covered) into a fresh category grounded in ShopFlow being e-commerce: full-text product search. The inverted index + TF-IDF is the "how does search / Elasticsearch work?" interview staple. Interview-notes mapping (topic 13 §15) landed same-walk. TF-IDF/BM25 ranking confirmed against the IR literature before writing.

| Added | What it buys | How it's verified |
|---|---|---|
| New module `shopflow-search`: `InvertedIndex` (pure Java, registered in the parent reactor) — tokenise → `term → postings(doc, tf)`; `searchAll` (boolean AND via shortest-first postings intersection); `search` (ranked, TF-IDF `tf·log(N/df)` summed over query terms, ties by docId); `index`/`remove` with replace semantics; `docFrequency`/`documentCount`. | The product-search box of an e-commerce catalog, and the Lucene/Elasticsearch data structure, made runnable. Teaches *why* inverted (term-membership is O(matching docs), not O(catalog)), how relevance works (TF rewards repetition, IDF discounts corpus-common words so "the"/"sale" self-cancel with no stop-word list), and the BM25 refinement (tf saturation + length normalisation) production uses. Connects back to the storage modules: a search index is immutable segments that *merge* (= `shopflow-lsm` compaction) with sorted postings (= `shopflow-skiplist`). | 7 JUnit tests + standalone JDK-17 harness (both green, exact TF-IDF scores checked): term frequency ranks a heavier mention higher (shoes → p2 before p1); multi-term sums tf·idf (p2 > p1 > p3) + unknown term empty; boolean AND intersects (missing term → none); a term in **every** doc has **zero idf**; df/count tracked; re-index replaces + remove deletes; null args rejected. |

Walk 183 lesson: IDF is the quietly profound half of search — the structure (inverted index) is the obvious part everyone can describe, but the insight that makes results *relevant* is that a word's value is inversely proportional to how common it is, so the ranking math discards noise words on its own rather than by a hand-maintained stop-list. That's the same "let the measure do the work" idea as φ-accrual's per-peer σ (Walk 175) and DDSketch's relative error (Walk 167): don't hard-code what's important, derive it from the data's own distribution. Pivoting here was also a conscious scope call — the storage/transaction arc was complete, and a 23rd module in that same territory would have been incremental, whereas search is a distinct, e-commerce-grounded capability the repo's domain actually implies. Breadth across the *kinds* of problem a backend engineer meets beats depth piled on one kind the catalog already covers well.

## Walk 184: Autocomplete (trie) added to shopflow-search — search-as-you-type (build, not a bug) (Nov 28, 2026)

Twenty-third autonomous build iteration, extending Walk 183's search module *in place* rather than spinning a new one: autocomplete/typeahead is the same feature family as the inverted index (the search box's two halves — "suggest as I type" and "match when I submit"), so it belongs in `shopflow-search`. A conscious anti-sprawl choice. Trie + top-k is elementary CS with no contested formula, so (honestly) no web-confirm step was needed here, unlike the BM25/HLL/φ constants earlier walks did verify.

| Added | What it buys | How it's verified |
|---|---|---|
| `Autocomplete` (`shopflow-search`, pure Java) — a **trie** (prefix tree): `add(term, weight)`, `complete(prefix, k)` returning the top-k completions by descending weight (ties by term). Walk to the prefix node is O(prefix length); completions hang beneath it independent of dictionary size. | The typeahead box of a product search, and the "design autocomplete" interview question, made runnable. Teaches why a trie (not a hash map, which can't do prefixes, nor a scan at O(terms)/keystroke) and that ranking by a **weight** (popularity/sales) beats alphabetical — with the production optimisation named (precompute top-k at each node → O(prefix + k) per keystroke, no subtree walk). Pairs with the inverted index as the two halves of search. | 7 JUnit tests + standalone JDK-17 harness (both green): completions ranked by weight; top-k limiting; a full word is a prefix of itself; unknown prefix empty; re-adding updates weight without growing size; ties break by term (stable); bad args rejected. |

Walk 184 lesson: the module boundary is a design decision, not a reflex. Every previous build walk added a new `shopflow-*` module, but autocomplete isn't a new *concept area* — it's the other half of the search box, and splitting it off would have fragmented one feature across two modules for no gain. Grouping it with the inverted index keeps "search" as one coherent, navigable unit, which is better for someone revising from the repo than a longer module list. The small technical point worth keeping is the same one search taught: the structure (trie) is the obvious part, but the product-quality answer is the *ranking* — a prefix match sorted alphabetically is useless, a prefix match sorted by what people actually buy is the feature — so once again the value is in deriving importance from the data (weights), not in the lookup mechanism alone.

## Walk 185: new module shopflow-raft — Raft leader election (build, not a bug) (Nov 28, 2026)

Twenty-fourth autonomous build iteration, finally taking on consensus — the category I'd deliberately deferred until I could do it *faithfully*. Scoped to Raft's **election-safety core** (terms, RequestVote, majority, step-down), honestly excluding log replication, so the model stays correct and testable rather than a half-right consensus (which would violate "never manufacture"). Grounded in a real repo problem: the ledger/order reconcilers fire on every pod and race (Walks 53/138) — "run on exactly one pod" is a leader-election problem. Election rules confirmed against the Raft literature before writing.

| Added | What it buys | How it's verified |
|---|---|---|
| New module `shopflow-raft`: `RaftCluster` (pure Java, deterministic, registered in the parent reactor) — `becomeCandidate` (term++, self-vote), `requestVote` (grant iff not stale and not already voted elsewhere this term; step down on a higher term), `isMajority`, `winElection`, `elect` (convenience uncontested run), `leaderOf` (enforces safety — throws if two leaders share a term). No timers/network; the caller decides who campaigns. | The "how does exactly one leader get chosen?" answer — the model behind a k8s `Lease`/etcd leader and the run-on-one-pod scheduler the reconcilers need. Teaches the safety argument you can *derive* (majority + one-vote-per-term ⇒ ≤1 leader/term, because two majorities must share a voter who voted once), why split votes need a *randomized* timeout, and how election differs from a lock (`shopflow-lock`) and a clock (`shopflow-clock`). Rounds out a distributed-coordination trio: who decides / who holds / what order. | 7 JUnit tests + standalone JDK-17 harness (both green): uncontested candidate wins + followers adopt the term; at-most-one-vote-per-term (same candidate idempotent, different denied); one-vote+majority ⇒ one leader/term (safety); split vote elects no one until a higher term; a higher term steps a leader down; stale request rejected; bad args rejected. |

Walk 185 lesson: the honest scope is part of the correctness. Consensus is where it's tempting to hand-wave a "good enough" implementation, but a leader-election that's subtly wrong (elects two leaders under some interleaving) is worse than none — it teaches a false model and would fail the one property that matters. So I built exactly the part I could prove (election safety) and said plainly what I left out (log replication), rather than gesture at full Raft. The deeper idea the module makes concrete is *quorum intersection*: safety isn't enforced by a clever message, it's a counting argument — any two majorities overlap, so a single once-per-term vote is enough to forbid two leaders. That's the same shape as why a minority partition can't elect a leader (split-brain prevention), and it's why "just use a lock key" or "newest timestamp wins" are the classic wrong answers. Deferring this until I could do it right, rather than slotting a shaky version in earlier for module count, is the "never manufacture" rule applied to scope, not just to findings.

## Walk 186: new module shopflow-quorum — tunable quorum consistency (build, not a bug) (Nov 28, 2026)

Twenty-fifth autonomous build iteration, the capstone of the consistency theme: Dynamo-style tunable quorums fill the *middle* of a spectrum the repo now spans end to end — strong single-leader consensus (`shopflow-raft`), tunable quorums (this), always-converge eventual (`shopflow-crdt`). Interview-notes mapping (topic 13 §17) landed same-walk. `R+W>N` and the `W>N/2` / sloppy-quorum nuances confirmed against the Dynamo/Cassandra literature before writing.

| Added | What it buys | How it's verified |
|---|---|---|
| New module `shopflow-quorum`: `QuorumStore` (pure Java, registered in the parent reactor) — N replicas each holding (value, version); `write` applies to a W-quorum, `read` gathers an R-quorum and returns the highest version, with **read-repair** of stale replicas in the read set; `isStronglyConsistent()` = `R+W>N`. Quorum membership fixed deterministically (write = first W, read = last R) so a prefix and suffix overlap *iff* `W+R>N` — the rule is directly observable. | The "how consistent does this read need to be?" dial, and the quorum-intersection intuition made concrete: `R+W>N` ⇒ read and write sets share a replica ⇒ read sees the latest write — the *same counting argument* as Raft's one-leader-per-term, now applied to replicated reads. Teaches the standard tunings ((3,2,2) default, read-all vs write-all), `W>N/2` for concurrent writes, and sloppy quorum as the explicit CAP trade. Completes the spectrum story for interviews. | 5 JUnit tests + standalone JDK-17 harness (both green): `R+W>N` reads see the latest write across successive writes; `R+W≤N` misses a committed write (no overlap); read-repair heals a stale replica; strong-consistency is the arithmetic regardless of the read-all/write-all split; bad config/null rejected. |

Walk 186 lesson: three different-looking mechanisms in this run turned out to be the same idea. Raft's election safety, 2PC's all-or-nothing, and quorum reads all rest on **quorum intersection** — any two majorities (or an R-set and a W-set with R+W>N) must share a member, and that shared member carries the truth (one vote, one decision, the latest version). Seeing that a leader election, an atomic commit, and a tunable read are the same counting argument wearing different clothes is exactly the kind of connective understanding that separates "I memorised Dynamo's R+W>N" from "I can derive why it works and relate it to consensus". That's why building the consistency spectrum as a *set* — strong/tunable/eventual, Raft/quorum/CRDT — is worth more than any one module: the interview value is in being able to place a new system on the spectrum and say which knob it turned, and that only comes from having the whole axis in front of you.

## Walk 187: interview-notes 14 — system-design synthesis, composing the primitives (docs, not a bug) (Nov 28, 2026)

Twenty-sixth autonomous iteration, a deliberate shift in *kind*. After 25 build walks the `shopflow-*` concept-library space is saturated for interview prep (data structures, the full consistency/consensus/replication spectrum, storage, transactions, search, resilience, rate-limiting, hashing, clocks, CRDTs, WAL, merkle, streaming) — a 27th primitive would be incremental, and none is both distinct and domain-grounded. The higher-leverage move is the synthesis layer that makes the library *usable* in the design round.

| Done | Why it mattered |
|---|---|
| New `docs/interview-notes/14-system-design-compositions.md`: five classic design questions (distributed rate limiter, URL shortener / id-at-scale, news feed + trending, product search + autocomplete, payment ledger) each answered by **composing** the modules — which primitive for which box, the file to point at, and the trade-off to defend — plus a meta-pattern (money-vs-soft / read-vs-write / exact-vs-approximate). README index row #14. | Topic 13 maps primitive → question *in isolation*; the design round asks the inverse — *given a product, which primitives combine and what do you trade?* This is the layer that turns 26 tested modules into "here's how I'd answer 'design a news feed' using my own code", which is the repo's actual goal (king at interviews). Without it the library is a pile of parts; with it, it's a design vocabulary. |

Walk 187 lesson: there's a point where the most valuable thing you can build is not another part but the thing that makes the existing parts *compose in someone's head*. The primitives were already individually strong and individually indexed; what a design interview actually tests is whether you can assemble them under constraints you elicited (scale, read:write, consistency, latency) — and that skill needs a worked example, not another library. Recognising saturation and switching from accumulation to synthesis is the same judgment as Walks 173/179 (consolidate the index) and 178/184 (complete a pair rather than sprawl), one level up: the collection's value is now unlocked by *connective tissue*, and "non-stop iteration" has to mean advancing the goal (interview readiness), which at this stage means teaching the library to work together — not padding the module count. Honest note recorded for whoever runs the next walk: the primitive catalogue is effectively complete; further walks should prefer synthesis, applied scenarios, or the repo's DevOps half over new standalone concept modules, unless a genuinely distinct and domain-grounded one appears.

## Walk 188: new module shopflow-idempotency — exactly-once effect via idempotency keys (build, not a bug) (Nov 28, 2026)

Twenty-seventh autonomous build iteration — and a case of the exception in Walk 187's own scope note ("unless a genuinely distinct and domain-grounded one appears"). Idempotency is a pattern the services *depend on* (Walks 45, 161) but had never isolated as a teachable lib, and "design an idempotent / exactly-once API" is a top interview question — so it clears the bar for a new module rather than being incremental. Semantics were already researched at Walk 161 (Stripe-style), so no new web-confirm; noted honestly.

| Added | What it buys | How it's verified |
|---|---|---|
| New module `shopflow-idempotency`: `IdempotencyStore<R>` (pure Java, injected clock, registered in the parent reactor) — `execute(key[, fingerprint], operation)` runs the operation once per key (new→run+cache), **replays** the cached result on retry (done), **rejects** a concurrent duplicate (in-progress → `ConflictException`), flags key reuse with a different request (`MismatchException`), releases the key on failure, and expires entries by TTL. | The exactly-once-**effect** layer, isolated: turns an at-least-once retryable request into one whose side effect happens at most once. Teaches the three key states, the delivery-vs-effect distinction (Kafka can't give exactly-once delivery; you get exactly-once *effect* with an idempotent consumer), and why keys are scoped per operation (the Walk 161 fix). Makes the pattern the `PaymentGateway` contract and notification consumer rely on explicit and runnable; underpins the payment-ledger design in interview-notes 14. | 7 JUnit tests + standalone JDK-17 harness (both green): first runs + retry replays (side effect exactly once); concurrent duplicate rejected (reentrant call → `ConflictException`); a failed op releases the key for retry; fingerprint mismatch flagged (same fingerprint replays); expired key runs again; `peek`; bad args rejected. |

Walk 188 lesson: the patterns a system *leans on invisibly* are often the best interview material, because you've actually lived them. The services had idempotency smeared across the order flow, the payment gateway contract, and the notification consumer — correct, but not *articulable* as one idea. Pulling it into a six-method store with the three states named makes it something you can whiteboard in thirty seconds, and the subtle parts (release-on-failure so a transient error doesn't wedge the client; per-operation key scoping so one key can't be reused across endpoints) are exactly the follow-ups an interviewer uses to separate "I added an idempotency key once" from "I understand what the key promises and what breaks it". It also shows the scope note from Walk 187 working as intended: not a blanket ban on new modules, but a bar — distinct *and* domain-grounded — that idempotency clears and a 27th data structure wouldn't.

## Walk 189: debugging drill D23 — write skew under snapshot isolation (docs, not a bug) (Nov 28, 2026)

Twenty-eighth autonomous iteration, deliberately into the repo's **DevOps/SRE half** (per the Walk-187 scope note) rather than another lib: a new debugging drill. Checked first that it wasn't a duplicate — D22 already covers "double-run-despite-lock" (the leader/reconciler theme) — and chose an *uncovered*, high-value failure mode that also grounds the newest concurrency modules in a production symptom: write skew under snapshot isolation.

| Done | Why it mattered |
|---|---|
| New `docs/debugging/D23-write-skew-snapshot-isolation.md` in the drill format (Page/symptom → your-move → signals → walkthrough → reproduce → pattern): "combined balance went negative, but every withdrawal checked it first" → write skew (disjoint-row writes + shared-read invariant under SI; `@Version` can't see it). README index row D23 + status/pairings updated. | The SRE/debugging round is the repo's stated weak-coverage area for the architect goal, and write skew is the subtle money bug that `@Version`/optimistic-lock advice (D06/D16/D18) *doesn't* fix — so it's exactly the follow-up that separates "I add a version column" from "I know when that's insufficient". It operationalises `shopflow-mvcc` (the anomaly) and `shopflow-2pl` (the fix) as an on-call symptom, and reinforces interview-notes 14 §5 (money needs strong consistency, not CRDT/quorum). The cross-row member the concurrency-anomaly drill family (D18 same-row 409s, D21 two-row deadlock) was missing. |

Walk 189 lesson: the most dangerous production bugs are the ones where every component is individually correct. Write skew has no error, no deadlock, no failed write — two transactions each pass their own check and commit, and the invariant dies in the gap between them. That's why it belongs in a *debugging* drill and not just a concept note: the skill isn't knowing the definition, it's recognising the fingerprint ("no error, commits succeed, only under concurrency, invariant violated, `@Version` didn't help") and reaching for the read-write-dependency fix (serializable or lock-what-you-read) instead of the same-row write-write fix that your instincts and the earlier drills trained. Choosing this over a 28th module also keeps honoring the inflection: the catalogue is the vocabulary, but an architect is paid for diagnosis under pressure, and the drills are where that's practised — so breadth into SRE is higher-value now than depth in primitives.

## Walk 190: debugging drill D24 — per-pod rate limit × replica count (docs, not a bug) (Nov 28, 2026)

Twenty-ninth autonomous iteration, staying in the SRE lane and grounding a drill in a *real decision the repo already made*: Walk 146 moved order-service's limiter to a Redis backend precisely because a per-pod limiter multiplies under scaling — but that "why" was never a standalone debugging drill. D24 makes it one.

| Done | Why it mattered |
|---|---|
| New `docs/debugging/D24-per-pod-rate-limit-multiplied.md` (drill format): "the 100 r/s per-user limit lets ~5× through, worse every time the HPA scales out" → per-pod in-memory counter × replica count; fix = one shared atomically-updated counter (Redis Lua / GCRA on one timestamp), with the fail-open-vs-closed policy call and why "divide the limit by pod count" is not a fix. README index D24 + status updated. | The single most common distributed-rate-limiting interview question, and it's *grounded in this repo's own history* (the Walk-146 Redis move) — so Abhishek can answer it as "in my project we hit exactly this and here's the fix we shipped", the strongest possible form. It's also the general **per-instance-state-breaks-on-horizontal-scaling** trap (same family as per-pod cache and the run-on-every-pod scheduler, D22), so the lesson transfers far beyond rate limiting. |

Walk 190 lesson: the scaling action you take to *handle* load is often the one that *breaks* the safeguard — and that inversion is the teachable core. A per-pod limiter is loosest at exactly the moment you have the most pods, i.e. peak, i.e. when you most need it; the guard weakens precisely when it matters. The fingerprint ("correct on one pod, N× wrong on N pods, worsens when you scale out") is worth memorising because it generalises: any per-instance state — a limiter's count, a cache's entries, a scheduler's "run once" — silently multiplies or diverges the instant you run more than one replica, and the fix is always the same shape (move the shared truth out of process, make the update atomic). Grounding the drill in the repo's actual Walk-146 change is the point: a candidate who can say "we shipped a per-pod limiter, watched it leak at 5 replicas, and moved the counter to Redis with an atomic check-and-decrement" has a war story, and war stories are what interviews actually reward.

## Walk 191: debugging drill D25 — circuit breaker stuck open (docs, not a bug) (Nov 28, 2026)

Thirtieth autonomous iteration, a third SRE drill completing a small resilience-debugging set. Distinct skill from D23/D24: reading a state machine under a misleading symptom. Grounded in order-service's real resilience4j `InventoryClient` breaker (Walks 39/56) and the `InventoryCircuitOpen` alert + `not_permitted` metric (Walks 2/91/40).

| Done | Why it mattered |
|---|---|
| New `docs/debugging/D25-breaker-stuck-open.md` (drill format): "orders fail fast with `CallNotPermittedException` 10 min after inventory recovered; breaker flaps OPEN⇄HALF_OPEN" → the half-open **trial calls genuinely keep failing** on a **stale Service DNS** from a rename in the same deploy — the breaker is the honest messenger, not the culprit. Covers the state machine, the two root-cause families (can't-see-recovery vs mis-tuned), why low post-incident traffic starves the decision, the real fix (addressing) vs graceful-recovery tuning, and why "5s wait / 90% threshold" breaks it both ways. README index D25 + status. | The circuit-breaker round is a staple of resilience/SRE interviews, and the valuable insight is counter-intuitive: a breaker "stuck open while the downstream is healthy" is almost always a **how-we-call-it** bug (DNS/URL/auth/TLS) that the breaker is faithfully surfacing — so the fix is upstream of the breaker, not a config tweak. Ties `shopflow-resilience`'s hand-built breaker and the real alert to an on-call symptom, and teaches the tuning trade (detect-fast vs don't-flap/don't-pound). |

Walk 191 lesson: a good safety mechanism, when it misfires, points at the real problem — so the debugging instinct must be to read *what it's telling you*, not to silence it. The breaker wasn't wrong; its half-open trials really were failing, because order-service was calling a dead DNS name. The junior move is to "fix the breaker" (shorten the wait, raise the threshold) and accidentally disable the protection; the senior move is to open the half-open trace, see the calls fail on `UnknownHost` not on inventory latency, and realise the breaker is reporting a deploy bug accurately. That generalises across the whole alerting/guardrail surface: an alert that "won't clear", a healthcheck that "keeps failing", a breaker that "won't close" — before you tune the detector, confirm the thing it's detecting is actually absent. This set (D23 write skew, D24 per-pod limiter, D25 breaker) now covers the three resilience/concurrency on-call shapes the new modules imply, each with a recognisable fingerprint and a repo-grounded war story.

## Walk 192: debugging drill D26 — Terraform state drift (docs, not a bug) (Nov 28, 2026)

Thirty-first autonomous iteration, deliberately into the **IaC/infra half** — almost every prior drill is app/k8s-layer, so this broadens the SRE coverage toward the DevOps-role skills Abhishek is targeting, and it was on the repo's own "Aage (ideas)" list. Grounded in the repo's real `infra/terraform/aws/rds.tf` (storage autoscaling) and `versions.tf` (S3 backend + lockfile), so the drift example is *actual*, not invented.

| Done | Why it mattered |
|---|---|
| New `docs/debugging/D26-terraform-drift.md` (drill format): "`terraform plan` perpetually wants to shrink prod RDS `allocated_storage` 187→50, and a console instance-class bump got reverted by the next apply" → two flavours of drift — **system-driven & recurring** (RDS storage autoscaling owns the attribute → needs `lifecycle { ignore_changes = [allocated_storage] }`) vs **human & one-shot** (un-codified console change, correctly clobbered because code is the source of truth → codify it). Covers detect-before-apply (scheduled `plan -detailed-exitcode` as a must-be-empty gate) and why state locking ≠ drift detection. README index D26 + status/ideas updated (Terraform-drift idea now done). | The IaC member the drill series was missing, and a staple DevOps-interview topic. The repo *already has* the exact recurring-drift source (storage autoscaling with `max_allocated_storage` but no `ignore_changes`), so this is simultaneously a teaching drill and a real, specific hardening the infra would benefit from — flagged honestly as "the add-on this drill argues for" rather than silently changing infra. Teaches the two-source distinction that separates "I know what drift is" from "I know which drift to ignore and which to codify". |

Walk 192 lesson: "infrastructure as code" only holds if code is *actually* the source of truth, and drift is every way that promise quietly breaks. The subtle part isn't detecting drift — it's that the right response splits on *who* changed it: a system that legitimately owns an attribute (autoscaling) must be *ceded* that attribute via `ignore_changes`, while a human who edited prod by hand must be *pulled back* into code, and using the same tool (`ignore_changes`) for both is the classic mistake that turns IaC into a lie (you stop seeing the human drift at all). Grounding it in the repo's own storage-autoscaling-without-ignore_changes meant the drill is also a true finding about the infra — reported as a recommendation, not applied unilaterally, because changing live infra config on a teaching-drill walk would overstep. Broadening into IaC also keeps the SRE coverage honest: an architect is asked about Terraform state as often as about concurrency, and the drills should span both halves of the job.

## Walk 193: comprehension round 39 — storage engines (LSM vs B-tree) (docs, not a bug) (Nov 28, 2026)

Thirty-second autonomous iteration, and a deliberate change of artifact *type* — after four debugging drills in a row, a **comprehension round** (the repo's cold-passage reading-under-pressure pillar, untouched this run) that also pulls the big new storage body (`shopflow-lsm`/`-btree`/`-wal`) into that pillar. Scoped to **storage engines** specifically (not isolation — topic 28 owns that) to avoid overlap.

| Done | Why it mattered |
|---|---|
| New `docs/comprehension/39-storage-engines-lsm-btree/` (`comprehension.md` + `notes.md`) in the established format: a cold scenario (append-heavy event store vs range-queried orders) → 11 tiered questions (A literal → B inference → C trade-off → D `[NEW]` transfer → E spot-the-flaw) → model answers, + a notes.md with the LSM-vs-B-tree matrix, the write/read/space amplification table, the pipeline diagrams, tombstones, key-shape interactions, and where-in-ShopFlow. README index 39 + status; STATE §1 → 01–39. | Turns the storage modules from "libraries with READMEs" into a **drillable** comprehension topic in the format Abhishek actually revises from — the Google-style "read a cold passage, answer five tiers" skill, which is a distinct competency from both writing a library and diagnosing a live symptom. It also grounds the abstract LSM/B-tree pair in the services' **real** Postgres (a B-tree + WAL engine) and Kafka (segments), so the answer to "why is orders on Postgres and what would you switch to for an event firehose?" is concrete. |

Walk 193 lesson: the same material is worth re-expressing in different *modes*, because each mode trains a different skill. The storage engines already had implementations (do it), READMEs (explain it), an interview-notes mapping (recall it under Q&A), and a design-round composition (apply it) — but not a **cold-read comprehension** (parse an unfamiliar passage fast and reason about it), which is its own interview format. Adding the comprehension round isn't duplication; it's the missing modality. And choosing it over a fifth consecutive debugging drill is the variety discipline in action: a repo that's all one artifact type (all libs, or all drills) trains narrowly, whereas the mix — implement / explain / recall / apply / cold-read / diagnose — is what actually makes someone fluent across the shapes an interview takes. Scoping it to storage (not re-treading topic 28's isolation) kept it additive rather than overlapping, the same "complete the set without duplicating" judgment as the module pairs.

## Walk 194: debugging drill D27 — reconciler backlog can't drain an incident burst (docs, not a bug) (Nov 28, 2026)

Thirty-third autonomous iteration, clearing the last item on the drill series' own "Aage (ideas)" list (the `FAILED`-order storm), and a distinct SRE skill the set was missing: **capacity / drain-rate** reasoning. App-layer, grounded in order-service's real `@Scheduled` reconciler + the `FAILED → reconciler → CANCELLED` state machine + the `orders_stuck` gauge.

| Done | Why it mattered |
|---|---|
| New `docs/debugging/D27-reconciler-backlog-storm.md` (drill format): "3 hours after a 20-min inventory outage, 50k orders still stuck `FAILED`, draining at a crawl; no errors, reconciler running" → drain rate = **batch × frequency** (~200/min, single-pod, no claim-partition) ≪ the incident **burst**. Fixes cheapest-first (bigger bounded batch / shorter delay / catch-up loop / `FOR UPDATE SKIP LOCKED` claim-partitioning that scales with pods), why "batch = 50,000" is a long-transaction outage, why adding pods didn't help (same-batch collisions, D18), and the topic-04 guard (speed up only the money-safe states, never auto-cancel `CONFIRMED`/`PAID`). README index D27 + status/ideas (list now cleared). | Capacity debugging — "it works but can't keep up" — is a distinct shape from the error/latency/deadlock drills, and the reconciler is the exact place ShopFlow would hit it. It ties together pieces already in the repo (the outbox's `SKIP LOCKED` claim pattern, the per-pod race guard of Walks 53/138, topic 26's throughput ceilings, topic 04's money-safe-states rule) into one incident, so it's synthesis as much as a drill. |

Walk 194 lesson: "correct but can't keep up" is a whole class of outage that error-hunting misses entirely — there's nothing red, every transaction succeeds, and yet the system is failing its users for hours. The discriminating question isn't "what's broken?" but "what's the ratio?" — drain rate vs arrival rate — and the trap is that the ratio is fine in steady state and only inverts under the burst an incident creates, so it's invisible until the worst moment. The fix hierarchy also teaches restraint: the tempting "just make the batch huge" trades a throughput problem for a long-transaction outage (pool/lock/WAL), so the real fix is *more, smaller, parallel* (claim-partitioned batches) — bounded work done often, which is the same shape as every good backpressure design in the repo (CoDel sheds in bounded steps, AIMD probes gently). And the correctness guard rails stay up: you drain faster only within the states where no money moved, because the one thing you never trade for speed is the money path.

## Walk 195: comprehension round 40 — consensus & the consistency spectrum (docs, not a bug) (Nov 28, 2026)

Thirty-fourth autonomous iteration, a second comprehension round pulling the newest/most-senior modules (`shopflow-raft`/`-quorum`/`-crdt`/`-clock`) into the cold-read pillar, scoped to **distributed agreement** so it complements — not overlaps — topic 28 (single-node concurrency) and 30 (replication topology).

| Done | Why it mattered |
|---|---|
| New `docs/comprehension/40-consensus-consistency-spectrum/` (`comprehension.md` + `notes.md`): cold scenario (pick a consistency point for three features) → 11 tiered Qs (literal → `[NEW]` transfer → spot-the-flaw) → answers, + notes with the spectrum diagram, the **quorum-intersection** proof, a decision table, CAP-concretely, the logical-clock table, and the unfenced-lock split-brain. | The single most unifying insight across the whole distributed-systems arc: Raft's ≤1-leader/term, quorum's R+W>N, and `W>N/2` are the **same quorum-intersection theorem** — any two big-enough subsets share a witness. The round makes a candidate able to *place a feature on the strong↔eventual axis and name the mechanism+cost*, which is what a design round actually tests, and it ties the four newest modules + the D22 split-brain lesson + interview-notes 14 §5 into one coherent "how do nodes agree?" story. |

Walk 195 lesson: the best comprehension topics are the ones that reveal a *shared skeleton* under things that looked separate. Across this run I'd built leader election, quorum reads, and atomic commit as distinct modules with distinct READMEs — but the comprehension round is where they collapse into one argument (overlapping quorums force a shared member that carries the truth: one vote, one latest-write, one decision). Teaching that explicitly is higher-leverage than any single module, because it's transferable: a candidate who holds "quorum intersection" can *derive* why a minority can't elect a leader, why R+W>N is strong, and why an unfenced single lock key split-brains — three "memorised facts" become one understood principle. Scoping to agreement (not re-treading 28's locks or 30's replication) kept it additive, and pairing it with round 39 (storage) means the two newest comprehension rounds now cover the two halves an architect is drilled on: how data is *stored* and how replicas *agree*.

## Walk 196: adversarial self-walk of the real money path — swept clean (not a bug) (Nov 28, 2026)

Thirty-fifth autonomous iteration, a deliberate return to the repo's **original mission** — an adversarial senior-review self-walk of the real services (as Walks 159/160/161 did), not another concept lib — after the long build/synthesis stream. Target: the money path, in request order, hunting a *real* defect. Outcome: **clean, no change** — and that is the honest result, not a failure.

| Reviewed (request order) | Looked for | Verdict |
|---|---|---|
| `notification-service`: `OrderEventListener` (idempotent consumer), `ProcessedEvent` (insert-only `Persistable`), `ProcessedEventCleanup` + repo (retention) | duplicate side-effects, dedup-vs-side-effect ordering, dual-write window, multi-pod `@Scheduled` race | **clean** — dedup-in-same-tx + the dual-write caution are correct; cleanup is a **safe** idempotent predicate-DELETE (no read-then-write, so the Walks 53/138 reconciler race does not apply — merely slightly wasteful on N pods, noted, not a bug) |
| `ledger` money domain: `Money`, `FxRate`, `FxConversion`, `FxPnl` | float drift, rounding direction/double-rounding, overflow, minor-unit assumptions, currency coercion, unbalanced legs | **clean** — `addExact`/`negateExact`, HALF_EVEN once at the boundary, ISO-4217 minor-units (JPY/BHD correct), round-once-in-quote, two balanced single-currency legs via per-currency clearing, currency-validated P&L |
| `ledger` money consumers: `LedgerPostingListener` (saga), `SettlementConsumer` (settlement) | idempotency gaps, concurrent-duplicate races, half-settle/atomicity, transaction-boundary bugs | **clean** — idempotency via the journal entry's UNIQUE key (no redundant inbox table) + the deliberate non-`@Transactional` listener (Walk 99) are correct; settlement's debit+credit+dedup-insert are one atomic tx with the PK-race rollback as the guard |

Walk 196 lesson: a self-walk that finds nothing is a success, not a waste — provided it was a *real* hunt and the "clean" is reported honestly rather than dressed up as a fix. The temptation after a long productive run is to produce *a finding* to justify the walk; that's exactly where manufacturing creeps in, and the discipline is to say "I read it adversarially, formed the hypotheses (dual-write, multi-pod race, rounding drift, half-settle), and each was already handled" — which is itself the interview answer (you can now defend *why* each is correct, not just that it is). The money path being clean after ~160 walks is the expected, earned state: the earlier walks (148–161) hardened exactly these files, so re-sweeping confirms the hardening held. The only honest note — the cleanup's harmless multi-pod redundancy — is logged as an observation, not inflated into a bug, because the distinction between "safe but slightly wasteful" and "a defect" is precisely the judgment an adversarial reviewer is supposed to hold.

## Walk 197: adversarial self-walk of the write/concurrency/saga core — swept clean (not a bug) (Dec 4, 2026)

Thirty-sixth autonomous iteration, continuing the Walk-196 return to the original mission. Walk 196 swept the *money* path (notification + ledger); this walk swept the **write / concurrency / saga core** — the three services' hottest race surfaces — in request order, hunting a real defect. I started from a concrete hypothesis in order-service and followed it to disproof, then swept the inventory reservation path, the shared outbox relay, and the payment saga step. Outcome: **clean, no change** — honestly reported.

| Reviewed (request order) | Specific hypothesis I tried to prove | Verdict |
|---|---|---|
| order-service: `OrderService.onPaymentCaptured` + `Order` state methods | the cancel/charge-race branch calls `order.requestRefund()` on a **CANCELLED** order — if `Order.requestRefund()` guarded "only from PAID", that race path would **throw** instead of compensating (latent bug) | **disproved — clean.** `Order`'s transition methods are deliberately *unguarded setters* (`requestRefund(){ status = REFUND_PENDING; }`); all state guards live in `OrderService` via `isConfirmed()/isCancelled()/isPaid()` checks before each call. So CANCELLED→REFUND_PENDING compensation (Walk 43) works as intended — no throw |
| inventory-service: `ReservationService.reserve`/`release`, `ReservationRepository.transition`, `ProductRepository.decrement/incrementStock` | double-decrement or phantom-stock on concurrent reserve/release; comment-vs-query mismatch ("atomic" that isn't) | **clean.** `decrementStock`/`transition` are real atomic conditional `UPDATE … WHERE … AND <precondition>` — the row lock serialises, the WHERE re-checks, exactly one caller gets `1`. The one subtle edge (two *simultaneous* `reserve` of the same `orderRef` → the loser throws `DataIntegrityViolationException` on the unique `order_ref` instead of returning the existing row) is **not a bug**: the failed insert rolls the decrement back (no oversell) and the caller's retry returns the existing reservation. Data outcome correct |
| shopflow-outbox: `OutboxRelay.publishPending`/`cleanup`, `OutboxRepository.findUnpublished` | mark-published-without-broker-ack (lost message counted as sent); ordering claims; SKIP-LOCKED correctness | **clean.** Broker ack is awaited (`.get(5s)`) before `markPublished`; stop-at-first-failure keeps per-pod order; `PESSIMISTIC_WRITE` + lock-timeout `-2` is a correct `FOR UPDATE SKIP LOCKED`; the per-aggregate cross-pod inversion is documented honestly (Walk 89), not hidden |
| payment-service: `OrderConfirmedListener.charge`/`refund`, `Payment` state machine | re-charge / double-capture / fake-refund on redelivery; illegal transition throwing in the normal flow | **clean.** Dedup by `eventId` (Kafka-redelivery-safe) **plus** `order_ref` UNIQUE (belt-and-suspenders); `Status.canMoveTo` is real defense-in-depth and provably never throws in the normal flow; declined refund correctly stays CAPTURED so a human is paged (Walk 42) rather than faking a refund; per-operation gateway idempotency keys (Walk 161) make the crash-before-commit replay safe |

Walk 197 lesson: the strongest form of an adversarial walk is to **start from a falsifiable hypothesis and chase it to a verdict**, not to read passively hoping a bug jumps out. Here the order-service hypothesis was sharp enough to be worth checking — "if the entity guarded its transitions, the compensation path would throw" — and reading `Order.java` *disproved* it in one step: the guards live one layer up in the service, by design. That disproof is more valuable than a vague "looks fine", because now I can answer the interview question "where do you enforce the order state machine, and why not on the entity?" (answer: in the service, so compensating transitions like CANCELLED→REFUND_PENDING stay expressible — an entity-level guard would make the saga's own compensation illegal). Across both walks the write/money/saga core is verified correct; the pattern that keeps recurring — *the guard is a conditional UPDATE / a service-level precondition, not an in-memory field flip* — is the single most important concurrency idea in the repo (inventory `transition`, reservation release, `@Version` optimistic lock, payment state machine all instances of it).

## Walk 198: adversarial sweep of the HTTP/resilience boundary → new debugging drill D28 (Dec 4, 2026)

Thirty-seventh autonomous iteration, extending the Walk-197 sweep into the **order→inventory HTTP + resilience boundary** (`InventoryClient`, `OrderReconciler`) and the resilience4j config that governs it. The code was **clean** — but this time the sweep produced a genuinely new, teachable artifact rather than only a "clean" line: I turned the sharpest hypothesis into a **debugging drill (D28)**, because the thing I was checking is a real, subtle production-incident class and this repo's config is the *correct* version of it.

| Reviewed | Specific hypothesis I tried to prove | Verdict |
|---|---|---|
| `InventoryClient` (`@Retry` + `@CircuitBreaker(name="inventory")`, `.onStatus(409/404)` → `InventoryRejectedException`) + `application.yml` resilience4j block | the `onStatus` handlers throw on business 409/404 — if resilience4j isn't told to exclude that exception, **Retry** would pointlessly retry a deterministic out-of-stock, and (worse) the **CircuitBreaker** would count normal sellout rejections as *failures* and open, failing-fast healthy orders for other SKUs | **disproved — clean, and worth a drill.** Retry uses a `retry-exceptions` whitelist of only `ResourceAccessException`+`HttpServerErrorException` (so a 409/404 is never retried); the breaker both whitelists those in `record-exceptions` **and** `ignore-exceptions: InventoryRejectedException` (belt-and-suspenders). Breaker tuning is coherent with the `InventoryCircuitOpen` alert (auto-transition open→half-open 10s; alert on `not_permitted` rate, Walk 2). Business rejections can't trip the breaker |
| `OrderReconciler.run` (reconcile + stuck gauge) | a failed reconcile pass leaving the `orders_stuck_confirmed` gauge stale (hiding newly stuck orders) | **clean** — the `try/finally` refreshes the gauge even when the reconcile throws (Walk 53), so the alert can't go blind |

**Artifact produced:** `docs/debugging/D28-breaker-opened-by-business-rejections.md` — "a flash sale on one sold-out SKU makes ALL checkouts fail fast." Root cause: a thrown exception counts as a breaker failure by default, so a sellout storm of out-of-stock 409s (`InventoryRejectedException`) opens the one-per-dependency breaker and fails-fast *every* SKU's orders — while inventory is healthy the whole time. Fix = **failure classification** (`ignore`/`record` exceptions), which this repo already ships. Sibling of D25 (breaker *can't close* — a path bug) vs D28 (breaker *should never have opened* — a classification bug); D18 is the same 409-storm from inventory's side. README index D28 + status → D01–D28.

Walk 198 lesson: when an adversarial hypothesis is disproved because the code is *correctly configured*, the config line that makes it correct is itself the lesson — and the best way to bank it is to write the **failure mode** it prevents, not just note "clean." A reviewer who can say "this `ignore-exceptions` line is load-bearing; drop it and a sellout becomes a checkout outage" understands the system better than one who only confirms the current behaviour. This also turns a near-duplicate "clean sweep" into a distinct, grounded teaching artifact (the anti-padding discipline from the Walk-187 inflection): the drill is new ground (a classification failure, not D25's addressing failure), grounded in real files, and honest that *our code is the fix*. The recurring interview-grade idea: **a circuit breaker and a retry react only to the exceptions you classify as faults — a 4xx business "no" is the dependency working, and must be excluded from both the breaker window and retries.**

## Walk 199: integrating a REAL bug-fix from a parallel web-session — lowercase currency bypassed the minor-unit guard (Dec 13, 2026)

Thirty-eighth iteration, and a different *kind* of self-walk: a `git fetch` surfaced a claude.ai **web-session branch** (`claude/modest-bardeen-r4czhv`) carrying two code fixes master never had (its own Walks 160/161 on master were different work — a naming collision from parallel sessions). I verified both bugs were **still live on master**, re-ran the fix through the local harness ritual, and integrated the first as this walk (renumbered to avoid the collision; original author attribution kept on the change). **This is a real bug, found by a sibling session, confirmed and merged — not a manufactured finding.**

| The bug (live on master) | Why it mattered | Fix (integrated + re-verified) |
|---|---|---|
| `Money` and `FxRate` validated a currency code only as `length() == 3`, **not uppercase**. `minorUnitDigits` matches against **uppercase** ISO sets (`"JPY"`, `"BHD"`…), so a lowercase `"jpy"` missed them and fell through to the **default 2 digits** | `Money.fromMajor(500, "jpy")` = **50000** — a **100× inflation** of a yen amount at the boundary (the Walk-148 minor-unit bug reopened via *case*), reachable from `POST /api/v1/fx/convert` with a lowercase `base`/`quote` | A shared `Money.requireCurrencyCode` guard (precompiled `[A-Z]{3}` `Pattern`) called from `Money`'s compact constructor **and** `FxRate`'s constructor, so every `Money.of`/`fromMajor`/`negate`/`plus` and every `FxRate` leg is guarded; `FxController` request records also get `@Pattern("[A-Z]{3}")` for a clean field-level 400. `minorUnitDigits("ZZZ")` (unknown → default 2) is unaffected |

Re-verification (my harness, JDK 17 local vs module 21 → full build + JUnit in CI): compiled `Money` + `FxRate` with `javac` and a standalone harness — **9/9**: lowercase `jpy`/`usd`/2-letter all throw in `Money.of`, `fromMajor`, and both `FxRate` legs; `JPY fromMajor(500)` = 500 (not 50000); `INR 749.99` = 74999; a valid `USD→INR` rate constructs. The web session's two added JUnit tests (`MoneyTest.rejectsNonUppercaseOrMalformedCurrencyCode`, `FxRateTest.rejectsLowercaseOrMalformedCurrencyCodes`) come in with the fix and run in CI.

Walk 199 lesson: **a validation that checks *shape* but not *case/format* is a half-guard, and a downstream lookup keyed on the strict form silently re-opens the very bug the lookup existed to close.** `length()==3` *looks* like it validates a currency, but `minorUnitDigits` keys on uppercase — the two disagree, and the gap is a 100× money error. The transferable rule: **when a guard and a consumer both constrain the same value, they must agree on the *exact* domain (here: uppercase ISO-4217), ideally via one shared guard** — which is exactly the fix (`requireCurrencyCode` shared by `Money` and `FxRate`). Process lesson: `git fetch` is part of the self-walk — a sibling session's verified fix is as real as one I find myself, and the discipline is to *confirm it still reproduces on master and re-verify it* before merging, not to merge on trust (and to renumber cleanly when parallel sessions collide on a walk number).

## Walk 200: integrating the web-session's second fix — ULID broke its sort guarantee on a backward clock (Dec 13, 2026)

Thirty-ninth iteration, the second of the two fixes carried on the web branch `claude/modest-bardeen-r4czhv` (originally labelled Walk 161; renumbered to 200 to avoid master's own Walk 161). Same discipline as Walk 199: confirmed the bug was **still live on master** and re-verified the fix through the harness before merging.

| The bug (live on master) | Why it mattered | Fix (integrated + re-verified) |
|---|---|---|
| `UlidGenerator.nextId` handled only `ms == lastMs` and `else`, and encoded the **raw** `ms`. A backward wall-clock step (NTP correction, leap second, VM migration) hit the `else` branch and emitted a **smaller** timestamp than an already-issued id | A newer ULID sorted **before** an older one — breaking **string order == time order**, the one guarantee the type exists for (callers rely on it for DB keys and "newer id"). The sibling `SnowflakeIdGenerator` explicitly **refuses** a backward clock; ULID did nothing | The standard monotonic clamp: `if (ms <= lastMs)` treat it like the same tick (keep `lastMs`, extend ordering through the incrementing suffix) and **always encode `lastMs`, never the smaller raw `ms`**. The impossible 2⁸⁰-ids-in-one-tick overflow now bumps `lastMs++` instead of re-randomising the suffix (itself a latent within-tick ordering break) |

Re-verification (my harness, JDK 17): compiled `shopflow-id` + a harness driving a clock that steps **backward** (1000, 1000, **999, 998**, 1001) — **6/6**: every issued ULID sorts strictly after the previous one despite the regression, all 26 chars, all unique. The web session's backward-clock monotonicity JUnit test comes in with the fix and runs in CI.

Walk 200 lesson: **a type's core invariant must hold against the adversarial inputs of its environment, not just the happy path — and "the clock only moves forward" is a false assumption in any distributed system.** ULID's *entire* value over a random UUID is sortability; a single backward NTP step silently voided it, and nothing failed loudly — the ids just quietly sorted wrong, the worst kind of bug (no exception, corrupt ordering). The tell was a **consistency check against a sibling**: `SnowflakeIdGenerator` already defended the backward clock (refuse), so the question "what does `UlidGenerator` do here?" exposed that it did nothing. The transferable rule: **when two components solve the same sub-problem (time → monotonic id), diff their handling of the hard cases — the one that's silent about an edge the other guards is usually the bug.** Closing both Walk 199 + 200: a parallel web session is a genuine extra pair of adversarial eyes, and `git fetch` + confirm-still-live + re-verify is how you bank its findings without either losing them or trusting them blind.

## Walk 201: finishing what Walk 199 started — the create-account path still accepted a malformed currency (Dec 13, 2026)

Fortieth iteration, and a *found-by-me* finding that completes Walk 199. Having integrated the web session's `Money`/`FxRate`/`FxController` currency guard, I asked the natural adversarial follow-up: **does every path that puts a currency into the system now go through that guard?** Tracing the guard's coverage, I found one that doesn't — and it was a real, reachable gap, not a manufactured one.

| The gap (live on master after Walk 199) | Why it mattered | Fix |
|---|---|---|
| `Account` stores `currency` as a **raw `String`** (not a `Money`), and `AccountService.create` → `new Account(code, type, currency)` never validated it. `LedgerController.CreateAccountRequest.currency` was only `@Size(min=3,max=3)`, **not** `@Pattern([A-Z]{3})`. So `POST /api/v1/accounts {"currency":"jpy"}` passed bean validation and **persisted a lowercase currency** | The Walk-199 guard now *rejects* that currency the moment anything wraps it in `Money`: `LedgerService.balanceOf` does `new Money(sum, account.getCurrency())` → **500 on every balance read** of that account; and `balanceOf`'s sibling check `!account.getCurrency().equals(entryCurrency)` means a `"jpy"` account **never matches a valid `"JPY"` entry**, so every posting to it is rejected. A should-be-400-at-creation became a poisoned account that 500s later. (No money mis-scaling — the guard prevents that everywhere `Money` is built — so it's a robustness/consistency bug, not money-loss) | Three layers: `@Pattern("[A-Z]{3}")` on `CreateAccountRequest.currency` **and** `RecordEntryRequest.currency` (clean field-level 400, consistent with the FxController fix), plus `Account`'s constructor now calls `Money.requireCurrencyCode` (same `domain` package) so the entity self-guards like `FxRate` — a non-HTTP caller can't bypass it either. The FX clearing path (`accounts.create(..., rate.base())`) was already safe (FxRate guards its legs) |

Verification: `Account` + `Money` + `AccountType` compile with the guard (`javac` against the jakarta API, JDK 17); the reject logic is `Money.requireCurrencyCode`, already harness-proven 9/9 in Walk 199; added `AccountTest.rejectsLowercaseOrMalformedCurrency` (lowercase/2-letter/lowercase/null all throw) + `acceptsUppercaseIso4217Currency`, which run with the full build in CI. The existing `currency:""` API test still 400s (`@NotBlank` catches empty before `@Pattern`).

Walk 201 lesson: **when you add a guard, immediately enumerate *every entry point* for the guarded value — a guard that covers three of four construction paths leaves the fourth as a latent bug, and often a worse-shaped one.** Walk 199 correctly guarded `Money`/`FxRate`, but `Account.currency` is a parallel representation of the same concept (a currency) that didn't flow through `Money` — so the guard missed it, and the *interaction* with the guard (balance read now throws) turned an un-validated field into a 500. The transferable rule: **a guarded invariant must be enforced at the domain boundary of the *concept*, not just one of its carrier types** — here, "a currency code is uppercase ISO-4217" has to hold for `Account` exactly as for `Money`, which is why the real fix is the `Account`-constructor guard (the `@Pattern`s are the clean-400 convenience on top). This is the same "two representations of one concept must agree" shape as Walk 199's `length()==3` vs `minorUnitDigits`, one level up.

Follow-on verification (same sweep, no change): I then checked the *other* two raw-`String` currency fields to see if Walk 201 had a sibling gap. **`JournalEntry.currency`** — clean: `LedgerService.record` runs `DoubleEntry.validate(currency, lines)` first, which requires every leg's (guarded) `Money.currency()` to equal the entry currency, so a bad entry currency either can't be built (the leg's `Money.of` throws) or mismatches and throws — it can never reach `new JournalEntry(...)`. The saga path (`LedgerPostingListener`) uses a **constant** `LedgerAccounts.CURRENCY` through `Money.fromMajor`, also guarded. So `Account` was the *sole* real gap — which is exactly why it was worth finding (it was the one currency carrier with neither a `Money` build nor a `DoubleEntry` cross-check). Also swept `ReconciliationService` (per-reference tx + `OptimisticLock` skip for the multi-pod `@Scheduled` race, all-`long` minor units so no rounding drift, net-zero dropped symmetrically) and `SettlementLedger` (debit/credit transaction-join semantics) — both clean/as-designed.

## Walk 202: CI went red on a base-image CVE — kept Java 21 LTS, pinned the patched Alpine (Dec 13, 2026)

Forty-first iteration, and a **real DevOps incident**, not a code sweep: pushing Walks 199+200 turned master's image pipeline red. The discipline that matters here is *diagnosis before reaction* — the failure looked like "my change broke the build," but wasn't.

| Signal | What it ruled in/out |
|---|---|
| All **5** `Image <service>` jobs failed; `Unit + integration tests`, `Schema vs real Postgres`, lint, validate all **green** | A compile/test regression would fail `test` first and wouldn't hit all 5 images identically → **not my code** (which only touched `ledger`/`shopflow-id`) |
| Actions *jobs* API (no log auth needed): 4/5 failed at step **"Scan image (fail on fixable HIGH/CRITICAL CVEs)"** (Trivy, `severity: HIGH,CRITICAL`, `ignore-unfixed: true`), 1 at the build step | The gate fired on a **newly-published, fixable** CVE in the shared runtime base `eclipse-temurin:21-jre-alpine` — environmental, would redden *any* push. `ignore-unfixed: true` ⇒ a fix exists upstream |
| Dependabot had already opened a branch bumping the base **21-jre-alpine → 24-jre-alpine** | The "official" fix jumps Java **21 LTS → 24 (non-LTS)** — a quality regression I did not want to take for a scanner |
| Web check: the rolling `21-jre-alpine` tag recently moved **Alpine 3.23 → 3.24** (JRE `21.0.11_10`); repo uses the buildx GHA layer cache (Walk 49) | A stale cached **3.23** FROM-layer serving an Alpine-package CVE that **3.24 already fixes** is the most likely cause — fixable without leaving the 21 LTS line |

Decision + fix: **stay on Java 21 LTS**; pin both `FROM`s from the rolling `eclipse-temurin:21-jre-alpine` to the explicit **`eclipse-temurin:21-jre-alpine-3.24`**. An explicit tag (a) changes the buildx cache key so the patched Alpine layer is actually pulled (defeats the stale-cache CVE, the Walk-140 failure class), (b) gets the newest patched base, and (c) pins for reproducibility (Dependabot moves it forward) — all without regressing to a non-LTS runtime. Couldn't read the exact CVE id (no `gh`/token here; Actions logs are auth-walled; no Docker to reproduce), so this is the best LTS-preserving move given the evidence. **Honest fallback (tracked):** if a *residual* HIGH/CRITICAL survives on `21-jre-alpine-3.24`, it's a JRE-level CVE with no 21-line fix yet, and the correct next step is a **documented, time-boxed `.trivyignore` accept** (CVE id + severity + why + remove-when, matching the Walk-12 Spring-CVE entries) — not a jump to non-LTS. Verified in CI by the re-run (pushed with Walk 201).

Walk 202 lesson: **a red pipeline is a diagnosis problem before it's a fix problem — read *which job* and *which step* failed before touching anything.** The jobs API gave the step name without log access, and that one fact ("fixable CVE scan," not "compile/test") flipped the whole response: not "revert my change" but "the shared base image aged out." The second lesson is a *values* one: the easy green (Dependabot's non-LTS bump) is not the right green — pinning the newest **LTS** patched base keeps the professional posture, and a scanner finding with no LTS fix is *triaged and documented*, never dodged by shipping a runtime you wouldn't actually choose. "Fixable" in the gate name is the tell that a patched base exists; the only question was whether it existed on the 21 line (pin the Alpine patch) or not (triage).

## Walk 203: the pin was wrong — the CVE is JDK-level with no Java-21 fix; reverted and re-diagnosed (Dec 14, 2026)

Forty-second iteration, and the important one: **I disproved my own Walk-202 fix.** The re-run came back still red — the scan step still failed (inventory reached it and failed; the other four flaked on a transient parallel-pull at the build step). So I checked the *authoritative* source instead of the stale WebSearch I'd leaned on: the Docker Hub **tags API** for `eclipse-temurin`.

- `21-jre-alpine` was **last updated 2026-11-20 to `21.0.13.1_2`** — i.e. the rolling tag CI already pulls *is the newest*, not the `21.0.11_10` the WebSearch implied.
- `21-jre-alpine-3.24` (what I pinned) is that **same newest content** — so my pin changed essentially nothing, which is exactly why the scan failed identically.
- The newest available 21-LTS-on-alpine (`21.0.13.1_2-jre-alpine-3.24`) **still fails** the fixable-HIGH/CRITICAL gate.

Conclusion (evidence, not hope): this is **not** a stale-cache or Alpine-package problem — it is a **JDK-level HIGH/CRITICAL CVE whose fixed version is a Java 24 release**, with **no backport in the Java 21 line**. That is why Dependabot's only offer was 21→24. So I **reverted the pin** back to the clean rolling `eclipse-temurin:21-jre-alpine` (the pin gave zero benefit — base was already newest — and an Alpine-minor pin would only lag future 3.25 security updates and fight Dependabot).

Resolution (the in-policy, LTS-clean one — **blocked on one input**): this is the *exact* case the repo's `.trivyignore` exists for — "the ones with no fix in our current major line" (see the Walk-12 Spring-Boot-4 CVEs). The fix is a **documented, time-boxed `.trivyignore` accept**: `<CVE-id>` + severity + "fixed only in Java 24; we stay on 21 LTS; risk bounded (demo app, authenticated ingress, not internet-exposed — same reasoning as the Spring entries); remove when a 21 backport ships or we move to the next LTS." I **cannot read the exact CVE id from this environment** (no `gh`/token, Actions logs are auth-walled at HTTP 403, no local Docker to run Trivy), and I will **not guess** an id into a security-suppression file. Tracked as an open item in STATE §4.

Walk 203 lesson: **re-verify a fix against the authoritative source the moment it doesn't take — and be willing to tear down your own hypothesis fast.** Walk 202 was a plausible, well-reasoned theory (stale Alpine layer) built on a *stale WebSearch* (`21.0.11_10`); one query to the Docker Hub tags API collapsed it (`21.0.13.1_2`, already newest). The cost of not checking the authoritative source first was one wasted CI cycle and a commit with a wrong rationale — now corrected rather than left to mislead the next reader. The deeper discipline: **a security-suppression (`.trivyignore`) entry must name the real CVE, verified against the scanner's own output — guessing an id to make CI green is exactly the dishonest "fix" this whole repo's method is against.** Better to leave the gate red and honest, with the precise unblock written down, than to green it on a fabricated suppression.

## Walk 204: turned the CI incident into debugging drill D29 (Dec 14, 2026)

Forty-third iteration. With the base-image CVE blocked on an input only the owner can provide (the exact CVE id — Walk 203), the highest-value *non-blocked* move was to convert the real incident I'd just lived into a teaching artifact, rather than manufacture code findings or pad. New drill **`docs/debugging/D29-ci-red-image-scan-tests-green.md`** — "CI is red on every image build, but all the tests are green." It's the **CI/supply-chain** member of the drill set (D01–D28 were app/k8s/concurrency/consistency/resilience/capacity/IaC — none covered a scan-gate failure).

The drill teaches the exact reasoning chain from the incident: (1) read the **failure shape** before the logs — "all N images fail + tests green + untouched services also fail" ⇒ shared infra, not your diff; (2) use the **Actions jobs API** for per-step conclusions *without* log auth → the failing step was the Trivy scan, not build/test; (3) `ignore-unfixed: true` ⇒ "fixable" means a patch exists *somewhere* — find **where** (newer patch of your line vs only a newer major); (4) verify against the **registry tags API**, not a search engine, and tear down your own hypothesis when a pin changes nothing (already newest); (5) the values call — don't ship **non-LTS** to dodge a scanner; a CVE with no fix in your line is a **documented, time-boxed `.trivyignore` accept**, and you **never guess a CVE id** into a suppression file (a red-but-honest gate beats a green-but-fabricated one). README index D29 + status → D01–D29; STATE §1 debugging row → D01–D29. Docs-only (path-filtered, no image jobs), so this walk goes green even while the image pipeline is red on the CVE.

Walk 204 lesson: **a blocker you can't clear is still a teaching opportunity — write down the diagnosis method while it's fresh.** The incident (Walks 202–203) cost two CI cycles and a disproven hypothesis; D29 banks the method so the *next* "all images red, tests green" is a five-minute diagnosis instead of a panic. This is the repo's core loop applied to itself: a real event → an honest post-mortem → a reusable drill. And it's the disciplined alternative to forcing more walks when code review is saturated and the one live issue is owner-blocked — teach the incident, don't invent a finding.

## Walk 205: a mutation-style gap in the money-reconciliation alert's tests (Dec 14, 2026)

Forty-fourth iteration. App-code bug-hunting is saturated, so I turned the adversarial lens to the **monitoring** side — the "boring files where real incidents hide" (Walk-1). Read `shopflow/monitoring/alert-rules.yml` alert by alert. One caught my eye for a classic PromQL trap: `LedgerReconExceptions` is `max(ledger_recon_unmatched) + max(ledger_recon_mismatch) > 0`. A vector-to-vector `+` yields a result **only when both sides have a matching element** — so if *either* gauge had no series at all, `max(absent) + max(present)` = empty ⇒ the alert would go **silently blind** even with the other count non-zero.

I **disproved** that production hypothesis by reading the code: `ReconciliationService`'s constructor **eagerly registers all four recon gauges** (`Gauge.builder(...).register(meterRegistry)`), each backed by an `AtomicInteger` initialised to 0 — so both metrics are *always present* (value 0 until the first run). The `max(a)+max(b)` pattern is therefore safe **because of** the eager registration; it would be a blind spot only if the gauges were registered lazily on first publish. Honest clean on the production side, and a genuinely teachable nuance.

But the *tests* had a real, smaller gap. Every existing case (16, 16b) drives **only the `unmatched` term** — `mismatch` is `0` in both. So a regression that dropped the mismatch half of the sum (e.g. `expr: max(ledger_recon_unmatched) > 0`) would keep both cases green: the `mismatch` contribution to a **money-reconciliation control alert** was *untested* (a mutation-testing "surviving mutant"). Fixed by adding **test 16c**: `mismatch=1, unmatched=0 → ticket fires`. Now neither half of the sum can silently rot green. Couldn't run promtool locally (Docker Desktop daemon down), so I verified by reasoning — 16c is structurally identical to the passing test 16 with the two series swapped (`0+1 > 0`, `for:10m` → firing by the 15m eval, aggregation drops all labels so only `severity: ticket` remains) — and CI's `validate` job (promtool) will confirm. Honestly flagged as **not run locally**.

Walk 205 lesson: **a passing alert test suite can still have surviving mutants — ask "which term of this expression would a test let me delete?"** The highest-value question on an alerting rule isn't "does it fire on the happy path" (it did) but "what *regression* would these tests fail to catch." For a summed expression guarding money, each addend needs its own firing case, or half the alert is one careless refactor from silent. Also: the honest-clean on the production side matters as much as the fix — I chased a real PromQL trap, found the code already immune (eager gauge registration), said so, and did **not** invent a production bug to justify the walk; the only real defect was the test gap, so that's the only thing I changed.

## Walk 206: the SLI "bad" definition is copy-pasted across five SLO windows — documented, not blind-refactored (Dec 14, 2026)

Forty-fifth iteration, continuing the monitoring sweep into `recording-rules.yml` and `slo-rules.yml`. The SLO math is textbook-correct: multi-window multi-burn (14.4/6/1 burn rates, thresholds `×0.005`, short windows exactly 1/12 of the long — 5m=1h/12, 30m=6h/12, 6h=3d/12), and the SLI "bad" = 5xx + slow-2xx computed as `rate(count) − rate(bucket le=1.0)` (never negative, since count ≥ the le=1.0 bucket), with 4xx/429 excluded from both numerator and denominator. All verified against the passing promtool tests. **No bug.**

The real observation is a **maintainability risk, not a defect**: the "bad" numerator and the "valid" denominator are factored into recording sub-rules **only for `rate5m`**; `rate30m/1h/6h/3d` each **re-inline** the whole formula. The SLI definition therefore lives in **five copies**. Correct today — but a future edit (move the 1s threshold, add a "bad" condition) that misses one copy makes the **windows silently diverge**: the 1h page and the 3d ticket would measure different things, and promtool won't catch it (each rule stays individually valid). The clean fix is to add `sli:checkout_bad:rate{30m,1h,6h,3d}` + matching `:requests` records and reduce every ratio to a division — the exact pattern `rate5m` already uses, which would define "bad" once.

I **did not make that change.** It's a behavioural refactor of money-adjacent SLO math, and promtool can't run in this CLI env (no Docker daemon). Pushing an unverified rewrite of the SLO numerator to a CI-green repo is precisely the risk the push-after-green discipline exists to prevent — a typo would silently skew the error budget, not fail loudly. So I did the disciplined thing: wrote it up as a STATE §4 open item with the fix spelled out, to be done by a session that can run promtool. Docs-only, goes green.

Walk 206 lesson: **"I found a real improvement" and "I should apply it right now" are two different decisions — the second needs a way to verify.** The DRY risk is genuine and worth recording; a blind edit to SLO recording rules I can't test is not worth the error-budget risk. Knowing *which* improvements to defer (unverifiable, behavioural, money-adjacent) versus apply (the additive test case in Walk 205, which can't break existing behaviour) is the same judgment as not manufacturing findings — it's honesty about the limits of what this environment can prove.

## Walk 207: the Jenkinsfile silently validated LESS than GitHub Actions (Dec 14, 2026)

Forty-sixth iteration, into the IaC/CI surface. Swept the Terraform (`rds.tf` encrypted/private/multi-AZ/prod-gated deletion protection; `msk.tf` RF=3 + min.insync=2 + IAM auth + TLS in-transit, the Walk-93 exporter-port contract honoured; `eks.tf` correctly migrated to the `terraform-aws-modules/eks` **v21** variable names, public endpoint a *documented* tradeoff) — all clean, and I can't run `terraform`/`tfsec` here so I didn't chase deeper. Then the **Jenkinsfile**, where procedural logic bugs are likelier than in declarative IaC — and found one.

The header claims "**Same pipeline as `.github/workflows/shopflow.yml` … the stages are identical, only the plumbing differs**." It isn't. The GitHub workflow's validate step runs `promtool check rules` on **all three** rule files (alert + recording + slo) **and** `promtool test rules .../tests/alerts_test.yml` (the alert unit tests). The Jenkinsfile ran `check rules /m/alert-rules.yml` — a **syntax check of one file, and no unit tests at all**. So a team on the Jenkins path would *not* catch a broken `recording-rules.yml` or `slo-rules.yml`, nor a regressed alert test — including the Walk-205 `mismatch` case I'd just added. A silent coverage gap hiding behind a "they're identical" comment is worse than a visibly-missing stage: it invites false confidence.

Fix: brought the Jenkinsfile's promtool step to exact parity — `check rules` over all three files + the `test rules` line — a faithful copy of the GitHub step's proven commands (same `prom/prometheus:v3.5.0` image, same mount, the pattern the line already used). Honesty about verification: the Jenkinsfile is **not executed anywhere in this repo's CI** (GitHub Actions is canonical; no lint covers Groovy here), so I can't run it — but the change only *adds* checks that already pass green in GitHub Actions, so it strengthens the pipeline and cannot weaken it.

Walk 207 lesson: **"identical to X" is a claim, and claims get verified like any other — diff the two things, don't trust the comment.** The most dangerous documentation is the almost-true kind: "the Jenkins pipeline mirrors GitHub Actions" was 95% true, and the 5% was exactly the safety net (rule-file validation + alert tests) you'd most want on a second CI path. This is the same discipline as the whole self-walk — a comment asserting a property ("atomic", "idempotent", "identical") is a hypothesis to test against reality, and here reality was two files I could lay side by side.

## Walk 208: swept the sketch concept-library, proved the cuckoo "no false negatives" claim is conditional (Dec 14, 2026)

Forty-seventh iteration, into the `shopflow-*` concept library — pure-Java algorithms I can compile and harness locally (JDK 17), the likeliest place left for a demonstrable bug. Read the `shopflow-sketch` module adversarially:
- **HyperLogLog** — traced the subtle `add()` ρ-computation: `Long.numberOfLeadingZeros((x << precision) | (1L << (precision-1))) + 1`. The sentinel bit correctly caps ρ at `64-precision+1` when the remaining bits are all zero, and a register can never reach 64 so `1L << register` never overflows. Linear-counting small-range correction correct; large-range correction rightly omitted (64-bit hash). **Clean.**
- **CountMinSketch** — Kirsch-Mitzenmacher double hashing `column = (h1 + r·h2) mod width`, min-across-rows estimate, correct for the documented non-negative-count model. **Clean.**
- **CuckooFilter** — verified the load-bearing **involution** `altIndex(altIndex(i,fp),fp) == i`: `fpHash` has high bits, but `& mask` keeps only the low `b`, and XOR with the same low bits twice cancels, so the partial-key trick holds. Eviction loop standard; power-of-two sizing (`needed-1` trick) correct. Code **clean.**

The one real finding was in the **CuckooFilter's documentation**: the class claimed "**no false negatives**" *unconditionally*. But a failed `add()` leaves the last evicted fingerprint "homeless" (the kick chain ran out before reseating it), and after ≥1 kick that fingerprint belongs to a *previously-inserted* item — so a failed insert drops it, a genuine false negative. I **proved it with a harness** rather than assert it: a capacity-8 filter with `Random(0)`, insert until `add()` returns false (16 inserts), then scan every successfully-inserted key — exactly **one** (`item-1`) now reports `mightContain == false`. The single homeless victim, reproduced.

So I qualified the doc precisely: no false negatives **for every item inserted before the first failed add**; the standard fix for the unconditional guarantee is a one-slot victim cache; this implementation deliberately keeps the simpler fail-and-size-up contract ("a `false` from `add` means grow and rebuild, don't keep using it"). **No behaviour changed** — the fail-and-size-up design is a legitimate textbook choice; only the guarantee's wording was made honest. This is also a sharp interview answer: *"what happens when a cuckoo-filter insert fails?"* — most candidates say "it returns false"; the senior answer is "and it may have dropped a victim, which is why production cuckoo filters keep a victim stash."

Walk 208 lesson: **an unconditional guarantee in a doc is the highest-value hypothesis to attack — and a 20-line harness settles it better than any amount of reasoning.** I was fairly sure from reading the eviction path that the victim is dropped on failure, but "fairly sure" isn't the standard; the harness turned it into "reproduced on seed 0, exactly one victim." The fix is just three sentences of honest qualification — but it converts a subtly-wrong promise into a precise one *and* banks an interview-grade caveat, which is worth more than the code change would have been.
