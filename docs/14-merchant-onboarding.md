# 14. Hospital onboarding (email verification + KYC)

How a hospital goes from "signed up" to "taking live payments", the rules at each step, and how it
compares with real payment gateways (Razorpay, Stripe, PayU).

## The flow

```
HOSPITAL (website / dashboard)                 HPG                                      OPERATIONS
1. Register  POST /api/v1/merchants  ───────►  merchant PENDING_ACTIVATION
   (public, rate-limited per IP)               API key + webhook secret (shown once)
                                               6-digit code emailed (after commit) ──►  Mailpit locally
2. Verify email                                bcrypt hash of the code, 10 min,
   POST /me/email-verification/confirm ──────► 5 wrong tries lock it, 1 resend/min, 5/hour
3. Submit KYC  PUT /me/kyc  ─────────────────► format checks (PAN, GSTIN contains PAN, IFSC)
   business type, PAN, GSTIN, registration no.  bank check ("penny drop": Rs 1 credit,
   signatory, bank account                      bank returns the holder name)
                                               name match against the legal name
                                               PAN/GSTIN/account encrypted (AES-256-GCM)
                                               kyc_status SUBMITTED  ───────────────►  KYC review queue
                                                                                        (oldest first)
4.                                             ◄── POST /admin/merchants/{id}/kyc/approve  (or reject + note)
                                               one transaction: KYC APPROVED + merchant ACTIVE
                                               + audit + merchant snapshot to the outbox
5. Payments work once the snapshot reaches payment-service (Kafka, seconds). Decision emailed.
```

The hospital gets its API key at step 1 on purpose: like Stripe's and Razorpay's test keys, it lets the
hospital's developers build the integration while the review runs. Until approval every payment is refused
with `403 MERCHANT_NOT_ACTIVE`.

## Rules (all enforced in merchant-service)

| Rule | Where | Error |
| --- | --- | --- |
| Activation of a never-active hospital needs verified email + approved KYC | `MerchantOnboardingService.activate` | `409 ONBOARDING_INCOMPLETE` with `missingSteps` |
| Operations can override (KYC done on paper); audited with `onboardingOverride` and `skippedSteps` | `"overrideOnboarding": true` | |
| Code: 6 digits, 10 minutes, stored as a bcrypt hash | `EmailVerificationService` | `422 VERIFICATION_CODE_EXPIRED` |
| 5 wrong codes lock the code; the counter survives the failed request (`noRollbackFor`) | `confirm` | `422 VERIFICATION_CODE_INVALID` (`remainingAttempts`), `409 VERIFICATION_CODE_LOCKED` |
| New code at most once a minute and 5 times an hour; a new code kills the old one | `EmailVerification.requireCanResend` | `429` with `retryAfterSeconds` |
| Emails go out only after commit, never for a rolled-back change; failures are logged, not thrown; the code is never logged | `AfterCommit`, `SmtpOnboardingMailer` | |
| KYC needs a verified email and a PENDING_ACTIVATION hospital; it can be corrected until approved | `KycService.submit` | `409 EMAIL_NOT_VERIFIED`, `409 KYC_NOT_ALLOWED` |
| GSTIN characters 3-12 must be the PAN | `KycService` | `422 INVALID_KYC_DETAILS` |
| Approval needs bank check `VERIFIED` | `MerchantKyc.approve` | `409 BANK_ACCOUNT_NOT_VERIFIED` |
| Only `SUBMITTED` KYC can be approved or rejected | `MerchantKyc` | `409 KYC_NOT_IN_REVIEW` |
| Hospital sees PAN/GSTIN masked; operations see them in full; the account number is only ever shown as `XXXXXX1234` | `KycResponse` | |
| PAN, GSTIN and account number are never written to the audit log | `KycService` | |
| Concurrent requests for one hospital are serialised by a row lock on the merchant | `MerchantLookup.requireForUpdate` | |

## The simulated bank check

`SimulatedBankAccountVerifier` stands in for a penny-drop API (Razorpay Fund Account Validation, Cashfree,
Decentro). Like the payment simulator, the account number picks the answer:

| Account number ends in | Bank says | Result |
| --- | --- | --- |
| `0000` | credit bounced, account does not exist | `FAILED` |
| `1111` | holder is RAMESH KUMAR | `NAME_MISMATCH` |
| anything else | holder is the name you typed | `VERIFIED` if it matches the legal name, else `NAME_MISMATCH` |

`NameMatcher` ignores case, punctuation, word order and legal suffixes ("Pvt Ltd" = "Private Limited",
"The", "&" = "and"), and allows one different word only in long names.

## Data

`V4__merchant_onboarding.sql`: `merchants.email_verified_at`, `merchants.kyc_status` (on the merchant row so
lists and the review queue need no join), `merchant_email_verifications` (one code per merchant),
`merchant_kyc` (latest submission; the audit log keeps the history). Merchants that were already active are
marked verified and approved by the migration.

## Try it

- **Dashboard:** http://localhost:8090 → *Register and start onboarding*. The code is in Mailpit
  (http://localhost:8025). Then sign in as Operations → *KYC review*.
- **Postman:** folder *A. Hospital onboarding*: it reads the code from Mailpit for you.
- **Script:** `./scripts/smoke-test-onboarding.sh` runs every step, including a wrong code, a bank name
  mismatch, a rejection and a resubmission, then creates a payment.
- **DBeaver / psql** (`merchant_db`): `merchants`, `merchant_email_verifications`, `merchant_kyc`
  (look at `pan_enc`: ciphertext), `merchant_audit_log`.

## Real gateways vs HPG

| Real-world step | HPG |
| --- | --- |
| Sign-up, test keys at once | Yes (one key; no separate test/live keys) |
| Email OTP | Yes. Phone OTP: not built (would reuse the same table and rules) |
| Business KYC: PAN, GSTIN, registration | Yes, format and PAN/GSTIN consistency checks. Real gateways also verify them against government sources and collect document uploads |
| Bank account penny drop + name match | Yes (simulated provider) |
| Human review, approve / reject with reason | Yes, audited and emailed |
| Risk-based limits at approval | Default limits; operations can change configuration afterwards |
| Ongoing monitoring, re-KYC | Suspend / deactivate exist; no automated risk rules |

## Interview answer (30 seconds)

> "A hospital self-registers and immediately gets sandbox-style API keys, but it stays PENDING_ACTIVATION.
> It verifies its email with a 6-digit OTP that we store as a bcrypt hash, with expiry, attempt limits and
> resend rate limits; the failed-attempt counter commits even though the request fails, otherwise you
> could brute-force it. Then it submits KYC: PAN, GSTIN (which must contain the PAN), registration number
> and a bank account. We run a penny drop and fuzzy-match the account holder name against the legal name.
> Sensitive fields are AES-GCM encrypted and never audited. Operations review a queue; approval flips KYC
> to APPROVED and the merchant to ACTIVE in one transaction and writes a snapshot to the outbox, so the
> gateway and payment-service learn within seconds. Emails are sent after commit only. There's an audited
> override for offline KYC."
