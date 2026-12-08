// Local scenario: 10 virtual users submitting usage for 30 s. NOT YET RUN; no numbers are claimed.
// k6 run -e TOKEN=... -e CUSTOMER=... -e METRIC=... load/usage.k6.js
import http from 'k6/http';
import { check } from 'k6';

export const options = { vus: 10, duration: '30s' };

export default function () {
  const res = http.post('http://127.0.0.1:8080/api/usage-events', JSON.stringify({
    eventId: `k6-${__VU}-${__ITER}-${Date.now()}`, customerId: __ENV.CUSTOMER, metricId: __ENV.METRIC,
    quantity: 1, occurredAt: new Date().toISOString(),
  }), { headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${__ENV.TOKEN}` } });
  check(res, { accepted: r => r.status === 202 });
}
