# D26 · `terraform plan` wants to shrink the prod database — nobody edited the code

> Skill: Terraform state-drift debugging (desired state vs real world). Related mechanism: [`../interview-notes/08-linux-networking-cloud-iac.md`](../interview-notes/08-linux-networking-cloud-iac.md) (IaC), [`../comprehension/`](../comprehension/). Grounded in `infra/terraform/aws/rds.tf` (RDS with storage autoscaling) and `versions.tf` (S3 backend + lockfile).

---

## Page (symptom)

Two things land in the same week:

1. **CI's scheduled `terraform plan` is never clean.** It perpetually wants to change the prod RDS:
   `~ allocated_storage = 187 -> 50`. Every run. Nobody touched `rds.tf` — it still says `allocated_storage = 50`. If someone ran `apply`, it would try to **shrink** the database.
2. **A manual fix got reverted.** During an incident last night an on-call engineer bumped the RDS **instance class** in the AWS console (`db.r6g.large → db.r6g.2xlarge`) to ride out a load spike. It helped. This morning a routine `terraform apply` (unrelated change) **reverted it to `db.r6g.large`** — and the load spike was still on, so latency blew up again until someone re-bumped it.

Both are "Terraform wants reality to match the code, but reality moved **out of band**." The question is *why each drifted*, whether Terraform is right to revert it, and how to stop the dangerous one.

**Before details: what is "drift", and why is a `plan` that wants to shrink storage a *different* kind of drift from the reverted instance class?**

---

## What you can see (signals)

<details>
<summary>Signals available</summary>

- `terraform plan`: `~ allocated_storage = 187 -> 50` on `aws_db_instance.postgres`, on **every** run, with no code change.
- `rds.tf`: `allocated_storage = 50`, `max_allocated_storage = 200` (**storage autoscaling** is enabled — AWS grows storage automatically under pressure).
- CloudTrail: `ModifyDBInstance` events — one set by **`rds.amazonaws.com`** (autoscaling grew 50→187 over time), one by an **IAM user** last night (instance class bump).
- `versions.tf`: S3 backend, `use_lockfile = true` (state is locked during apply; concurrent applies can't corrupt it).
- No `lifecycle { ignore_changes = ... }` on the DB instance for storage.
- The nightly `apply` runs from CI on merge to `main`; `plan` is **not** gated as a required clean check.
</details>

---

## Your move

1. Define drift. Why does the `allocated_storage` plan recur forever while the instance-class revert happened only once?
2. For the storage drift: is Terraform "wrong"? What would `apply` actually do, and why is that dangerous?
3. For the instance-class revert: who *should* win — the console or the code — and what does that tell you about the real fix?
4. Give the specific fix for each, using real Terraform features. Which attributes belong in `ignore_changes` and which must never?
5. How do you *detect* drift before it bites (before someone runs `apply`), and what role does state locking play that drift detection doesn't?

---

## Walkthrough

<details>
<summary>Diagnostic tree → root cause → fix</summary>

**Drift, and why one recurs (Q1).** **Drift** = the real infrastructure no longer matches Terraform's recorded state / the code's desired state, because something changed it **out of band**. The `allocated_storage` drift **recurs** because its source is **continuous and automatic**: RDS storage autoscaling keeps growing the volume (50→187→…) whenever the DB needs space, and Terraform's code still declares `50`, so **every** `plan` sees a difference and wants to "correct" it. The instance-class revert was **one-shot**: a human made a single change, Terraform reverted it once on the next apply, and (unless the human redoes it) there's nothing to keep re-drifting.

**Is Terraform wrong about storage (Q2).** Terraform isn't "wrong" — it's doing exactly its job: reconcile reality to the declared desired state (`50`). But the declared state is **wrong for an attribute AWS legitimately manages**. An `apply` would attempt to set `allocated_storage` back to 50 — RDS **refuses to shrink** storage, so at best the apply errors; at worst, combined with other changes, it's a destructive surprise. The point: when you enable storage autoscaling you have **delegated that attribute to AWS**, so Terraform must **stop managing it**.

**Who should win, console or code (Q3).** For anything Terraform manages, **the code must win** — that's the entire value of IaC (reproducible, reviewed, auditable). The on-call console bump *felt* right but created an undocumented, un-reviewed production state that the next apply correctly erased. The lesson isn't "let the console win"; it's that an urgent manual change must be **codified immediately** (open a PR bumping `var.db_instance_class`, or at minimum `terraform apply` with the change in code) so the source of truth and reality agree. A manual change that outlives the incident without being codified is a **time bomb** waiting for the next apply.

**The fixes (Q4).**
- **Storage:** add to `aws_db_instance.postgres`:
  ```hcl
  lifecycle {
    ignore_changes = [allocated_storage]   # AWS storage autoscaling owns this now
  }
  ```
  Terraform keeps managing everything else but stops fighting AWS over the grown size. (AWS's own docs recommend exactly this when `max_allocated_storage` is set.)
- **Instance class:** the opposite — **do not** ignore it. Codify the intended size: change `var.db_instance_class` in the environment tfvars via PR so code and reality match, then apply. `instance_class` is a deliberate, reviewable capacity decision — it belongs **in** the code, never in `ignore_changes`.
- **Rule of thumb:** `ignore_changes` is for attributes a **system** legitimately mutates (autoscaled storage, autoscaling group desired-count, tags injected by a controller). It is **not** a way to tolerate humans editing prod by hand — that just hides drift.
- Keep `prevent_destroy = true` on the DB so no plan can ever delete it.

**Detect before it bites + locking (Q5).** Run `terraform plan` on a **schedule** (nightly / pre-apply) as a **required, must-be-empty** check and **alert on a non-empty plan** — a dirty plan means reality diverged, investigate *before* the next apply blindly reconciles it. That's **drift detection**. Separately, **state locking** (the S3 `use_lockfile` already configured) solves a *different* problem: it stops **two applies running at once** from interleaving writes and **corrupting the state file** — it does nothing about out-of-band changes. You need **both**: locking for concurrency safety, scheduled `plan` for drift visibility.

**Root cause:** two out-of-band changes. (1) RDS **storage autoscaling** (an AWS-managed attribute) grew `allocated_storage`, but the code didn't `ignore_changes` it, so every `plan` wants to revert it — a perpetual, potentially destructive drift. (2) An **un-codified console** instance-class bump was correctly clobbered by the next apply because code is the source of truth — the fix is to codify urgent changes, not to let the console win.

**Confirm the fix:** after adding `ignore_changes = [allocated_storage]` and codifying the instance class, a fresh `terraform plan` is **clean** (empty) — no phantom storage shrink, and the instance class in code matches reality. The scheduled plan check stays green; a future real drift makes it go red and pages.
</details>

---

## Reproduce / test (apne haath se)
```bash
# You can see the mechanism without AWS, by making state and config disagree on any resource:
cd infra/terraform/aws
terraform plan            # with autoscaling grown in reality, shows: ~ allocated_storage = <grown> -> 50
# Simulate "AWS changed it out of band" locally with a null_resource + a changed variable, OR reason from the plan.
# The fix is code, not a command:
#   add  lifecycle { ignore_changes = [allocated_storage] }  to aws_db_instance.postgres
terraform plan            # now clean: Terraform no longer fights AWS over the autoscaled size
# Drift detection in CI: a scheduled `terraform plan -detailed-exitcode` (2 = changes) that FAILS the job on drift.
```
**Proved:** a declared attribute that a system also mutates drifts on every plan until you `ignore_changes` it; an un-codified manual change is reverted by the next apply because code is the source of truth. `-detailed-exitcode` turns "is there drift?" into a CI gate.

## The pattern

- **Drift = reality changed out of band.** Two flavors: **system-driven & recurring** (autoscaling, controllers) → `ignore_changes`; **human & one-shot** (console edit) → codify it, don't tolerate it.
- **`ignore_changes` is for attributes a *system* owns, never a license for manual prod edits.** Misusing it hides real drift.
- **Code is the source of truth.** An urgent manual change must become a PR immediately, or the next `apply` erases it at the worst time.
- **Detect drift with a scheduled, must-be-empty `terraform plan` (`-detailed-exitcode`) that pages** — don't discover drift *during* an apply.
- **State locking ≠ drift detection.** Locking (S3 `use_lockfile`) stops concurrent applies corrupting state; it says nothing about out-of-band changes. You need both.
- **`prevent_destroy` on stateful resources** (DB) so no plan can ever delete the thing that holds the data.

> Grounded in: `infra/terraform/aws/rds.tf` (storage autoscaling 50→200, the real recurring-drift source), `versions.tf` (S3 backend + `use_lockfile`), and the repo's CI (`terraform fmt + validate` runs; a scheduled drift `plan` is the add-on this drill argues for). The IaC half of the debugging series — most other drills are app/k8s-layer; this one is infra/state.
