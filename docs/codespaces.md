# HPG in GitHub Codespaces

A codespace sets itself up: it installs Java 21, Docker and Node, builds every service, and starts the whole
stack with demo data. You only open it and wait.

To run the same setup on your own computer with VS Code Dev Containers, see [dev-containers.md](dev-containers.md).

## Create it (once)

1. On https://github.com/deepakgoli9640/docflow: **Code → Codespaces → ⋯ → New with options**.
2. Branch **master**, machine type **4-core** (16 GB; smaller machines are not offered), **Create codespace**.
3. Wait. The first time takes about **12–15 minutes**: setup builds everything once (`.devcontainer/post-create.sh`),
   then `.devcontainer/start.sh` starts HPG. The terminal ends with **"HPG is running."**

Every later start only runs `start.sh` (1–3 minutes): the build is kept.

Tracing is on from the start: `start.sh` also starts Jaeger, Grafana, Prometheus and the OpenTelemetry Collector
(about 1 GB more), and the dashboard shows **View trace ↗** after each action. To leave them out:
`HPG_OBS=0 bash .devcontainer/start.sh`.

## Open it

The **Ports** tab lists everything. Click the globe icon to open one in your browser:

| Port | What |
|---|---|
| 8090 | Dashboard |
| 8080 | API gateway |
| 8025 | Mailpit: the emails patients receive |
| 3000 | Grafana |
| 16686 | Jaeger: every step of each request ([Trace a click](#trace-a-click-every-step-it-runs)) |

Demo sign-in details (hospital API key, operations secret): `cat .devcontainer/.state/seed-output.txt`

## Postman

**Easiest, in the codespace terminal**: every request of the collection, with its checks:
```bash
./scripts/run-postman.sh
```
It should end with 128 checks, 0 failed. Watch the hospital's webhooks with `docker logs -f hook-receiver`.

**Inside VS Code**: the Postman extension is installed. Import `postman/HPG.postman_collection.json`, create an
environment with `baseUrl` = `http://localhost:8080` and `opsClientSecret` = the value after
`HPG_OPS_CLIENT_SECRET=` in `deploy/env/.env`.

**Postman desktop on your own computer**: forwarded ports are private (they need your GitHub login), so:
1. Ports tab → right-click **8080** → **Port Visibility → Public**, and copy its address.
2. In Postman: *Import → Link* →
   `https://raw.githubusercontent.com/deepakgoli9640/docflow/master/postman/HPG.postman_collection.json`
3. Environment: `baseUrl` = the port-8080 address (no trailing `/`), `opsClientId` = `ops-console`,
   `opsClientSecret` = the value from `deploy/env/.env`.
4. For the settlement upload (H1), download `samples/settlement/discrepancies.csv` from the codespace
   (right-click → Download) and pick it in the request's *Body → form-data → file*.

Anyone with a public port's address can call it: set it back to **Private** when you are done.

## Databases

The codespace has Microsoft's **PostgreSQL** extension (elephant icon in the side bar). **Add Connection** with
server `localhost`, port `5432`, user `postgres`, database `postgres`, and the password from
`grep '^POSTGRES_PASSWORD=' deploy/env/.env | cut -d= -f2-`. All six service databases (`merchant_db`,
`payment_db`, `refund_db`, `transaction_db`, `notification_db`, `recon_db`) then appear with their tables. Look,
but avoid editing rows by hand: services can get out of step.

In the terminal instead: `docker compose -f deploy/docker-compose.yml exec postgres psql -U postgres -d payment_db`

## Everyday commands

| Task | Command |
|---|---|
| Restart HPG | `bash .devcontainer/start.sh` |
| After `git pull` (new code) | `bash .devcontainer/start.sh --rebuild` |
| Service logs | `docker compose -f deploy/docker-compose.yml logs -f payment-service` |
| Fresh database | `docker compose -f deploy/docker-compose.yml --profile '*' down -v && rm -rf .devcontainer/.state && bash .devcontainer/start.sh` |
| Tests | `./mvnw verify` (uses Docker; takes a while on 4 cores) |
| Paid payments to try refunds on | `./scripts/make-refundable-payment.sh` (prints `PAYMENT_ID=…`; `--count 10` for ten; amount optional, e.g. `1500.00`) |
| See every service, method and line a click runs | `./scripts/record-click.sh up`, then `start` / click / `stop` ([inspect-a-click.md](inspect-a-click.md)) |
| See every step of a click in Jaeger | Click **View trace ↗** in the dashboard after an action; for each Java method too: `./scripts/record-click.sh up` ([below](#trace-a-click-every-step-it-runs)) |

## Trace a click (every step it runs)

Click something in the dashboard and see every step it ran in Jaeger: each service, each method, each SQL
statement and each Kafka message, with timings. Run the commands in the terminal (**Ctrl+`**).

**1. Update and rebuild** (only after `git pull` brought new code):

```bash
cd /workspaces/docflow
git pull
bash .devcontainer/start.sh --rebuild
```

**2. Turn on method steps.** The codespace already runs Jaeger, so every action is traced (HTTP, SQL, Kafka).
To also see each Java method (`RefundController.create` → `RefundService.create` → …), start inspect mode:

```bash
./scripts/record-click.sh up
```

It keeps tracing on because Jaeger is running (`OBS=1` forces it). If the codespace has just opened, it may say
*waiting for it*: it waits for the codespace's own start (`start.sh`) to finish first.

**3. Make a payment you can refund** (copy the `PAYMENT_ID=…` it prints):

```bash
./scripts/make-refundable-payment.sh
```

**4. Open the dashboard and Jaeger.** `./scripts/record-click.sh up` prints both links at the end (Ctrl+click
to open), and warns if Jaeger is not answering. To print them again:

```bash
echo "Dashboard: https://${CODESPACE_NAME}-8090.${GITHUB_CODESPACES_PORT_FORWARDING_DOMAIN}"
echo "Jaeger:    https://${CODESPACE_NAME}-16686.${GITHUB_CODESPACES_PORT_FORWARDING_DOMAIN}"
```

Or use the **Ports** tab: the globe icon on **8090** and on **16686**. If **16686** is not listed (codespaces
created before tracing was added), click **Add Port** and type `16686`.

**5. Do the click.** Sign in to the dashboard with the hospital key (`cat .devcontainer/.state/seed-output.txt`),
then **Refunds → New refund**: paste the payment ID, amount `200.00`, a reason, submit.

**6. See every step.** A bar appears bottom left: `Last action  POST /api/v1/refunds  201  View trace ↗`. Click
**View trace ↗**: your codespace's Jaeger (`…-16686.app.github.dev`) opens in a new tab with the whole tree:

```
dashboard  click "Refund"                    ← the click in the browser
  dashboard  POST /api/v1/refunds            ← which frontend code called it (hospital.js:272 ← ui.js:230)
    api-gateway → refund-service  POST /api/v1/refunds
      RefundController.create
        RefundService.create
          IdempotencyService.findReplay → IdempotencyStore.find → SQL
          RefundablePaymentStore.find / reserve → SQL
          RefundTransitions.created → SQL
            notification-service, transaction-service: Kafka consumers …
          RefundProcessor.submit → RefundTransitions.apply → … reconciliation-service
```

- *Trace not found*: wait about 5 seconds and reload (spans are sent in batches).
- GitHub asks you to sign in or continue: accept; the ports are private to you.
- Names cut short: drag the divider next to **Service & Operation** to the right.
- Click any step for details: class and method, SQL (with `?`, never values), errors in red.

Any action works (payments, captures, settings…), not only refunds; page loads (GETs) do not show the bar. To
trace more, repeat steps 3, 5 and 6.

**7. Finish** (back to normal services: no method steps; Jaeger and View trace stay on):

```bash
./scripts/record-click.sh down
```

More (which lines ran, stepping in the debugger, what does not appear as a step): [inspect-a-click.md](inspect-a-click.md).

## Claude Code

The codespace comes with Claude Code (the `claude` command and its VS Code extension).
1. In the terminal run `claude` and sign in with your Claude account. If the browser says it is done but the
   terminal keeps waiting, copy the code the browser shows and paste it into the terminal.
2. Your sign-in survives stops, starts and rebuilds of this codespace.
3. To skip signing in on every **new** codespace: on your own computer run `claude setup-token`, then add the
   token at https://github.com/settings/codespaces → **Secrets → New secret**, name `CLAUDE_CODE_OAUTH_TOKEN`,
   repository `deepakgoli9640/docflow` (or use `ANTHROPIC_API_KEY` with an API key instead).

## Free hours

GitHub Free includes **120 core-hours a month**, so **30 hours** on this 4-core machine, plus 15 GB storage.
The spending limit is USD 0 by default, so you are not charged when it runs out.
- **Stop** the codespace when you finish (github.com/codespaces → ⋯ → Stop). It also stops after 30 minutes idle.
- **Delete** codespaces you no longer need: stopped ones still use storage.
