# City Hospital Billing: an upstream system for HPG

The hospital's own billing system, built the way a real hospital IT team would integrate with a payment
gateway. It raises patient bills and collects them **through HPG**, using only what any outside client gets:

- the public REST API (OAuth2 client credentials, `POST /api/v1/payments`, `POST /api/v1/refunds`, `GET`s),
- HPG's signed webhooks.

It is **detached from HPG**: its own Maven project (not a module of the HPG build), its own Spring Boot app,
its own Postgres database, its own Docker Compose project, and no shared code. It joins HPG's Docker network
only to reach the API gateway, the way a real hospital reaches a gateway over the internet.

```
 City Hospital Billing (:8095)                                    HPG
 ┌───────────────────────────────────────────┐
 │ Billing desk (Thymeleaf, login)           │
 │   save bill ─┐ one transaction            │
 │              ├─ bills row                 │
 │              └─ hpg_requests row (outbox) │
 │                 + Idempotency-Key (UUID)  │
 │ Dispatcher (every 2 s + on save) ─────────┼──► POST /api/v1/payments   Idempotency-Key: <stored key>
 │   timeout/5xx/429 → retry, SAME key,      │◄── 201 {id, checkoutUrl}  (or replay: Idempotent-Replayed: true)
 │   backoff + jitter, circuit breaker       │
 │ Webhook endpoint /hpg/webhooks ◄──────────┼─── payment.captured, refund.completed ... (HMAC signed)
 │   verify HMAC + age → dedupe → sequence   │
 │ Poller (every 15 s) ──────────────────────┼──► GET /api/v1/payments/{id}   (when webhooks are late/lost)
 │ Reconciliation (02:15 nightly / button) ──┼──► GET /api/v1/payments?from&to
 └───────────────────────────────────────────┘
        own Postgres (billing-db, :5442)
```

## Hospital billing module (how a corporate hospital bills)

Beyond payment links, the app works like the billing module of a hospital information system (HIS):

| Step | In the app | Rule |
|---|---|---|
| Registration | **Patients** → register | One patient, one **UHID** (`CH100001`) for life. Same name + mobile is refused as a duplicate. |
| Tariff | **Tariff** | A service master (consultations, labs, radiology, OT, room, nursing, pharmacy). Rate by **rate plan** (who pays) and, for inpatients, **room category** (General, Semi-private, Private, Deluxe, ICU). |
| OP visit | patient → *Open OP visit* | Registration fee on the first visit only, then the consultation. Post tests, **Make OP bill**, collect. |
| IP admission | patient → *Admit* | Admission file charge; **room rent + nursing posted automatically once per day** (per midnight, the discharge day is not charged; a job re-runs safely: one charge per day, enforced by a unique index). |
| Advance deposit | admission → *Advance deposit* | Online (HPG payment link) or counter (cash, card, UPI with reference). Receipted `RCT-...`. |
| Charges | admission → *Post a charge* | Priced from the tariff; pharmacy and consumables at the issued amount. A wrong charge is **cancelled with a reason**, never deleted. |
| Interim bill | *Interim bill* | Running statement (`INT-...`), changes nothing. **Visits & admissions** shows each inpatient's exposure: charges not covered by the deposit. |
| Discharge | *Discharge and make final bill* | Charges close; **final bill** (`FIN-...`) = gross − advances and payments. Positive: collect. Negative: refund. |
| Refund of excess | *Refund through HPG* or counter | Online refunds go against the patient's own online payments, largest first; the voucher (`RFV-...`) is made when HPG reports the refund completed. |
| Settlement | automatic | Bill and admission become **SETTLED** when the balance is zero. Money that arrives late (a link paid after the counter collected) reopens it as REFUND_DUE. |

How the two halves fit: every online amount is an ordinary payment link (outbox + Idempotency-Key + webhooks), and
`bill_links` ties it to the admission or bill. When a link is paid or a refund completes, the billing code publishes an
event **inside the same transaction**; the HIS listener writes the receipt and re-settles the account, so the money
and the receipt commit together or not at all. Receipts are unique per link and per refund, so a webhook and a poll
reporting the same payment still give one receipt. Each admission is row-locked while its charges or money change, and
pages are read in one REPEATABLE READ snapshot so every figure on a page agrees.

### Insurance (cashless through a TPA) and corporate credit

| Step | In the app | Rule |
|---|---|---|
| Attach payer | admission → *Payer* → *Attach insurance / corporate* | Policy no., member id, sum insured, co-pay %, room-rent limit. The admission moves to the payer's **negotiated tariff** and charges already posted are re-priced. |
| Pre-authorisation | *Send to TPA*, then *Record TPA answer* | The hospital asks the TPA to guarantee an amount; the TPA approves (possibly less), queries or denies. One request open at a time. Later requests are **enhancements**. Corporates need none: their credit limit applies. |
| Final bill split | discharge | `ClaimSplitter`: **non-payables** (registration, admission file, consumables) → patient; room above the **limit** → the room is paid at the limit and charges that scale with the room (nursing, doctor visits, procedures, OT) are cut in the **same proportion** (pharmacy and diagnostics are not); **co-pay** %; then the payer pays at most what was **approved** (or the credit limit). Patient advance is deducted from the patient's share only. |
| Claim | **Claims** | Raised at discharge for the payer's share, due after the payer's credit days. **Ageing** report: outstanding per payer, not due / overdue 30 / 60 / more. |
| Settlement | *Record settlement* | Amount received (UTR), **TDS** deducted (tax, recoverable, not a loss), **disallowance** either written off or **billed to the patient**, which reopens the patient's bill. |

Sample payers (demo names): two insurers via TPAs and one employer.

### Packages, discounts with approval, GST and staff roles

| Feature | Rule |
|---|---|
| **Package** (admission → *Put this admission on a package*) | One price for a planned procedure, by room category (see **Tariff**). Included kinds of charge are shown at 0 ("In package"); the stay is included up to the package's days, pharmacy and consumables up to its limit. Implants, extra days and anything not listed are billed on top, each with its reason. |
| **Discount** (maker-checker) | Billing *requests* it (on the bill or one category, % or amount, with a reason); a manager approves or rejects on **Approvals**. The requester can never approve their own request (checked in code and by a database constraint). Max 50%. Room rent, package price and GST are not discounted. No discount for a patient with a payer (its tariff is already negotiated). |
| **GST** | Healthcare is exempt. Room rent above 5,000/day (not ICU) carries 5%; cosmetic procedures 18%. Shown on the bill as CGST + SGST halves. |
| **Roles** | Sign in as `billing`, `insurance`, `manager` or `finance` (same password as the desk account) to see each desk: billing posts charges, bills and collects; insurance handles payers and pre-auth; manager approves discounts and refunds; finance settles claims. The desk account is the administrator. |

### Cashier shifts and the day-end report

| Step | In the app | Rule |
|---|---|---|
| Open shift | **Cash shift** → *Open shift* | Counter and opening float. One open shift per cashier (unique partial index). A counter receipt or refund voucher **must** belong to the cashier's open shift (checked in code and by a database constraint, added `NOT VALID` so rows from before shifts existed are not rejected). Online (HPG) money belongs to no shift. |
| Close (blind) | *Close shift* | The cashier counts notes by denomination and declares card and UPI totals from the terminal / UPI report **without seeing the system figure**. Off by more than 100 → refused until recounted or explained (the refusal does not reveal the figure). Variance = declared − expected, stored as a generated column. The close takes `FOR UPDATE` on the shift; every receipt takes `FOR SHARE`, so no receipt can slip into a shift while it is counted. |
| Verify | shift page (manager / finance) | Someone other than the cashier (also a database check) records the bank deposit or handover reference, and a decision on any variance. |
| Day end | **Day end** (manager / finance) | Collections by mode (advances, bill payments, refunds, net) and by department; every shift with expected vs counted and status (warns about open or unverified shifts); bills raised with payer / patient share, GST, discounts, package revenue; positions now: deposits held, owed by patients, owed by payers. Print-friendly. |

All four stages of the hospital module are now in place.

## Run it (Windows)

1. Start HPG: `start-hpg.bat` (full mode: webhooks need HPG's notification service) or `start-hpg-lite.bat`
   (works too: without webhooks the poller picks the payments up).
2. Double-click `upstream\hospital-billing\start-billing.bat`. The first build takes a few minutes.
3. Get the hospital's credentials from HPG: open the HPG dashboard http://localhost:8090 → **Register and start
   onboarding**. Copy the **API key id, secret and webhook secret** (shown once). Finish onboarding: verify the
   email (code in Mailpit http://localhost:8025), submit KYC, then sign in as Operations → **KYC review** →
   Approve.
4. Open http://localhost:8095 (user `desk`, password `desk`) → **Settings**: HPG address
   `http://api-gateway:8080`, paste the key id, secret and webhook secret → **Save and test** → **Register
   webhook URL with HPG**.
5. **Patients** → register → *Admit* → send an advance deposit link → open it (on the admission page, *open checkout*) and
   pay → post charges → *Discharge* → *Refund through HPG*. Or use **Payment links** for a quick one-off bill.

On Linux/macOS/Codespaces steps 3-4 are one command: `upstream/hospital-billing/scripts/connect-demo.sh`, and
`scripts/e2e-test.sh` runs the whole story (payment, webhook, lost response, buggy client, refund,
reconciliation) and prints PASSED.

DBeaver: `localhost:5442`, database `billing`, user `billing`, password `billing`.

## What to try (the fault switches on Settings)

| Switch | What you see on the bill page | Why it matters |
|---|---|---|
| Lose HPG's first answer | attempt 1 `TIMEOUT`, attempt 2 `REPLAYED` with the **same key**, one payment at HPG | A timeout means "unknown", not "failed". Only a retry with the same key is safe. |
| Send every new request twice | two calls at once, one `SUCCESS`, one `REPLAYED` | Double-clicks and two workers grabbing one job are harmless. |
| Buggy client: new key on retry (with the first one) | attempt 2 has a **red** key and gets `409 DUPLICATE_PAYMENT`; billing links the existing payment | What goes wrong without stable keys, and why the gateway also enforces one live payment per bill. |
| HPG unreachable | requests stay `PENDING`, retry with growing delays; after ~5 failures the circuit breaker shows `OPEN` | Back off instead of hammering a struggling dependency. |

## How each problem is solved

**Never lose a payment request (transactional outbox).** Saving a bill writes the bill and an `hpg_requests` row
in **one database transaction**. A background dispatcher sends the rows. If the app crashes after saving, the
row is still there and is sent on restart; there is no "saved but never sent" and no "sent but not saved".

**Never charge twice (idempotency key).** The key is a UUID generated **when the request row is written**, stored
with it, and sent on every attempt. Retries, manual retries ("Retry (same key)") and double sends all carry it,
so HPG creates at most one payment and replays its first answer (`Idempotent-Replayed: true`). Only a genuinely
new payment (the patient's last one failed or expired) gets a new key.

**Know what to retry (`Classifier`).**

| HPG answer | Billing does |
|---|---|
| 2xx | done (a replay is fine) |
| timeout, connection error, 5xx, 429, 408 | retry later, same key; `Retry-After` respected |
| 409 `REQUEST_IN_PROGRESS`, `PAYMENT_NOT_YET_REFUNDABLE`, 403 `MERCHANT_NOT_ACTIVE` | retry later (will change by itself) |
| 409 `DUPLICATE_PAYMENT` | fetch `existingPaymentId` and link it |
| other 4xx (422 limit, 400 validation, ...) | stop; bill shows `REQUEST_REJECTED` with HPG's reason |

Retries use exponential backoff with jitter (2 s, 4 s, 8 s ... up to 5 min, each randomised between half and
full) so many clients that failed together don't retry together. After 8 attempts the request is parked as
`FAILED` (bill `SEND_FAILED`): HPG may have the payment, so a person retries it with the same key, or the
nightly reconciliation finds and links it.

**Several dispatchers, no double processing.** A request is claimed with one statement:
`UPDATE ... SET lease_until = now()+60s WHERE id = (SELECT ... FOR UPDATE SKIP LOCKED LIMIT 1) RETURNING *`.
Two app instances never take the same row, and no database transaction stays open during the HTTP call.

**Trust webhooks only when signed.** `/hpg/webhooks` is public (no login) but every delivery must carry
`X-HPG-Signature: v1=HMAC-SHA256(webhookSecret, timestamp + "." + rawBody)` and a timestamp within 5 minutes.
The raw body is verified before parsing, and the comparison is constant-time. Then:
1. **dedupe** by event id (`processed_webhook_events`, insert-if-absent): HPG retries until it gets 2xx, so
   duplicates are normal;
2. **order** by `sequence`: an older event (e.g. `payment.authorized` #4 after `captured` #6) is answered 200
   but ignored (`STALE`);
3. **apply** in the same transaction, with a row lock on the bill.

**Webhooks can be lost: poll as a safety net.** Bills waiting for payment that heard nothing for 30 s are asked
about with `GET /api/v1/payments/{id}`. The patient's return page also asks HPG; it never trusts the redirect.

**Money always wins.** A capture is accepted even if the bill already looked failed or expired (late capture). A
paid bill never moves backwards; only refunds change it.

**End-of-day reconciliation.** Lists HPG's payments for the period and compares them with bills: unknown
references, amount differences, status differences (fixed automatically where HPG's status is final), payments
billing never heard about (linked), a second captured payment for one bill (flagged: refund needed).

**Security of stored secrets.** The API key secret and webhook secret are AES-256-GCM encrypted in
`hpg_connection` (key from `BILLING_SECRETS_KEY` or a generated key file in the data volume), never shown back on
the page and never logged.

**Access tokens.** Client-credentials token cached until a minute before expiry; on a 401 it is fetched again once.

## Code map

| Package | What |
|---|---|
| `bill` | bills, refunds, status rules (`BillService`, `BillStatus`) |
| `outbox` | `Dispatcher`, `Classifier`, `Backoff`, `OutboxRepository` (claim with lease) |
| `hpg` | `HpgHttp` (timeouts, token, circuit breaker), `HpgApi`, encrypted `ConnectionStore` |
| `webhook` | `SignatureVerifier`, `WebhookService` (verify → dedupe → sequence → apply) |
| `sync` | `StatusPoller` |
| `recon` | `ReconciliationService` |
| `fault` | fault switches |
| `web` | desk pages, patient return page, `/api` for scripts, security |

Tests: `mvn verify` (from this folder, or `./mvnw -f upstream/hospital-billing/pom.xml verify` at the repo root)
runs unit tests and `BillingFlowIT`, which runs the app against WireMock (as HPG) and Postgres (Testcontainers).

## Interview answer (40 seconds)

> "I built the hospital side too, as a separate service that only uses the gateway's public API. When a bill is
> saved, the bill and an outbound request with a freshly generated Idempotency-Key go into the same transaction:
> a transactional outbox. A dispatcher claims requests with `FOR UPDATE SKIP LOCKED` and a lease, calls the
> gateway with timeouts and a circuit breaker, and classifies the answer: retry with the same key on timeouts,
> 5xx and 429 with exponential backoff and jitter; stop on business 4xx; and on 409 duplicate, link the existing
> payment. A timeout is treated as unknown, never as failed. Status comes back through HMAC-signed webhooks,
> which I verify on the raw body, dedupe by event id and order by sequence number, with polling as a safety net
> and a nightly reconciliation against the gateway's payment list. I can switch on faults (lost responses,
> double sends, a buggy client that changes keys) and show on screen that the patient is never charged twice."
