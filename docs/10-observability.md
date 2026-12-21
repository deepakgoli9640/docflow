# 10 — Observability

## 1. Three signals, one correlation

| Signal | Tooling | Where it goes |
|---|---|---|
| Logs | Spring Boot structured logging (JSON, ECS format) to stdout | `docker compose logs` locally; optional Loki + Grafana (`logging` profile) |
| Metrics | Micrometer → Actuator `/actuator/prometheus` | Prometheus → Grafana |
| Traces | Micrometer Tracing with the OpenTelemetry bridge, OTLP export | OpenTelemetry Collector → Jaeger (all-in-one) |

Every log line carries `traceId`, `spanId`, `correlationId`, `merchantId` (when known) via MDC.
Trace context crosses Kafka in the W3C `traceparent` header (Spring Kafka observation enabled), so a
single trace shows: hospital request → payment-service → outbox relay → Kafka → ledger posting →
notification delivery.

**Correlation ID vs trace ID:** the trace ID is technical and short-lived (one trace). The
correlation ID is a business handle the hospital can send and quote to support, and it survives
into events, webhooks and asynchronous retries hours later.

## 2. Traces (OpenTelemetry)

```
services ──OTLP/HTTP :4318──► OpenTelemetry Collector ──OTLP/gRPC :4317──► Jaeger (UI :16686)
         (HPG_TRACE_EXPORT=true)   memory_limiter, batch           (swap the exporter for Tempo or a vendor)
```

- **Instrumentation:** Micrometer Observation with the OpenTelemetry bridge (`platform/observability`): HTTP
  server and client, Spring Security, Kafka listeners, `@Scheduled` jobs, and every database
  connection and SQL statement through datasource-micrometer (`platform/persistence`). SQL spans carry the
  statement with `?` placeholders, **never parameter values**, so patient data stays out of traces.
- **Export:** off by default (memory); `HPG_TRACE_EXPORT=true` sends spans to `OTEL_EXPORTER_OTLP_TRACES_ENDPOINT`
  (Compose: `http://otel-collector:4318/v1/traces`; Helm: `tracing.endpoint`). Sampling: parent-based ratio
  `HPG_TRACE_SAMPLING` (1.0 locally, 0.1 in Helm), so a trace is kept or dropped as a whole.
- **Collector** (`deploy/otel-collector/config.yaml`): one place to batch, limit memory and choose the backend;
  services never know where traces end up. Its own metrics (`otelcol_*`) are scraped by Prometheus.
- **Resource attributes** on every span: `service.name` (from `spring.application.name`),
  `service.namespace=hpg`, `service.version` (the service jar's version), `deployment.environment.name`
  (`HPG_ENVIRONMENT`, default `local`; Helm `tracing.environment`).
- **Noise filters** (`TracingNoiseFilters`): no traces for `/actuator/**` (health checks, Prometheus scrapes);
  database spans only inside an existing trace, so the outbox relay's polling (every 500 ms in every service)
  does not create a trace per poll; nothing under an observation that was filtered out. Known limitation: in
  the first ~10 seconds after a service starts, its relay polls still appear as single-query traces (about
  40 per service); after that only real work is traced.
- **Find a request's trace:** every gateway response carries `X-Trace-Id` (also on 401/403); paste it into
  Jaeger's search box ("Lookup by Trace ID"). Or send your own `X-Correlation-Id` (e.g. `my-test-1`) and search
  Jaeger with **Tags** `correlation.id=my-test-1`: the gateway's and each service's request span carry it. It is a
  span tag only, never a metric label. With sampling below 1.0 (Helm: 0.1) an unsampled request has an ID but no
  stored trace. With trace export on, the **dashboard** starts the trace itself: the click and each API call are
  browser spans (`service.name=dashboard`, sent through nginx `/otlp/v1/traces` to the collector; the gateway
  continues them via `traceparent`), and a *View trace ↗* link appears after each action
  (`ui/dashboard/js/trace.js`; Compose sets `TRACE_LINKS` from `HPG_TRACE_EXPORT`).
- **Method spans (inspect mode only):** `hpg.tracing.method-spans.enabled=true` (`MethodSpans`, Spring AOP) adds a
  span per public method call of HPG beans, inside existing traces only, with no metrics; on by
  `scripts/record-click.sh up` ([inspect-a-click](inspect-a-click.md)). Off everywhere else.
- **Try it:** start with `HPG_TRACE_EXPORT=true … --profile obs`, make a payment, open Jaeger (port 16686), pick
  `payment-service` → Find Traces. A payment's trace shows the gateway, security, every SQL statement and the
  Kafka hop to the consumers.

## 3. Metrics

### Business

| Metric | Type | Labels |
|---|---|---|
| `payments_initiated_total` | counter | `capture_mode` |
| `payments_transitions_total` | counter | `from`, `to`, `trigger` |
| `payments_terminal_total` | counter | `status` (CAPTURED/FAILED/EXPIRED/CANCELLED) |
| `payments_late_capture_total` | counter | — (alert on any) |
| `payment_amount_captured` | distribution summary | `currency` |
| `refunds_total` | counter | `status` |
| `ledger_postings_total` | counter | `type` |
| `ledger_integrity_violations` | gauge | — (alert if > 0) |
| `recon_records_total` | counter | `status` |
| `recon_open_discrepancies` | gauge | — |
| `notifications_delivery_total` | counter | `channel`, `outcome` |

`merchant_id` is **not** a metric label — unbounded label cardinality is the classic way to take
down Prometheus. Per-merchant analysis comes from the ledger reports and logs.

### Technical

| Metric | Source |
|---|---|
| HTTP latency/throughput by route & status | `http_server_requests_seconds` (Actuator) with SLO buckets 100/250/500/1000 ms |
| Provider call latency & outcome | `provider_requests_seconds{provider, operation, outcome}` (custom timer) |
| Provider availability | Resilience4j `resilience4j_circuitbreaker_state`, failure rate, `provider_requests` outcome ratio |
| Outbox backlog | `outbox_pending_events`, `outbox_oldest_pending_age_seconds` |
| Kafka consumer lag | Kafka client metric `kafka_consumer_fetch_manager_records_lag_max` (via Micrometer) per group; `kafka-exporter` container optional in `obs` profile for broker-side lag |
| DLT volume | `kafka_dlt_records_total{topic}` |
| JVM / Hikari pool | default Micrometer binders |

## 4. Dashboards (provisioned as code in `deploy/grafana/`)

1. **Payments overview** — creation rate, capture success rate, failure reasons, p95 latency,
   payments stuck by status.
2. **Provider health** — Razorpay latency, error rate by operation, circuit-breaker state.
3. **Event pipeline** — outbox backlog per service, consumer lag per group, DLT counts.
4. **Reconciliation & ledger** — open discrepancies by status, last successful run, integrity.

## 5. Alerts (Prometheus rules)

| Alert | Condition |
|---|---|
| `PaymentSuccessRateDrop` | capture success ratio < 70% over 15 min with ≥ 20 attempts |
| `ProviderCircuitOpen` | circuit breaker open > 1 min |
| `PaymentsStuck` | payments in PROCESSING/UNKNOWN older than 15 min > 0 |
| `OutboxBacklog` | oldest unpublished event > 2 min |
| `ConsumerLagHigh` | lag > 1000 for 5 min |
| `DeadLetters` | any new DLT record |
| `LedgerIntegrityViolation` | > 0 |
| `LateCapture` | any |
| `ReconNotRun` | last successful run > 26 h ago |

Alertmanager routing is out of scope locally; alerts are visible in Prometheus/Grafana.

## 6. Health checks

- `/actuator/health/liveness` — the process is alive (no dependency checks, so a DB outage does not
  cause restart loops).
- `/actuator/health/readiness` — DB reachable; Kafka is **not** part of readiness for API services
  (the outbox lets them keep serving while Kafka is down), but is for pure consumers.
- Provider health is **not** in readiness: Razorpay being down must not take our API out of the
  load balancer. It is visible as a metric/circuit state instead.
