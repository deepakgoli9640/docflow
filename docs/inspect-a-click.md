# Inspect a click: every service, method and line it touches

Three tools, from the big picture down to single lines. All run in the codespace or dev container.

| You want to know… | Use | Setup |
|---|---|---|
| Which services and steps, in what order, how long each took | **Jaeger trace** | `--profile obs` and `HPG_TRACE_EXPORT=true` ([10-observability](10-observability.md)) |
| **Exactly which lines ran**, in every service, for one click | **`scripts/record-click.sh`** | `./scripts/record-click.sh up` |
| What each variable was, stepping line by line | **VS Code debugger** | `./scripts/record-click.sh up`, then *Attach to &lt;service&gt;* |

## 1. Start HPG in inspect mode

```bash
./scripts/record-click.sh up            # add OBS=1 to also get Jaeger: OBS=1 ./scripts/record-click.sh up
```

It restarts the services with `deploy/docker-compose.inspect.yml`, which gives each one:

- the **JaCoCo agent**, recording which lines of `com.hpg` code run (a port on 127.0.0.1, 6080-6086);
- a **Java debug port** on 127.0.0.1 (gateway 5080, merchant 5081, payment 5082, refund 5083, transaction 5084,
  notification 5085, reconciliation 5086);
- a gateway timeout of 10 minutes, so pausing a service in the debugger does not turn into a 504.

No code or image changes. The first run downloads the JaCoCo tools into `deploy/inspect/` (git-ignored).
`./scripts/record-click.sh status` shows which services are recording.

## 2. Record exactly what one click runs

```bash
./scripts/record-click.sh start     # forget everything recorded so far
#   ... click the button in the dashboard (or send the request from Postman) ...
./scripts/record-click.sh stop      # collect, and write the report
```

`stop` waits two seconds (so Kafka consumers in other services finish reacting), then writes:

- **`target/click-report/summary.txt`**: per service, every source file, its line numbers and methods that ran;
- **`target/click-report/<service>/index.html`**: the source code, colour-coded: **green** ran, **red** did not run,
  **yellow** is an `if` or `switch` where only some branches ran (hover the diamond to see which). To open
  it in your browser: `npx --yes http-server target/click-report -p 8000`, then port 8000 in the Ports tab (or
  right-click the folder → *Download* and open `index.html`).

Example (a refund from the dashboard), shortened:

```
== refund-service: 399 lines in 46 files ==
   refund/api/RefundController.java                 lines 59-63, 66, 83-84
   refund/application/RefundService.java            lines 68-71, 76-78, 82, 84-85, ...
   refund/infrastructure/persistence/RefundablePaymentStore.java   lines 23-27, 49-50, 54-55, ...
   messaging/outbox/OutboxRelay.java                lines 77-79, ...   [background job, not your click]
== transaction-service: 346 lines in 34 files ==
   transaction/infrastructure/messaging/TransactionEventsConsumer.java   lines 60-64, 66-67
   transaction/application/TransactionRecorder.java  lines 87-88, 92-93, ...
```

Tips:

- **Keep the window short:** background work also runs while recording (the outbox relay every 0.5 s, scheduled
  jobs). The summary marks those classes `[background job, not your click]`.
- **Prepare data first, then record:** e.g. `./scripts/make-refundable-payment.sh` *before* `start`, so the
  recording holds only the refund.
- The report reads `target/classes`; after changing code, rebuild and restart (`./scripts/record-click.sh up`)
  before recording, or lines will not match.

## 3. Step through it in the debugger

1. `./scripts/record-click.sh up` (once).
2. Open the Java file and set a **breakpoint** (click left of the line number), e.g. in
   `services/refund-service/src/main/java/com/hpg/refund/application/RefundService.java`, method `create`.
3. **Run and Debug** (Ctrl+Shift+D) → choose **Attach to refund-service** (`.vscode/launch.json`) → ▶.
4. Click the button in the dashboard. Execution stops at the breakpoint: hover over variables, step with **F10**
   (next line) and **F11** (into a method), continue with **F5**.

While paused, the request waits (up to 10 minutes in inspect mode). Other requests to that service keep working.

## 4. Back to normal

```bash
./scripts/record-click.sh down      # restarts the services without the agent and debug ports
```

For local use only: never run the inspect add-on in a shared or production environment.
