import http from 'k6/http';
import { sleep } from 'k6';
import { Counter } from 'k6/metrics';

const TARGETS = __ENV.TARGETS.split(',');
const OPERATOR = __ENV.OPERATOR_KEY;

// No definite answer: connection error or 5xx. The request is retried with the same key.
export const retries = new Counter('retries');
// A definite answer that the scenario did not expect, or no answer after every retry.
export const unexpected = new Counter('unexpected');

// 4xx is a normal answer here (insufficient funds), so it must not count as a failed request.
http.setResponseCallback(http.expectedStatuses({ min: 200, max: 499 }));

const headers = (apiKey, key) => ({
  Authorization: `Bearer ${apiKey}`,
  'Content-Type': 'application/json',
  ...(key && { 'Idempotency-Key': key }),
});

let turn = __VU;

/** Sends until there is a definite answer, switching servers each time. */
function send(call) {
  let response;
  for (let attempt = 0; attempt < 60; attempt++) {
    response = call(TARGETS[turn++ % TARGETS.length]);
    if (response.status !== 0 && response.status < 500) return response;
    retries.add(1);
    sleep(0.5 + Math.random());
  }
  return response;
}

export const post = (path, apiKey, key, body) =>
  send((base) => http.post(base + path, JSON.stringify(body), {
    headers: headers(apiKey, key), tags: { name: path },
  }));

export const getBalance = (apiKey, account) =>
  send((base) => http.get(`${base}/v1/accounts/${account}/balance`, {
    headers: headers(apiKey), tags: { name: '/v1/accounts/{id}/balance' },
  }));

/** Creates wallets in batches. Each one has its own client, like separate customers. */
export function createCustomers(count, amount, kind = 'WALLET') {
  const customers = [];
  const batch = (path, requests) => {
    const responses = http.batch(requests.map(([apiKey, key, body], i) => [
      'POST', TARGETS[i % TARGETS.length] + path, JSON.stringify(body),
      { headers: headers(apiKey, key), tags: { name: 'setup' } },
    ]));
    return responses.map((r) => {
      if (r.status !== 201) throw new Error(`Setup failed: ${path} ${r.status} ${r.body}`);
      return r.json();
    });
  };
  while (customers.length < count) {
    const n = Math.min(100, count - customers.length);
    const range = Array.from({ length: n }, (_, i) => i);
    const keys = batch('/v1/clients', range.map(() => [OPERATOR, null, { name: 'load', role: 'CLIENT' }]))
      .map((c) => c.apiKey);
    const ids = batch('/v1/accounts', keys.map((k) => [k, 'open', { kind, currency: 'INR' }])).map((a) => a.accountId);
    if (amount) {
      batch('/v1/deposits', ids.map((id) => [OPERATOR, `fund-${id}`, { accountId: id, amount: `${amount}` }]));
    }
    ids.forEach((id, i) => customers.push({ apiKey: keys[i], id }));
  }
  return customers;
}

/** Saves the full result and prints the numbers that matter. */
export function summary(data) {
  const lines = [];
  for (const [name, metric] of Object.entries(data.metrics).sort()) {
    const v = metric.values;
    if (name.startsWith('http_req_duration{scenario')) {
      lines.push(`${name}  p50=${v.med.toFixed(0)}ms  p95=${v['p(95)'].toFixed(0)}ms  p99=${v['p(99)'].toFixed(0)}ms`);
    } else if (metric.type === 'counter' && !name.startsWith('data_')) {
      lines.push(`${name}  ${v.count}`);
    }
    for (const [rule, result] of Object.entries(metric.thresholds || {})) {
      if (!result.ok) lines.push(`  FAILED: ${name} ${rule}`);
    }
  }
  return {
    stdout: `${lines.join('\n')}\n`,
    [`/results/${__ENV.NAME}.json`]: JSON.stringify({ metrics: data.metrics }, null, 1),
  };
}
