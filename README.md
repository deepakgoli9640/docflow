# Healthcare Payment Gateway (HPG)

A multi-tenant payment gateway that hospitals integrate with to collect the patient-responsibility
part of a bill. It handles payments, refunds, the ledger, notifications and reconciliation. It is
**not** a billing or insurance system.

Java 25 · Spring Boot 3.5 · Spring Cloud Gateway · Spring Security / Authorization Server ·
PostgreSQL · Flyway · Kafka · Redis · Testcontainers · Docker Compose

> **Status: all phases complete (2–8)**: the full service architecture runs end to end, with tenant-isolation
> checks, PII-masked JSON logs, metrics, distributed tracing across HTTP and Kafka, dashboards and alerts,
> an automated test for every failure scenario, CI with coverage, secret scanning and image publishing, and a
> [load test report](docs/load-test-report.md). Explaining it in an interview: [docs/interview-guide.md](docs/interview-guide.md). Testing every service end to end: [docs/testing-guide.md](docs/testing-guide.md).
>
> ```
> Hospital application ──> API Gateway (auth, routing, rate limiting)
>                            ├─> payment-service       create and manage payments
>                            ├─> refund-service        full and partial refunds
>                            ├─> transaction-service   transaction history, status, ledger
>                            └─> notification-service  hospital webhooks, patient emails
>                            └─> reconciliation-service ledger vs provider settlement (operations)
>        Kafka (payment, refund, ledger, merchant events) connects them asynchronously;
>        payment- and refund-service talk to the external payment provider (Razorpay).
> ```
>
> A **web dashboard** for hospitals and for your operations team runs on http://localhost:8090
> ([ui/dashboard](ui/dashboard/README.md)).
>
> The Razorpay adapters are tested against WireMock; they have **not yet run against the real sandbox**
> (no test keys), so local demos use a clearly labelled simulated provider. See
> [what is implemented](docs/README.md#implemented-vs-simulated) and the
> [implementation plan](docs/13-implementation-plan.md).

## Documentation

Start with [docs/README.md](docs/README.md). Architecture, lifecycles, data model, API contracts,
security, failure handling and every design decision (with alternatives) are documented there.

New to the project? Read [The Hospital Money Helpers](docs/the-hospital-money-helpers.pdf) first: an
illustrated textbook (PDF, 24 pages) that explains every feature with everyday stories, simple enough for a
school student, with a word list and a quiz.

## Repository layout

```
pom.xml                      parent POM: versions and plugins only
platform/common/             Money, UUIDv7 ids, error codes, correlation ids, masking, AES-GCM (no Spring)
platform/web-support/        Servlet plumbing: Problem Details errors, correlation filter, JWT roles, paging
services/api-gateway/        Spring Cloud Gateway: routing, JWT validation, Redis rate limiting
platform/persistence/        Shared JPA plumbing: audited base entity, column encryption, UTC clock
platform/event-contracts/    Event envelope, payment event types, topic names
platform/messaging/          Transactional outbox + Kafka relay; consumer helpers (dedupe, retry, dead-letter topics)
services/merchant-service/   Hospital onboarding, API keys, configuration, OAuth2 token issuer
services/payment-service/    Payments, state machine, idempotency, Razorpay adapter, checkout, webhooks, recovery
services/refund-service/     Full/partial refunds, atomic refundable-amount reservation, refund webhooks, recovery
services/transaction-service/ Transaction history and status, double-entry ledger, summary reports
services/notification-service/ Signed hospital webhooks and patient emails, retried with backoff
services/reconciliation-service/ Ledger vs provider settlement: CSV/API reports, matching, discrepancy workflow
ui/dashboard/                Web dashboard for hospitals and operations (static files + nginx, no build step)
deploy/docker-compose.yml    Local environment, split into profiles
deploy/postgres/init/        One database + one locked-down user per service
deploy/env/.env.example      Every setting/secret the stack reads (copy via scripts/init-env.sh)
scripts/                     init-env.sh, smoke tests
samples/http/                Ready-to-run HTTP requests (IntelliJ / VS Code REST Client)
docs/                        Architecture documentation
```

## Prerequisites

- JDK 25 (`java -version`), Docker with Docker Compose v2, `openssl`; `curl` + `jq` for the smoke test.
- No local Maven needed — use the wrapper `./mvnw`.
- Windows: run the scripts from Git Bash or WSL.

## Windows: double-click to run

Install [Docker Desktop](https://www.docker.com/products/docker-desktop/), then double-click **`start-hpg.bat`**. It
generates `deploy/env/.env`, builds the services (with your JDK 25 if installed, otherwise inside a Maven
container), starts the stack, waits until it is healthy, prints the dashboard sign-in and opens
http://localhost:8090. Double-click **`stop-hpg.bat`** to stop it.
Double-click **`reset-hpg.bat`** to delete all local data (it asks first) and start again from an empty database.

### Postman: every endpoint in one click

With the stack running, double-click **`import-postman.bat`**. It prepares a Postman collection with every API
endpoint (bodies, automatic OAuth2 tokens, Idempotency-Keys, saved ids, tests) and an *HPG local* environment
holding the operations secret from `deploy/env/.env`. Paste a Postman API key when asked and both appear in your
Postman account; press Enter instead to import the two files from `postman/out/` by hand (File > Import).
`import-postman.bat run` also runs all requests from the command line with newman (needs Node.js).
Walkthrough of every request, in order: [docs/postman-guide.md](docs/postman-guide.md), or open
`docs\postman-walkthrough.html` in a browser for a visual version with progress tick-boxes.
Linux/macOS: import `postman/HPG.postman_collection.json` and set `opsClientSecret` in an environment.

### Low-memory laptops (8 GB RAM)

The full stack needs about 2.1 GB of containers on top of Windows and Docker Desktop, which is too much for
8 GB. Double-click **`start-hpg-lite.bat`** instead: it builds and starts only the core payment flow (Postgres,
Kafka, Redis, merchant-service, payment-service, API gateway, dashboard), about **1.3 GB** measured. Hospitals,
API keys, payments, checkout, capture and cancel work; the Refunds, Transactions, Notifications and
Reconciliation pages show errors because those services are off. `stop-hpg.bat` stops it.

Also stop Docker Desktop from taking more memory than it needs: create `C:\Users\<you>\.wslconfig` with

```ini
[wsl2]
memory=3GB
swap=4GB
```

then run `wsl --shutdown` and start Docker Desktop again (this limit suits the lite stack; the dev container needs 8 GB or more). Close Chrome tabs and the IDE during the first build.
To try the other services, run their tests one module at a time (`mvnw.cmd -pl services/refund-service -am verify`)
or use a cloud machine (GitHub Codespaces, or the public demo server below).

### See the Kafka messages

Double-click **`kafka-ui.bat`** (or run `docker compose -f deploy/docker-compose.yml --profile kafka-ui up -d kafka-ui`)
with the project running, then open http://localhost:8089. Under **Topics**, open `payment.events.v1` (or any
`*.events.v1` topic) → **Messages** to see each event the outbox relay published: the key (the payment id), the
envelope (eventId, eventType, producer, correlationId, causationId, traceparent) and the payload. **Consumers** shows
each consumer group and how far behind it is (lag). It is read-only and uses about 300 MB; `stop-hpg.bat` stops it.

### Share it on the internet from your PC

With the project running, double-click **`share-hpg.bat`**. It installs
[cloudflared](https://github.com/cloudflare/cloudflared) with winget the first time, opens a free Cloudflare quick
tunnel to the dashboard and prints a public `https://<random-words>.trycloudflare.com` address. No Cloudflare
account, domain or router change is needed. Patient payment links (`checkoutUrl`) point at that address, so they
also open on a phone. Only the dashboard is shared; it forwards `/api`, `/oauth2` and `/checkout` to the gateway,
and Postgres, Kafka, Mailpit and the services stay private. Payments stay simulated.

The address works while the PC is on and the project is running, and closing the window doesn't stop it. It is a new
address each time you share. Double-click **`unshare-hpg.bat`** to stop sharing; `stop-hpg.bat` stops it too.
Quick tunnels are meant for demos and testing; for a permanent address use the public demo server below.

## GitHub Codespaces

Open a codespace on this repository (**Code → Codespaces**, 4-core machine): it installs everything, builds the
services and starts the whole stack with demo data by itself, in about 12–15 minutes the first time. Then
`./scripts/run-postman.sh` runs every Postman request. Ports, Postman desktop and free-hour tips:
[docs/codespaces.md](docs/codespaces.md).

The same container also runs on your own computer with VS Code **Dev Containers** (Docker Desktop with 8 GB or
more for Docker): [docs/dev-containers.md](docs/dev-containers.md).

**Databases:** double-click `open-db.bat` to open any service's database in psql or pgAdmin (works with
`start-hpg.bat` and with the dev container).
For DBeaver, double-click `open-dbeaver.bat` (or run `./scripts/open-dbeaver.sh` on Linux, macOS or Git Bash) and
pick a database or all six. Each opens connected, with an SQL editor, as the `postgres` superuser, under an **HPG**
folder. The connections are temporary, so running it again never creates duplicates.
**Both at once:** `open-tools.bat` (or `./scripts/open-tools.sh`) starts Kafka UI and opens it in the browser, and
opens all six databases in DBeaver (`open-tools.bat payment_db` for just one).

## Public demo server (cloud)

On a fresh Ubuntu 22.04/24.04 server with about 4 GB RAM (AWS, Google Cloud, Azure, DigitalOcean, ...), open ports
80 and 443 in its firewall / security group, then run:

```bash
git clone https://github.com/deepakgoli9640/docflow.git && cd docflow && sudo ./scripts/cloud/setup-server.sh
```

It installs Docker, builds and starts the stack, and puts Caddy in front with automatic HTTPS. Without a domain the
site is at `https://<server-ip-with-dashes>.sslip.io`; with your own, run `sudo DOMAIN=hpg.example.com ./scripts/cloud/setup-server.sh`
after pointing its DNS at the server. Only ports 80/443 are public; payments stay simulated. Run it again to update.

**Oracle Cloud Always Free** works well (an Ampere ARM server with 4 cores and 24 GB RAM at no cost; every image the
stack uses has an ARM64 build): create a `VM.Standard.A1.Flex` instance with 4 OCPUs / 24 GB and the Canonical Ubuntu
24.04 image, add ingress rules for TCP 80 and 443 (source `0.0.0.0/0`) to the subnet's security list, then SSH in
(`ssh ubuntu@<public-ip>`) and run the command above. The script also opens 80/443 in the iptables rules that
Oracle's Ubuntu images ship with.
No SSH needed for the setup: paste [scripts/cloud/oracle-cloud-init.sh](scripts/cloud/oracle-cloud-init.sh) into
*Show advanced options → Management → Initialization script* when creating the instance, and the server deploys itself
on first boot (progress in `/var/log/hpg-setup.log`).

## Google Cloud Run

One command deploys every service to Cloud Run, with Cloud SQL, Secret Manager and a private Kafka + Redis
VM (or your own managed Kafka and Redis). Run it from Google Cloud Shell:

```bash
PROJECT_ID=my-gcp-project ./scripts/cloud/deploy-cloud-run.sh            # deploy or update
PROJECT_ID=my-gcp-project ./scripts/cloud/deploy-cloud-run.sh destroy --yes
```

Only the API gateway and dashboard are public. What it creates, costs, real Razorpay/SMTP/SMS settings and
troubleshooting: [docs/cloud-run.md](docs/cloud-run.md).

## Quick start

```bash
# 1. Generate deploy/env/.env with random secrets (git-ignored)
./scripts/init-env.sh

# 2. Build and run all tests (unit + Testcontainers integration tests; Docker must be running)
./mvnw verify

# 3a. Run everything in Docker (~2.1 GB RAM in total, measured)
./mvnw -DskipTests package
docker compose -f deploy/docker-compose.yml --profile infra --profile core \
  --profile refund --profile transactions --profile notify --profile recon --profile dashboard up -d --build
#     add `--profile obs` (and HPG_TRACE_EXPORT=true) for Prometheus, Grafana, the OpenTelemetry Collector and Jaeger (~250 MB more)
#     add `--profile auth` for single sign-on (Keycloak); seed-demo-data.sh then also creates SSO users
./scripts/seed-demo-data.sh       # optional: demo data + sign-in details for the dashboard

# 3b. ...or only infrastructure in Docker and the service from your IDE / terminal
docker compose -f deploy/docker-compose.yml --profile infra up -d
./mvnw -pl services/merchant-service spring-boot:run -Dspring-boot.run.profiles=local
./mvnw -pl services/api-gateway      spring-boot:run -Dspring-boot.run.profiles=local
#    (in the IDE: run MerchantServiceApplication / ApiGatewayApplication with active profile "local")

# 4. Exercise the flows through the gateway (uses the SIMULATED provider by default)
./scripts/smoke-test-phase2.sh
./scripts/smoke-test-phase3.sh
./scripts/smoke-test-phase4.sh    # payment -> Kafka -> refund, transactions, notifications
./scripts/smoke-test-phase6.sh    # ledger -> reconciliation against a settlement CSV
./scripts/smoke-test-phase7.sh    # tenant isolation, role matrix, PII-free logs with trace ids
./scripts/smoke-test-phase9.sh    # SMS, settlement postings, disputes
./scripts/chaos-test.sh           # kill services / pause Kafka / stop Postgres under load; nothing lost or doubled

# Stop (add -v to also delete the database volume)
docker compose -f deploy/docker-compose.yml --profile '*' down
```

| URL | What |
|---|---|
| http://localhost:8080 | API gateway (the only entry point clients use) |
| http://localhost:8090 | Dashboard for hospitals and operations |
| http://localhost:8081/swagger-ui.html | merchant-service OpenAPI / Swagger UI |
| http://localhost:8082/swagger-ui.html | payment-service OpenAPI / Swagger UI |
| http://localhost:8083/swagger-ui.html | refund-service OpenAPI / Swagger UI |
| http://localhost:8084/swagger-ui.html | transaction-service OpenAPI / Swagger UI |
| http://localhost:8085/swagger-ui.html | notification-service OpenAPI / Swagger UI |
| http://localhost:8086/swagger-ui.html | reconciliation-service OpenAPI / Swagger UI |
| http://localhost:8025 | Mailpit: every email the system sends locally |
| http://localhost:8089 | Kafka UI (`kafka-ui` profile; `kafka-ui.bat` on Windows): topics, every event the outbox relay sent, consumer groups and lag. Read-only |
| http://localhost:8090/auth/admin | Keycloak admin console (`auth` profile; user `admin`, password `KC_BOOTSTRAP_ADMIN_PASSWORD` in deploy/env/.env) |
| http://localhost:3000 | Grafana (`obs` profile): payments, provider, event pipeline, recon & ledger dashboards |
| http://localhost:9090 | Prometheus (`obs` profile): targets and alert rules |
| http://localhost:16686 | Jaeger (`obs` profile, `HPG_TRACE_EXPORT=true`): traces across gateway, services, SQL and Kafka, via the OpenTelemetry Collector |
| http://localhost:8080/checkout/{token} | Hosted checkout page (the `checkoutUrl` of a payment) |

Run a single module's tests: `./mvnw -pl services/merchant-service -am verify`.
Unit tests only (no Docker): `./mvnw test`.

## Try it by hand

```bash
GW=http://localhost:8080
# Register (public) - the response contains an API key secret and webhook secret, shown once
curl -s -X POST $GW/api/v1/merchants -H 'Content-Type: application/json' \
  -d '{"legalName":"City Hospital Pvt Ltd","displayName":"City Hospital","contactEmail":"billing@city.example"}' | jq

# Exchange the key for a 15-minute access token
TOKEN=$(curl -s -u "<keyId>:<keySecret>" -d grant_type=client_credentials $GW/oauth2/token | jq -r .access_token)
curl -s -H "Authorization: Bearer $TOKEN" $GW/api/v1/merchants/me | jq
```

### The hospital's side: City Hospital Billing (upstream system)

[`upstream/hospital-billing`](upstream/hospital-billing/README.md) is a separate Spring Boot app with its own
database: a hospital billing system that collects bills through HPG's public API, the way a real client would.
It shows the client half of every reliability pattern: transactional outbox, Idempotency-Key generated once and
reused on retries, backoff with jitter, a circuit breaker, HMAC-verified webhooks with de-duplication, polling as
a safety net and nightly reconciliation, plus fault switches to break things on purpose. Start HPG, then
`upstream\hospital-billing\start-billing.bat` (or `docker compose -f upstream/hospital-billing/docker-compose.yml up -d --build`),
and open http://localhost:8095 (desk / desk).

### Onboard a hospital the real way

A new hospital is not live at once. It registers, verifies its email with a 6-digit code, submits KYC
(PAN, GSTIN, registration number, bank account, which is checked by a simulated Rs 1 "penny drop"), and
operations approve it, which activates it. Try it in any of three ways:

- Dashboard http://localhost:8090 → **Register and start onboarding**. Read the code in Mailpit
  (http://localhost:8025), fill in KYC, then sign in as Operations → **KYC review** → Approve.
- Postman folder *A. Hospital onboarding* (reads the code from Mailpit by itself).
- `./scripts/smoke-test-onboarding.sh` (every step, including the failure cases).

Rules, data and the interview answer: [docs/14-merchant-onboarding.md](docs/14-merchant-onboarding.md).
Test scripts skip onboarding with `"overrideOnboarding": true` on `/activate` (audited).

More requests: [samples/http/merchant.http](samples/http/merchant.http),
[samples/http/payment.http](samples/http/payment.http),
[samples/http/refund-transaction-notification.http](samples/http/refund-transaction-notification.http),
[samples/http/reconciliation.http](samples/http/reconciliation.http).

## Load test

```bash
java scripts/load/LoadTest.java --rate 40 --duration 60 --merchants 8   # JDK only
# or: k6 run -e OPS_SECRET=... scripts/load/payments.js
```

Results and what limits throughput: [docs/load-test-report.md](docs/load-test-report.md).

## Kubernetes and high availability

A Helm chart ([deploy/helm/hpg](deploy/helm/hpg)) runs every service with 2+ replicas, autoscaling,
disruption budgets, health probes, zero-downtime rolling updates, NetworkPolicies and hardened pods;
PostgreSQL (CloudNativePG, synchronous replica) and Kafka (Strimzi, 3 brokers) come from operators. See
[deploy/k8s/README.md](deploy/k8s/README.md). `./scripts/ha-check.sh` runs the smoke tests against two replicas
of every service.

## CI/CD

GitHub Actions ([.github/workflows/ci.yml](.github/workflows/ci.yml)) on every push and pull request:
build and all tests (Testcontainers), a coverage table in the job summary (JaCoCo reports as artifacts) and
a gitleaks secret scan, and Kubernetes manifest validation (helm lint + kubeconform). On `master` it also pushes an image per service to GitHub Container Registry:
`ghcr.io/<owner>/hpg-<service>:<commit>` and `:latest`.

### Payment provider

`deploy/env/.env` → `HPG_PAYMENT_PROVIDER=simulated` (default from `init-env.sh`) runs an in-memory
**simulated** provider: no money moves, the checkout page says so. To use Razorpay, set
`HPG_PAYMENT_PROVIDER=razorpay` and the three `RAZORPAY_*` **test-mode** values, then follow
[docs/razorpay-sandbox-checklist.md](docs/razorpay-sandbox-checklist.md). If you created your `.env`
during Phase 2, add the line `HPG_PAYMENT_PROVIDER=simulated` to it (or re-run `init-env.sh --force`).
