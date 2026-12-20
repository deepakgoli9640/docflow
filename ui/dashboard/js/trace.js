// "Trace this request": after each action (anything but a GET), a small bar in the corner links to that request's
// trace in Jaeger, which shows every step it took through the services (docs/inspect-a-click.md).
//
// The gateway returns the trace id of every request in the X-Trace-Id header. The bar appears only when trace
// export is on (/config.json "traceLinks", set from HPG_TRACE_EXPORT), so normal runs never show a dead link.
import { h } from './ui.js';

let enabled = null;   // Promise<boolean>, loaded once

function traceLinksEnabled() {
  if (!enabled) {
    enabled = fetch('/config.json', { cache: 'no-store' })
      .then((r) => (r.ok ? r.json() : {}))
      .then((c) => c.traceLinks === 'true' || c.traceLinks === true)
      .catch(() => false);
  }
  return enabled;
}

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

/** Called by api.js after every response. */
export async function noteRequest(method, path, res) {
  if (!method || method.toUpperCase() === 'GET') return;
  const traceId = res.headers.get('X-Trace-Id');
  if (!traceId || !/^[0-9a-f]{16,32}$/i.test(traceId)) return;
  if (!(await traceLinksEnabled())) return;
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
      title: `Trace ${traceId} in Jaeger: every service and method this request went through. `
        + 'If Jaeger says "not found", wait a few seconds (spans are sent in batches) and reload.',
    }, 'View trace ↗'),
    h('button', { type: 'button', class: 'trace-close', 'aria-label': 'Hide', onclick: () => bar.remove() }, '×'));
  document.body.append(bar);
}
