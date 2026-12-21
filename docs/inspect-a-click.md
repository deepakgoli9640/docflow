# Inspect a click: every service, method and line it touches

Three tools, from the big picture down to single lines. All run in the codespace or dev container.

| You want to know… | Use | Setup |
|---|---|---|
| **Every step a click runs**, as a call tree: services, methods, SQL, Kafka, timings | **Jaeger trace** + the dashboard's **View trace ↗** | `OBS=1 ./scripts/record-click.sh up` |
| **Exactly which lines ran**, in every service, for one click | **`scripts/record-click.sh`** | `./scripts/record-click.sh up` |
| What each variable was, stepping line by line | **VS Code debugger** | `./scripts/record-click.sh up`, then *Attach to &lt;service&gt;* |

## 1. Start HPG in inspect mode

```bash
./scripts/record-click.sh up            # add OBS=1 to also get Jaeger (automatic when Jaeger already runs,
                                        # as in the codespace / dev container); OBS=0 turns it off
```

It restarts the services with `deploy/docker-compose.inspect.yml`, which gives each one:

- the **JaCoCo agent**, recording which lines of `com.hpg` code run (a port on 127.0.0.1, 6080-6086);
- a **Java debug port** on 127.0.0.1 (gateway 5080, merchant 5081, payment 5082, refund 5083, transaction 5084,
  notification 5085, reconciliation 5086);
- a gateway timeout of 10 minutes, so pausing a service in the debugger does not turn into a 504;
- a **trace span for every call to a public method of an HPG bean** (`hpg.tracing.method-spans.enabled`), so
  Jaeger shows the method calls, not just the HTTP and SQL steps (section 2).

If HPG is still being started by something else (in a codespace, `.devcontainer/start.sh` runs each time it
opens), `up` and `down` wait for it first: two starts at once replace each other's containers, and services then
stop with exit code 143.

No code or image changes. The first run downloads the JaCoCo tools into `deploy/inspect/` (git-ignored).
`./scripts/record-click.sh status` shows which services are recording.

## 2. See every step of a click (tracer)

```bash
OBS=1 ./scripts/record-click.sh up      # inspect mode + Jaeger
```

1. Open the dashboard (port 8090) and do something, e.g. **Refunds → New refund** (make a payment first with
   `./scripts/make-refundable-payment.sh`).
2. A bar appears bottom left: `Last action  POST /api/v1/refunds  201  View trace ↗`. Click **View trace ↗**.
   It opens that request's trace in Jaeger (port 16686; in a codespace the forwarded `…-16686.app.github.dev`
   address). If Jaeger says *trace not found*, wait a few seconds and reload: spans are sent in batches.
3. Read the tree from the top. For a refund (one real run, 123 spans, 6 services counting the dashboard):

```
dashboard          click "Refund"                               the click, in the browser (js/trace.js)
  dashboard        POST /api/v1/refunds                         the API call; "called from" hospital.js:272
    api-gateway        http post                                    the gateway receives the click
      refund-service   http post /api/v1/refunds
        RefundController.create
          RefundService.create
            IdempotencyService.requireValidKey / hash / findReplay
              IdempotencyStore.find                → query           "did we see this Idempotency-Key?"
            MerchantReplicaStore.find              → query           the hospital's settings
            RefundablePaymentStore.find            → query           how much can still be refunded
            OpenDisputeStore.isDisputed            → query
            RefundablePaymentStore.reserve         → query           hold the amount
            RefundTransitions.created              → query × 3       refund row, history, outbox
              notification-service  refund.events.v1 receive        Kafka, via the outbox relay
                NotificationEventsConsumer.onRefundEvent → NotificationIntake.onRefundEvent
              transaction-service   refund.events.v1 receive
                TransactionEventsConsumer.onRefundEvent → TransactionRecorder.onRefundEvent → TransactionTimeline.record
            IdempotencyService.record → IdempotencyStore.insert
            RefundProcessor.submit                                   the provider call
              RefundTransitions.apply → RefundablePaymentStore.completeReservation
                transaction-service  … LedgerStore.post
                  reconciliation-service  ledger.events.v1 receive → LedgerEventsConsumer.onLedgerEvent
```

The first two rows come from the browser: the click (button text, dialog title and page, never form values)
and each API call it made, with `code.stacktrace` showing which frontend functions made it (e.g.
`views/hospital.js:272` ← `ui.js:230`). Calls right after it, like the list reloading, appear under the same click.
The browser sends the trace ID in the `traceparent` header, so the gateway continues its trace, and sends its own
spans through the dashboard's nginx (`/otlp/v1/traces`, open only while tracing is on) to the OpenTelemetry
Collector. Each frontend *line* that ran: Chrome DevTools, **Coverage** tab; stepping: **Sources** tab.

Click a span to see its details: method spans carry `code.namespace` (the class) and `code.function`; SQL spans
carry the statement (with `?`, never values). Errors are marked red, with the exception. Jaeger cuts long names
short: drag the divider right of **Service & Operation** to widen the column.

What does **not** appear as its own span: private methods and calls inside the same class (`this.helper()`), as
they never go through a Spring proxy (their time is inside the caller's span; use section 3 to see their lines);
background loops (outbox relay, scheduled jobs), which are left out on purpose; the reactive gateway's methods.

The bar shows only when trace export is on (`TRACE_LINKS`, set from `HPG_TRACE_EXPORT`), and only for actions
(not for page loads, which are GETs). Method spans are off outside inspect mode; production traces are unchanged.

## 3. Record exactly what one click runs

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

## 4. Step through it in the debugger

1. `./scripts/record-click.sh up` (once).
2. Open the Java file and set a **breakpoint** (click left of the line number), e.g. in
   `services/refund-service/src/main/java/com/hpg/refund/application/RefundService.java`, method `create`.
3. **Run and Debug** (Ctrl+Shift+D) → choose **Attach to refund-service** (`.vscode/launch.json`) → ▶.
4. Click the button in the dashboard. Execution stops at the breakpoint: hover over variables, step with **F10**
   (next line) and **F11** (into a method), continue with **F5**.

While paused, the request waits (up to 10 minutes in inspect mode). Other requests to that service keep working.

## 5. Back to normal

```bash
./scripts/record-click.sh down      # restarts the services without the agent and debug ports
```

For local use only: never run the inspect add-on in a shared or production environment.
