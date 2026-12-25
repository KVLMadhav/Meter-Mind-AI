// Usage ingestion load. Started by scripts/load_test.py, which creates the customer and checks the ledger after.
// VUS virtual users send one event at a time, with no pause, for DURATION. One request in 20 is a deliberate
// retry of the event just sent: it must be answered as a duplicate and never stored twice.
import http from 'k6/http';
import { Counter } from 'k6/metrics';

const accepted = new Counter('events_accepted');     // new events answered 202
const duplicates = new Counter('retries_absorbed');  // deliberate retries answered 202 with duplicate=true
const refused = new Counter('requests_refused');     // anything else

export const options = {
  vus: Number(__ENV.VUS || 10),
  duration: __ENV.DURATION || '30s',
  summaryTrendStats: ['min', 'avg', 'p(50)', 'p(95)', 'p(99)', 'max'],
};

const params = { headers: { 'Content-Type': 'application/json', 'X-API-Key': __ENV.API_KEY } };
const send = body => http.post(`${__ENV.API}/api/usage-events`, body, params);

export default function () {
  const body = JSON.stringify({
    eventId: `k6-${__ENV.RUN}-${__VU}-${__ITER}`, customerId: __ENV.CUSTOMER, metricId: __ENV.METRIC,
    quantity: 1, occurredAt: new Date().toISOString(),
  });
  const first = send(body);
  if (first.status === 202 && first.json('duplicate') === false) accepted.add(1); else refused.add(1);
  if (__ITER % 20 === 0) {
    const retry = send(body);
    if (retry.status === 202 && retry.json('duplicate') === true) duplicates.add(1); else refused.add(1);
  }
}

export function handleSummary(data) {
  return { stdout: `\nK6_SUMMARY ${JSON.stringify(data.metrics)}\n` };
}
