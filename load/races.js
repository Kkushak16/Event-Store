// 1,000 users act at the same moment. Every scenario has an exact expected result.
import { check } from 'k6';
import exec from 'k6/execution';
import { Counter } from 'k6/metrics';
import { createCustomers, getBalance, post, summary, unexpected } from './lib.js';

const USERS = 1000;
const accepted = new Counter('double_spend_accepted');
const rejected = new Counter('double_spend_rejected');

const race = (fn, startTime) => ({
  executor: 'per-vu-iterations', vus: USERS, iterations: 1, maxDuration: '60s', startTime, exec: fn,
});

export const options = {
  scenarios: {
    double_spend: race('doubleSpend', '0s'),
    duplicate: race('duplicate', '12s'),
    opposite: race('opposite', '24s'),
    hot_merchant: race('hotMerchant', '36s'),
  },
  thresholds: {
    double_spend_accepted: ['count==100'],
    double_spend_rejected: ['count==900'],
    unexpected: ['count==0'],
    checks: ['rate==1'],
    'http_req_duration{scenario:hot_merchant}': ['max>=0'],
  },
  setupTimeout: '2m',
  summaryTrendStats: ['med', 'p(95)', 'p(99)', 'max'],
};

export function setup() {
  const [poor, retrier, a, b] = createCustomers(4, 10000);
  const [shop] = createCustomers(1, 0, 'MERCHANT');
  const [sink] = createCustomers(1, 0);
  return { poor, retrier, a, b, shop, sink, crowd: createCustomers(USERS, 10000) };
}

const index = () => exec.scenario.iterationInTest;
const pay = (from, to, amount, key) => post('/v1/transfers', from.apiKey, key, {
  fromAccountId: from.id, toAccountId: to.id, amount: `${amount}`,
});

export function doubleSpend({ poor, sink }) {
  const { status } = pay(poor, sink, 100, `spend-${index()}`);
  if (status === 201) accepted.add(1);
  else if (status === 422) rejected.add(1);
  else unexpected.add(1);
}

export function duplicate({ retrier, sink }) {
  if (pay(retrier, sink, 100, 'the-same-key').status !== 201) unexpected.add(1);
}

export function opposite({ a, b }) {
  const i = index();
  const [from, to] = i % 2 ? [a, b] : [b, a];
  if (pay(from, to, 1, `opposite-${i}`).status !== 201) unexpected.add(1);
}

export function hotMerchant({ crowd, shop }) {
  const i = index();
  if (pay(crowd[i], shop, 10000, `shop-${i}`).status !== 201) unexpected.add(1);
}

export function teardown({ poor, retrier, a, b, shop, sink }) {
  const has = (who, amount) => getBalance(who.apiKey, who.id).json('balance') === `${amount}`;
  check(null, {
    'the wallet is empty, not negative': () => has(poor, 0),
    'the retried payment was charged once': () => has(retrier, 9900),
    'opposite payments cancelled out': () => has(a, 10000) && has(b, 10000),
    'the receiver got exactly 100 payments plus one': () => has(sink, 10100),
    'the merchant got every payment minus 2%': () => has(shop, USERS * 9800),
  });
}

export const handleSummary = summary;
