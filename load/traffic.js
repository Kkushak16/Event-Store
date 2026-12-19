// Normal traffic: 50% payments between users, 20% merchant payments, 30% balance checks,
// with about one second of thinking time.
// RATES=500,1000 sends that many requests per second instead, with no thinking time. One user makes
// about one request per second, so a rate of 3,000 is like 3,000 users but needs far less memory.
import exec from 'k6/execution';
import { sleep } from 'k6';
import { createCustomers, getBalance, post, summary, unexpected } from './lib.js';

const USERS = 1000;
const RATES = __ENV.RATES ? __ENV.RATES.split(',').map(Number) : [];
const SECONDS = Number(__ENV.SECONDS || 60);
const GAP = 5; // lets one step finish before the next
// Fresh Java servers are slow until the hot code is compiled. Reported as its own step.
const WARMUP = 20;
const MERCHANTS = 20;

const scenarios = {};
const thresholds = { unexpected: ['count==0'] };
if (!__ENV.ALLOW_RETRIES) thresholds.retries = ['count==0'];
const addStep = (name, seconds, start, rate) => {
  scenarios[name] = {
    ...(rate
      ? { executor: 'constant-arrival-rate', rate, preAllocatedVUs: 400, maxVUs: 400 }
      : { executor: 'constant-vus', vus: USERS }),
    duration: `${seconds}s`, startTime: `${start}s`,
    gracefulStop: '90s', // finish started payments, even after a crash
  };
  // Always true. A threshold is how k6 is told to report these separately.
  thresholds[`http_req_duration{scenario:${name},name:/v1/transfers}`] = ['max>=0'];
  thresholds[`http_req_duration{scenario:${name},name:/v1/accounts/{id}/balance}`] = ['max>=0'];
  thresholds[`http_reqs{scenario:${name}}`] = ['count>=0'];
};
addStep('cold_start', WARMUP, 0, RATES[0]);
if (RATES.length) RATES.forEach((rate, i) => addStep(`rate_${rate}`, SECONDS, WARMUP + GAP + i * (SECONDS + GAP), rate));
else addStep(`users_${USERS}`, SECONDS, WARMUP + GAP);

export const options = {
  scenarios, thresholds, setupTimeout: '3m', summaryTrendStats: ['med', 'p(95)', 'p(99)', 'max'],
};

export function setup() {
  return { users: createCustomers(USERS, 100000000), merchants: createCustomers(MERCHANTS, 0, 'MERCHANT') };
}

const pick = (list) => list[Math.floor(Math.random() * list.length)];

export default function ({ users, merchants }) {
  const me = users[exec.vu.idInTest % users.length];
  const roll = Math.random();
  if (roll < 0.3) {
    if (getBalance(me.apiKey, me.id).status !== 200) unexpected.add(1);
  } else {
    let to = roll < 0.5 ? pick(merchants) : pick(users);
    if (to.id === me.id) to = merchants[0];
    const r = post('/v1/transfers', me.apiKey, `${exec.scenario.name}-${exec.vu.idInTest}-${exec.vu.iterationInInstance}`, {
      fromAccountId: me.id, toAccountId: to.id, amount: `${1 + Math.floor(Math.random() * 1000)}`,
    });
    if (r.status !== 201) unexpected.add(1);
    else if (__ENV.LOG_CONFIRMED) console.log(r.json('transactionId'));
  }
  if (!RATES.length) sleep(0.5 + Math.random());
}

export const handleSummary = summary;
