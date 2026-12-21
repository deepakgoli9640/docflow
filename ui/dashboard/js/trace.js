// Tracing in the browser, so a trace in Jaeger starts at the click (docs/inspect-a-click.md):
//
//   dashboard   click "Create refund"   (the button, its dialog, the page)
//     dashboard   POST /api/v1/refunds   (which frontend functions made the call, status, time)
//       api-gateway → refund-service → … (the services continue the same trace)
//
// Each API call sends the W3C traceparent header, so the gateway continues the browser's trace instead of
// starting its own. The browser's spans go to the OpenTelemetry Collector through nginx (/otlp/v1/traces).
// After each action (anything but a GET) a bar in the corner links to the trace in Jaeger.
//
// All of this only while trace export is on (/config.json "traceLinks", from HPG_TRACE_EXPORT); otherwise
// requests go out untouched. Spans never hold form values: only button text, dialog title and page.
import { h } from './ui.js';

const ACTION_WINDOW_MS = 10_000;   // API calls this long after a click belong to it
const ACTION_IDLE_MS = 1_500;      // the click's span ends this long after its last API call

let enabled = null;   // Promise<boolean>, loaded once
let action = null;    // the current click: { traceId, spanId, name, attributes, start, end, calls, timer }
let lastClickAt = 0;

function traceLinksEnabled() {
  if (!enabled) {
    enabled = fetch('/config.json', { cache: 'no-store' })
      .then((r) => (r.ok ? r.json() : {}))
      .then((c) => c.traceLinks === 'true' || c.traceLinks === true)
      .catch(() => false);
  }
  return enabled;
}

// ---------- ids and time

function hex(bytes) {
  return [...crypto.getRandomValues(new Uint8Array(bytes))].map((b) => b.toString(16).padStart(2, '0')).join('');
}
const newTraceId = () => hex(16);
const newSpanId = () => hex(8);
const nowMs = () => performance.timeOrigin + performance.now();
/** OTLP wants nanoseconds since the epoch as a string; microsecond precision is plenty. */
const nanos = (ms) => String(BigInt(Math.round(ms * 1000)) * 1000n);

// ---------- clicks

function text(el, max = 40) {
  const t = (el?.textContent || el?.value || '').replace(/\s+/g, ' ').trim();
  return t.length > max ? `${t.slice(0, max - 1)}…` : t;
}

function describe(el) {
  const dialog = el.closest('[role=dialog]')?.getAttribute('aria-label') || undefined;
  const page = location.hash || '#/';
  if (el.closest('tr')) return { name: `click row in ${page}`, dialog, page };   // row text may be patient data
  const label = el.getAttribute('aria-label') || text(el) || el.tagName.toLowerCase();
  return { name: `click "${label}"`, dialog, page };
}

function startAction(name, attrs) {
  flushAction();
  action = {
    traceId: newTraceId(), spanId: newSpanId(), name, start: nowMs(), end: 0, calls: 0, timer: null,
    attributes: { 'ui.action': name, 'ui.page': attrs.page, ...(attrs.dialog && { 'ui.dialog': attrs.dialog }) },
  };
}

function onClick(e) {
  if (!(e.target instanceof Element) || e.target.closest('#trace-bar')) return;
  const el = e.target.closest('button, a, [role=button], summary, input[type=submit], tr');
  if (!el) return;
  lastClickAt = performance.now();
  const d = describe(el);
  startAction(d.name, d);
}

function onSubmit(e) {
  if (performance.now() - lastClickAt < 100) return;   // already recorded as the click on the submit button
  const form = e.target;
  const dialog = form.closest('[role=dialog]')?.getAttribute('aria-label');
  const button = text(form.querySelector('button[type=submit]')) || 'form';
  startAction(`submit "${button}"`, { dialog, page: location.hash || '#/' });
}

document.addEventListener('click', onClick, true);
document.addEventListener('submit', onSubmit, true);

/** The click a call belongs to: the latest one, if it was recent. */
function currentAction() {
  return action && nowMs() - action.start < ACTION_WINDOW_MS ? action : null;
}

function flushAction() {
  const a = action;
  action = null;
  if (!a) return;
  clearTimeout(a.timer);
  if (a.calls === 0) return;   // a click that called no API: nothing to show
  exportSpans([{
    traceId: a.traceId, spanId: a.spanId, name: a.name, kind: 1,
    start: a.start, end: Math.max(a.end, a.start), attributes: a.attributes,
  }]);
}

// ---------- API calls

/** Which frontend functions made this call: our own files only, newest first. */
function callers() {
  const lines = (new Error().stack || '').split('\n').slice(1)
    .filter((l) => /\/js\/[\w/]+\.js/.test(l) && !/\/js\/(trace|api)\.js/.test(l))
    .map((l) => l.trim().replace(/^at\s+/, '').replace(location.origin, ''))
    .slice(0, 8);
  return lines.join('\n');
}

/**
 * Runs one API call inside a span. {@code run(extraHeaders)} must make the fetch with those headers added.
 * Tracing off: runs it untouched.
 */
export async function tracedFetch(method, path, run) {
  if (!(await traceLinksEnabled())) return run({});
  const a = currentAction();
  const span = {
    traceId: a ? a.traceId : newTraceId(), spanId: newSpanId(), parentSpanId: a?.spanId,
    name: `${method} ${path}`, kind: 3, start: nowMs(),
    attributes: { 'http.request.method': method, 'url.path': path, 'code.stacktrace': callers() },
  };
  if (a) { a.calls += 1; clearTimeout(a.timer); }
  try {
    const res = await run({ traceparent: `00-${span.traceId}-${span.spanId}-01` });
    span.attributes['http.response.status_code'] = res.status;
    if (res.status >= 500) span.error = `HTTP ${res.status}`;
    noteRequest(method, path, res);
    return res;
  } catch (err) {
    span.error = err.message || String(err);
    throw err;
  } finally {
    span.end = nowMs();
    exportSpans([span]);
    if (a && a === action) {
      a.end = Math.max(a.end, span.end);
      a.timer = setTimeout(flushAction, ACTION_IDLE_MS);
    }
  }
}

// ---------- export (OTLP/HTTP JSON through nginx to the collector)

function attributes(obj) {
  return Object.entries(obj).filter(([, v]) => v !== undefined && v !== '').map(([key, v]) => ({
    key, value: typeof v === 'number' ? { intValue: String(v) } : { stringValue: String(v) },
  }));
}

function exportSpans(spans) {
  const body = {
    resourceSpans: [{
      resource: { attributes: attributes({ 'service.name': 'dashboard', 'service.namespace': 'hpg', 'telemetry.sdk.language': 'webjs' }) },
      scopeSpans: [{
        scope: { name: 'hpg-dashboard' },
        spans: spans.map((s) => ({
          traceId: s.traceId, spanId: s.spanId, ...(s.parentSpanId && { parentSpanId: s.parentSpanId }),
          name: s.name, kind: s.kind, startTimeUnixNano: nanos(s.start), endTimeUnixNano: nanos(s.end),
          attributes: attributes(s.attributes || {}),
          status: s.error ? { code: 2, message: s.error } : { code: 0 },
        })),
      }],
    }],
  };
  fetch('/otlp/v1/traces', {
    method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body), keepalive: true,
  }).catch(() => { /* tracing must never break the dashboard */ });
}

// ---------- "View trace" bar

/**
 * Jaeger's address as the browser sees it. In a codespace each forwarded port has its own host name
 * (name-8090.app.github.dev → name-16686.app.github.dev); locally it is the same host on port 16686.
 */
export function jaegerBase(loc = location) {
  const forwarded = loc.hostname.replace(/-8090\./, '-16686.');
  if (forwarded !== loc.hostname) return `${loc.protocol}//${forwarded}`;
  return `${loc.protocol}//${loc.hostname}:16686`;
}

export function jaegerTraceUrl(traceId, loc = location) {
  return `${jaegerBase(loc)}/trace/${encodeURIComponent(traceId)}`;
}

function noteRequest(method, path, res) {
  if (method.toUpperCase() === 'GET') return;
  const traceId = res.headers.get('X-Trace-Id');
  if (!traceId || !/^[0-9a-f]{16,32}$/i.test(traceId)) return;
  show(method.toUpperCase(), path, res.status, traceId);
}

function show(method, path, status, traceId) {
  document.getElementById('trace-bar')?.remove();
  const tone = status >= 400 ? 'trace-bad' : 'trace-good';
  const bar = h('div', { id: 'trace-bar', class: 'trace-bar', role: 'status' },
    h('span', { class: 'trace-label' }, 'Last action'),
    h('code', { class: 'trace-req' }, `${method} ${path}`),
    h('span', { class: `trace-status ${tone}` }, String(status)),
    h('a', {
      class: 'trace-link',
      href: jaegerTraceUrl(traceId),
      target: '_blank',
      rel: 'noopener',
      title: `Trace ${traceId} in Jaeger: the click, then every service and method this request went through. `
        + 'If Jaeger says "not found", wait a few seconds (spans are sent in batches) and reload.',
    }, 'View trace ↗'),
    h('button', { type: 'button', class: 'trace-close', 'aria-label': 'Hide', onclick: () => bar.remove() }, '×'));
  document.body.append(bar);
}
