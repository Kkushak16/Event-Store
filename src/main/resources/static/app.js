import { call, minor, money, plain, receipt } from './api.js';
import { verifyReceipt } from './verify.js';

const $ = (id) => document.getElementById(id);
const main = $('main');

/** Builds an element. Children are text or elements, so nothing from the server can become HTML. */
function h(tag, props, ...children) {
  const [name, ...classes] = tag.split('.');
  const el = document.createElement(name);
  if (classes.length) el.className = classes.join(' ');
  for (const [k, v] of Object.entries(props ?? {})) {
    if (k.startsWith('on')) el.addEventListener(k.slice(2), v);
    else if (k in el && k !== 'list' && typeof v !== 'string') el[k] = v;
    else if (v !== undefined && v !== null) el.setAttribute(k, v);
  }
  el.append(...children.flat(9).filter((c) => c !== null && c !== undefined && c !== false));
  return el;
}

const TYPES = {
  FundsDeposited: 'Deposit', TransferPosted: 'Payment', HoldCaptured: 'Hold collected', TransactionReversed: 'Reversal',
  RefundPosted: 'Refund', AdjustmentPosted: 'Correction',
};
const KINDS = {
  WALLET: 'Wallet', MERCHANT: 'Shop account', PLATFORM_CASH: 'Platform cash', FEE_REVENUE: 'Fee income', ADJUSTMENTS: 'Corrections',
};
const when = (iso) => new Date(iso).toLocaleString(undefined, { dateStyle: 'medium', timeStyle: 'short' });
const short = (id) => `${id.slice(0, 8)}…`;

// --- Session: the API keys of the people this visitor plays. Forgotten when the tab closes.
let operator = 0; // which operator key the staff page uses
let session = null;
try { session = JSON.parse(sessionStorage.getItem('session')); } catch { /* not ours */ }
function save(next) {
  session = next;
  operator = 0;
  if (next) sessionStorage.setItem('session', JSON.stringify(next));
  else sessionStorage.removeItem('session');
}
const nameOf = (id) => id && Object.entries({ customer: 'You', friend: 'Friend', shop: 'Shop' })
  .find(([who]) => session?.[who]?.accountId === id)?.[1];

let toastTimer;
function toast(text) {
  $('toast').textContent = text;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => { $('toast').textContent = ''; }, 5000);
}

// A disabled or redrawn button loses the focus, and keyboard users would have to start again at the top.
let pressed;
main.addEventListener('click', (e) => { pressed = e.target.closest('button') ?? pressed; });
function keepFocus(b) {
  if (b && document.activeElement === document.body) (b.isConnected ? b : main).focus({ preventScroll: true });
}

/** A button that cannot be pressed twice while it works. */
function button(label, work, cls = '', onError = (e) => toast(e.message)) {
  const b = h(`button${cls}`, { type: 'button', onclick: async () => {
    b.disabled = true;
    try { await work(); } catch (e) { onError(e); } finally { b.disabled = false; keepFocus(b); }
  } }, label);
  return b;
}

/** Fields by name, one or more actions. An error is shown inside the form and the input is kept. */
function form(fields, actions) {
  const error = h('p.error', { role: 'alert' });
  const buttons = Object.keys(actions).map((label, i) => h(`button${i ? '.plain' : ''}`, { value: label }, label));
  // Enter presses the first button. The browser checks the fields before this runs.
  const el = h('form', { onsubmit: async (e) => {
    e.preventDefault();
    const work = actions[e.submitter?.value] ?? Object.values(actions)[0];
    error.textContent = '';
    buttons.forEach((b) => { b.disabled = true; });
    try { await work(Object.fromEntries(new FormData(el))); } catch (x) { error.textContent = x.message; } finally { buttons.forEach((b) => { b.disabled = false; }); if (el.isConnected) keepFocus(e.submitter); }
  } }, fields, error, h('div.row', null, buttons));
  return el;
}
let fieldNumber = 0;
const field = (label, name, props) => h('label', null, label, h('input', { id: `f${++fieldNumber}`, name, autocomplete: 'off', ...props }));
const choice = (label, name, options) => h('label', null, label,
  h('select', { id: `f${++fieldNumber}`, name }, options.map(([value, text]) => h('option', { value }, text))));
const amountField = (value = '', label = 'Amount') => field(label, 'amount', { inputmode: 'decimal', placeholder: '0.00', value });

/** Shows the transaction as the ledger stores it: debits on the left, credits on the right. */
function tAccount(tx) {
  const side = (e, d) => h('td', { 'data-l': d }, e.direction === d ? money(e.amount, e.currency) : '');
  const total = (d) => money(tx.entries.filter((e) => e.direction === d).reduce((n, e) => n + BigInt(e.amount), 0n), tx.entries[0].currency);
  return h('table.t', null,
    h('caption', null, `${TYPES[tx.type] ?? tx.type}, ${when(tx.effectiveAt)}`),
    h('thead', null, h('tr', null, h('th', { scope: 'col' }, 'Account'), h('th', { scope: 'col' }, 'Debit'), h('th', { scope: 'col' }, 'Credit'))),
    h('tbody', null, tx.entries.map((e) => h('tr', null,
      h('td', null, nameOf(e.accountId) ?? KINDS[e.kind]), side(e, 'DEBIT'), side(e, 'CREDIT')))),
    h('tfoot', null, h('tr', null, h('th', { scope: 'row' }, 'Both sides are equal'), h('td', null, total('DEBIT')), h('td', null, total('CREDIT')))));
}

function grid(headers, rows) {
  return h('div.scroll', null, h('table.grid.stack', null,
    h('thead', null, h('tr', null, headers.map((t) => h('th', { scope: 'col' }, t)))),
    h('tbody', null, rows.map((r) => h('tr', null, r.map((c, i) => h('td', { 'data-l': headers[i] }, c)))))));
}

const get = (who, path) => call(who.apiKey, 'GET', path);
const post = (who, path, body, key) => call(who.apiKey, 'POST', path, body, key);

// --- Pages. Each returns its content. `refresh` draws the current page again.
let showing = 0;
async function refresh(keepScroll = true) {
  const mine = ++showing;
  const pages = allowed();
  let name = location.hash.slice(1) || 'start';
  if (!pages[name]) name = Object.keys(pages)[0];
  $('nav').replaceChildren(...Object.entries(pages).filter(([, p]) => p.title)
    .map(([id, p]) => h('a', { href: `#${id}`, 'aria-current': id === name ? 'page' : null }, p.title)));
  $('leave').hidden = !session;
  try {
    const content = await pages[name].draw();
    if (mine !== showing) return; // the visitor has already moved on
    main.replaceChildren(...content.filter(Boolean));
  } catch (e) {
    if (mine !== showing) return;
    if (e.status === 401) {
      save(null);
      toast('This session has ended. Open a new one.');
      refresh();
      return;
    }
    main.replaceChildren(h('section.band', null, h('h1', null, 'This page could not load'), h('p.error', null, e.message), button('Try again', () => refresh())));
  }
  document.title = `${pages[name].title ?? 'Start'} · Event Store ledger`;
  if (keepScroll) keepFocus(pressed && [...main.querySelectorAll('button')].find((b) => b.textContent === pressed.textContent) || (pressed && main));
  else { window.scrollTo(0, 0); main.focus({ preventScroll: true }); }
}

function allowed() {
  if (!session) return { start: { draw: start } };
  return {
    ...(session.customer && { wallet: { title: 'Wallet', draw: wallet } }),
    ...(session.shop && { shop: { title: 'Shop', draw: shop } }),
    ...(session.friend && { friend: { title: 'Friend', draw: friend } }),
    ...((session.customer || session.shop) && { why: { title: 'Ask why', draw: why } }),
    ...(session.demo && { attack: { title: 'Attack it', draw: attack } }),
    ...((session.customer || session.shop) && { proof: { title: 'Proof', draw: proof } }),
    ...((session.operatorKeys?.length || session.auditorKey) && { staff: { title: 'Staff', draw: staff } }),
    ...((session.customer || session.shop) && { developer: { title: 'Developer', draw: developer } }),
  };
}

async function start() {
  const example = { type: 'TransferPosted', effectiveAt: new Date().toISOString(), entries: [
    { kind: 'WALLET', direction: 'DEBIT', amount: '10000', currency: 'INR' },
    { kind: 'MERCHANT', direction: 'CREDIT', amount: '9800', currency: 'INR' },
    { kind: 'FEE_REVENUE', direction: 'CREDIT', amount: '200', currency: 'INR' }] };
  const openDemo = button('Open a demo account', async () => {
    const s = await call(null, 'POST', '/demo/sessions').catch((e) => {
      throw e.status === 404 ? new Error('Demo accounts are switched off on this server. Use an API key.') : e;
    });
    save({ ...s, demo: true });
    location.hash = 'wallet';
  });
  return [
    h('section.split.tall', null,
      h('div', null, h('h1', null, 'A ledger you can question and attack'),
        h('p', null, 'Every payment is an event that cannot be edited, and every payment has two equal sides. Open an account with ₹1,000 of play money, then try to break it.'),
        h('div.row', null, openDemo)),
      h('div', null, tAccount(example), h('p.small', null, 'Example: a customer pays a shop ₹100, and the shop pays a 2% fee.'))),
    h('section.band', null, h('div.cols', null,
      h('div', null, h('h2', null, 'What you can do'),
        h('p', null, 'Pay a friend or a shop, reserve money, get refunds and set up repeated payments. Ask why any balance is what it is, now or on a past date.'),
        h('p', null, 'Then spend the same money 40 times at once, or change the database behind the ledger’s back, and see what happens.')),
      h('div', null, h('h2', null, 'Sign in with an API key'),
        form([field('API key', 'key', { type: 'password', required: true })], { 'Sign in': async ({ key }) => { await signIn(key.trim()); } }))))];
}

async function signIn(apiKey) {
  if (!/^[\x21-\x7e]+$/.test(apiKey)) throw new Error('Enter an API key');
  const me = await call(apiKey, 'GET', '/v1/me');
  if (me.role === 'OPERATOR') save({ operatorKeys: [apiKey] });
  if (me.role === 'AUDITOR') save({ auditorKey: apiKey });
  if (me.role === 'CLIENT') {
    let accounts = await call(apiKey, 'GET', '/v1/accounts');
    if (!accounts.length) {
      accounts = [await call(apiKey, 'POST', '/v1/accounts', { kind: 'WALLET', currency: 'INR' }, 'first-wallet')];
    }
    const person = (kind) => accounts.filter((a) => a.kind === kind).map((a) => ({ apiKey, accountId: a.accountId }))[0];
    save({ customer: person('WALLET'), shop: person('MERCHANT') });
  }
  location.hash = Object.keys(allowed())[0];
  refresh(false);
}

/** Steps of /explain as a list. Choosing one shows its two sides. */
function activity(who, steps, currency, extra) {
  if (!steps.length) return h('p.soft', null, 'Nothing has happened on this account yet.');
  return h('ul.list', null, steps.map((s) => {
    const place = h('div.row');
    return h('li', null,
      h('span.what', null, TYPES[s.type] ?? s.type, !['FundsDeposited', 'AdjustmentPosted'].includes(s.type)
        && `${s.change.startsWith('-') ? ' to ' : ' from '}${nameOf(s.otherAccountId) ?? short(s.otherAccountId)}`),
      h(`span.amount.num${s.change.startsWith('-') ? '' : '.good'}`, null, money(s.change, currency, true)),
      h('span.soft.small', null, when(s.effectiveAt), s.change.replace('-', '') !== s.amount && ` · ${money(s.amount, currency)}, fee ${money(s.fee, currency)}`, s.returned !== '0' && ` · ${money(s.returned, currency)} given back`, s.recordedLate && ` · recorded later, ${when(s.recordedAt)}`),
      h('span.soft.small.num', null, `Balance ${money(s.balanceAfter, currency)}`),
      h('div.row', null,
        button('Show both sides', async () => {
          const open = place.childNodes.length > 0;
          place.parentNode.querySelector('button').setAttribute('aria-expanded', String(!open));
          if (open) place.replaceChildren();
          else place.replaceChildren(tAccount(await get(who, `/v1/transactions/${s.transactionId}`)), h('p.small', null, 'Transaction ID: ', h('span.id', null, s.transactionId)));
        }, '.plain'), extra?.(s)),
      place);
  }));
}

/** The first page of steps, with a button for older ones. */
async function history(who, query, currency, extra) {
  const base = `/v1/accounts/${who.accountId}/explain?${query}`;
  const first = await get(who, base);
  const box = h('div', null, activity(who, first.steps, currency, extra));
  const older = (next) => {
    if (!next) return;
    const b = button('Show older', async () => {
      const page = await get(who, `${base}&before=${next}`);
      b.remove();
      if (page.steps.length) box.append(activity(who, page.steps, currency, extra));
      older(page.nextBefore);
    }, '.plain');
    box.append(b);
  };
  older(first.nextBefore);
  return { first, box };
}

function receivers() {
  return [...(session.friend ? [[session.friend.accountId, 'Friend, no fee']] : []),
    ...(session.shop && session.shop.accountId ? [[session.shop.accountId, 'Shop, the shop pays a 2% fee']] : []), ['', 'Another account ID']];
}
function receiverFields() {
  const other = field('Account ID', 'other', { placeholder: 'xxxxxxxx-xxxx-…' });
  const pick = choice('To', 'to', receivers());
  const sync = () => { other.hidden = pick.querySelector('select').value !== ''; };
  other.hidden = receivers().length > 1;
  pick.addEventListener('change', sync);
  return [pick, other];
}
function validId(text, what) {
  if (!/^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i.test(text.trim())) throw new Error(`Enter the ${what}`);
  return text.trim();
}
const receiver = ({ to, other }) => to || validId(other, 'account ID of the receiver');

const status = (account) => [account.status !== 'ACTIVE' && h('p', null, h('strong', null, `This account is ${account.status.toLowerCase()}.`)),
  h('p.small', null, 'Account ID: ', h('span.id', null, account.accountId))];

async function wallet() {
  const you = session.customer;
  const [account, steps, holds, orders] = await Promise.all([get(you, `/v1/accounts/${you.accountId}/balance`),
    history(you, '', 'INR').catch(() => null), get(you, `/v1/accounts/${you.accountId}/holds`), get(you, '/v1/standing-orders')]);
  const c = account.currency;
  const { first, box } = c === 'INR' && steps ? steps : await history(you, '', c);
  const latest = first.steps[0] && await get(you, `/v1/transactions/${first.steps[0].transactionId}`);
  const open = holds.filter((x) => x.status === 'PLACED' && x.fromAccountId === you.accountId);
  const payment = (v) => ({ fromAccountId: you.accountId, toAccountId: receiver(v), amount: minor(v.amount, c) });
  // The same key until the payment succeeds: pressing again after a lost answer cannot pay twice.
  let attemptKey; let attemptBody;
  const keyFor = (body) => {
    const text = JSON.stringify(body);
    if (text !== attemptBody) { attemptBody = text; attemptKey = crypto.randomUUID(); }
    return attemptKey;
  };
  const send = async (path, body, message) => {
    await post(you, path, body, keyFor([path, body]));
    attemptBody = undefined;
    toast(message);
    await refresh();
  };
  return [
    h('section.split', null,
      h('div', null, h('h1', null, account.status === 'ACTIVE' ? 'You can spend' : 'You have'), h('div.balance', null, money(account.available, c)),
        h('p', null, account.held === '0' ? 'Nothing is reserved.' : `${money(account.held, c)} more is reserved. Your full balance is ${money(account.balance, c)}.`),
        status(account)),
      h('div', null, latest ? tAccount(latest) : h('p', null, 'Your first payment will show here, with both of its sides.'))),
    h('section.band', null, h('div.cols', null,
      h('div', null, h('h2', null, 'Pay'),
        form([receiverFields(), amountField()], {
          Pay: (v) => send('/v1/transfers', payment(v), 'Paid'),
          'Reserve only': (v) => send('/v1/holds', payment(v), 'Reserved. The receiver can collect it within 7 days.'),
        })),
      h('div', null, h('h2', null, 'Repeat a payment'),
        form([receiverFields(), amountField(), choice('Every', 'every', [['MONTH', 'Month'], ['WEEK', 'Week'], ['DAY', 'Day'], ['MINUTE', 'Minute, to see it work']]),
          field('Number of payments', 'maxRuns', { type: 'number', min: 1, max: 1000, placeholder: 'Until you cancel' })], {
          'Start now': (v) => send('/v1/standing-orders', { ...payment(v), every: v.every, maxRuns: v.maxRuns ? Number(v.maxRuns) : null }, 'Started. The first payment is made in a moment.').then(() => setTimeout(() => { if (document.activeElement?.tagName !== 'INPUT') refresh(); }, 2500)),
        })))),
    (orders.length > 0 || open.length > 0) && h('section.band', null, h('div.cols', null,
      orders.length > 0 && h('div', null, h('h2', null, 'Repeated payments'), h('ul.list', null, orders.map((o) => h('li', null,
        h('span.what', null, `${money(o.amount, c)} every ${o.every.toLowerCase()} to ${nameOf(o.toAccountId) ?? short(o.toAccountId)}`),
        o.status === 'ACTIVE' ? button('Cancel', async () => { await call(you.apiKey, 'DELETE', `/v1/standing-orders/${o.standingOrderId}`); await refresh(); }, '.plain') : h('span.soft', null, o.status === 'DONE' ? 'Finished' : 'Cancelled'),
        h('span.soft.small', null, `${o.runs}${o.maxRuns ? ` of ${o.maxRuns}` : ''} date${(o.maxRuns ?? o.runs) === 1 ? '' : 's'} done`, o.nextRunAt && ` · next ${when(o.nextRunAt)}`),
        o.lastError && h('span.bad.small', null, `Last one refused: ${o.lastError}`))))),
      open.length > 0 && h('div', null, h('h2', null, 'Reserved money'), h('ul.list', null, open.map((x) => h('li', null,
        h('span.what', null, `For ${nameOf(x.toAccountId) ?? short(x.toAccountId)}`), h('span.amount.num', null, money(x.amount, c)),
        h('span.soft.small', null, `Returns to you on ${when(x.expiresAt)}`))))))),
    h('section.band', null, h('div.row', null, h('h2', null, 'Activity'), button('Download for a spreadsheet', () => download(you), '.plain')), box),
  ];
}

async function download(who) {
  const csv = await get(who, `/v1/accounts/${who.accountId}/statement.csv`);
  const url = URL.createObjectURL(new Blob([csv], { type: 'text/csv' }));
  h('a', { href: url, download: 'statement.csv' }).click();
  setTimeout(() => URL.revokeObjectURL(url), 10000);
}

const shop = () => receiverPage(session.shop, 'The shop has', 'After the 2% fee on every payment.');
const friend = () => receiverPage(session.friend, 'Your friend has', 'You play both people, so you can also pay yourself back.');

/** An account that receives money: collect reservations and give payments back. */
async function receiverPage(me, title, text) {
  const [account, holds] = await Promise.all([get(me, `/v1/accounts/${me.accountId}/balance`), get(me, `/v1/accounts/${me.accountId}/holds`)]);
  const c = account.currency;
  const refund = (s) => {
    const left = BigInt(s.amount) - BigInt(s.returned);
    if (!['TransferPosted', 'HoldCaptured'].includes(s.type) || s.change.startsWith('-') || left === 0n) return null;
    const most = BigInt(account.available) < left ? BigInt(account.available) : left;
    const ask = form([amountField(plain(most, c), 'Give back'), s.fee !== '0' && h('p.small.soft', null, `Up to ${money(left, c)}. The customer gets the full amount, so the shop also loses the ${money(s.fee, c)} fee it paid.`)], { 'Give back': async (v) => {
      await post(me, `/v1/transactions/${s.transactionId}/refunds`, { amount: minor(v.amount, c) });
      toast('Given back');
      await refresh();
    } });
    ask.hidden = true;
    return [button('Refund', async () => { ask.hidden = !ask.hidden; if (!ask.hidden) ask.querySelector('input').focus(); }, '.plain'), ask];
  };
  const { box } = await history(me, '', c, refund);
  const open = holds.filter((x) => x.status === 'PLACED' && x.toAccountId === me.accountId);
  return [
    h('section.split', null,
      h('div', null, h('h1', null, title), h('div.balance', null, money(account.available, c)), h('p', null, text), status(account)),
      h('div', null, h('h2', null, open.length ? `${open.length} reserved payment${open.length > 1 ? 's' : ''} to collect` : 'Nothing to collect'),
        open.length ? h('ul.list', null, open.map((x) => h('li', null,
          h('span.what', null, `From ${nameOf(x.fromAccountId) ?? short(x.fromAccountId)}`), h('span.amount.num', null, money(x.amount, c)),
          form([amountField(plain(x.amount, c), 'Collect')], {
            Collect: async (v) => { await post(me, `/v1/holds/${x.holdId}/capture`, { amount: minor(v.amount, c) }); toast(minor(v.amount, c) === x.amount ? 'Collected' : 'Collected. The rest was released.'); await refresh(); },
            Release: async () => { await post(me, `/v1/holds/${x.holdId}/void`); toast('Released'); await refresh(); },
          })))) : h('p', null, 'Money that was reserved for this account can be collected here, all or part of it.'))),
    session.friend === me && session.customer && h('section.band', null, h('h2', null, 'Pay you'), form([amountField()], { Pay: async (v) => {
      await post(me, '/v1/transfers', { fromAccountId: me.accountId, toAccountId: session.customer.accountId, amount: minor(v.amount, c) }); toast('Paid'); await refresh(); } })),
    h('section.band', null, h('div.row', null, h('h2', null, 'Payments and refunds'), button('Download for a spreadsheet', () => download(me), '.plain')), box),
  ];
}

async function why() {
  const people = [['customer', 'Your wallet'], ['friend', 'Friend’s wallet'], ['shop', 'Shop']].filter(([who]) => session[who]);
  const answer = h('div.result', { 'aria-live': 'polite' });
  const ask = async (v) => {
    const who = session[v.who];
    const account = await get(who, `/v1/accounts/${who.accountId}/balance`);
    const query = new URLSearchParams();
    if (v.asOf) query.set('as_of', new Date(v.asOf).toISOString());
    if (v.knownAt) query.set('known_at', new Date(v.knownAt).toISOString());
    const { first, box } = await history(who, query.toString(), account.currency);
    answer.replaceChildren(h('h2', null, `${money(first.balance, first.currency)}, because of these steps`),
      first.openHolds?.length ? h('p', null, `${first.openHolds.length} open reservation${first.openHolds.length > 1 ? 's' : ''} reduce what can be spent, but not the balance.`) : '', box);
  };
  const result = h('div.result', { 'aria-live': 'polite' });
  const bps = field('Shop fee in percent', 'fee', { type: 'number', min: 0, max: 100, step: 0.01, value: '1.5', required: true });
  const checker = session.auditorKey ?? session.operatorKeys?.[0];
  const asker = form([choice('Account', 'who', people), field('What was the balance at this time?', 'asOf', { type: 'datetime-local' }),
    field('What did the ledger know at this time?', 'knownAt', { type: 'datetime-local' })], { Explain: ask });
  await ask({ who: people[0][0] });
  return [
    h('section.band', null, h('h1', null, 'Why is the balance this number?'),
      h('p', null, 'Leave the times empty for now. The two times differ when something was recorded later than it happened.'),
      h('div.cols', null, asker, answer)),
    checker && h('section.band', null, h('h2', null, 'What if the shop fee had been different?'),
      h('p', null, 'Replays every event in memory with another fee. Nothing is saved, and real balances do not change. The real fee is 2%.'),
      h('div.cols', null, form([bps], { Replay: async (v) => {
        const percent = Number(v.fee);
        if (v.fee === '' || !(percent >= 0 && percent <= 100)) throw new Error('Enter a fee from 0 to 100');
        const r = await call(checker, 'POST', '/v1/forks', { from: '2000-01-01T00:00:00Z', merchantFeeBps: Math.round(percent * 100) });
        const mine = r.differences.filter((d) => nameOf(d.accountId) || !['WALLET', 'MERCHANT'].includes(d.kind));
        result.replaceChildren(h('div.result', null, h('p', null, h('strong', null, `${r.eventsReplayed} events replayed. ${r.accountsChanged} balance${r.accountsChanged === 1 ? '' : 's'} would be different.`)),
          mine.length ? grid(['Account', 'Real', 'With this fee', 'Difference'], mine.map((d) => [nameOf(d.accountId) ?? KINDS[d.kind],
            money(d.realBalance, d.currency), money(d.forkBalance, d.currency), money(d.difference, d.currency, true)])) : h('p', null, percent === 2 ? 'This is the real fee, so nothing changes.' : 'None of your accounts change. Pay the shop first, then try again.'),
          r.eventsRefused > 0 && h('p', null, `${r.eventsRefused} events could not have happened, because someone would have had too little money.`)));
      } }), result)),
  ];
}

// --- Attacks. The requests are real and come from this browser.
let attacking = false;
async function attack() {
  const { customer: you, friend } = session;
  const balance = async (who) => BigInt((await get(who, `/v1/accounts/${who.accountId}/balance`)).available);
  const pay = (from, to, amount, key) => post(from, '/v1/transfers', { fromAccountId: from.accountId, toAccountId: to.accountId, amount: `${amount}` }, key);
  const checkBooks = async () => {
    const r = await call(session.auditorKey, 'GET', '/v1/integrity');
    return h(`p.verdict${r.ok ? '' : '.fail'}`, null, r.ok ? `The books balance. All ${r.eventsChecked} events checked.` : `Problems found: ${r.problems.slice(0, 3).join('; ')}`);
  };
  const bar = (yes, no) => {
    const a = h('span.yes'); const b = h('span.no');
    a.style.width = `${(yes / (yes + no)) * 100}%`; b.style.width = `${(no / (yes + no)) * 100}%`;
    return h('div.bar', { role: 'img', 'aria-label': `${yes} accepted, ${no} refused` }, a, b);
  };
  const card = (title, text, label, run) => {
    const result = h('div.result', { 'aria-live': 'polite' });
    return h('article.attack', null, h('h3', null, title), h('p', null, text),
      button(label, async () => {
        if (attacking) throw new Error('Wait until the other attack has finished.'); // both use the same money
        attacking = true;
        try { result.replaceChildren(h('p.soft', null, 'Running…')); result.replaceChildren(...(await run()).filter(Boolean)); } finally { attacking = false; }
      }, '',
        (e) => result.replaceChildren(h('p.error', null, e.message))), result);
  };
  const tamper = (name) => async () => {
    const payment = await pay(you, friend, 100);
    await receipt(you.apiKey, payment.transactionId);
    const r = await post(you, '/v1/demo/attacks', { transactionId: payment.transactionId, attack: name });
    const caught = r.databaseError || r.problems.length;
    return [h('p', null, 'You paid your friend ₹1.00, then this ran against that payment:'), h('pre', null, r.statements.join(';\n')),
      h('p', null, h('strong', null, r.databaseError ? 'The database refused:' : 'The integrity check reported:')),
      r.databaseError ? h('pre', null, r.databaseError) : h('ul', null, r.problems.slice(0, 6).map((p) => h('li', null, p.replace(/ should have entries .*/s, ' has other entries than it should')))),
      h(`p.verdict${caught ? '' : '.fail'}`, null, caught ? (r.databaseError ? 'Stopped' : 'Found. The change was then undone.') : 'Not found')];
  };
  return [
    h('section.band', null, h('h1', null, 'Try to create or lose money'),
      h('p', null, 'These attacks are real. The first three come from your browser. The others change the database itself, and the change is undone after the check.'),
      h('div.cols', null,
      card('Spend the same money 40 times', 'Your money is enough for 10 payments. This sends 40 at once.', 'Send 40 payments', async () => {
        const available = await balance(you);
        const part = available / 10n;
        if (part < 1n) throw new Error('There is too little money in your wallet. Open the Friend page and pay yourself back first.');
        // What does not divide by ten stays in the wallet and is less than one payment.
        const fits = Number(available / part);
        const results = await Promise.allSettled(Array.from({ length: 40 }, () => pay(you, friend, part)));
        const ok = results.filter((r) => r.status === 'fulfilled').length;
        const refused = results.filter((r) => r.reason?.status === 422).length;
        const blocked = results.filter((r) => r.reason?.data?.type === 'urn:event-store:risk-blocked').length;
        const other = results.find((r) => r.reason && r.reason.message !== 'Insufficient funds' && r.reason.data?.type !== 'urn:event-store:risk-blocked');
        let left;
        try { left = await balance(you); } finally { if (ok) await pay(friend, you, part * BigInt(ok)); }
        if (other) return [bar(ok, 40 - ok), h('p', null, `${ok} accepted. The others were refused for another reason: ${other.reason.message}.`), await checkBooks()];
        return [bar(ok, 40 - ok), h('p', null, `${ok} accepted, ${refused} refused. ${money(left)} was left, and never less than zero. Your friend has paid you back.`),
          blocked > 0 && h('p', null, `The risk check blocked ${blocked} of the refused payments : many payments from one wallet within 10 minutes look like card testing.`),
          ok !== fits && !blocked && h('p.error', null, `Expected exactly ${fits} accepted payments.`), await checkBooks()];
      }),
      card('Send one payment 50 times', 'Like pressing Pay again and again on a bad connection. All copies have the same Idempotency-Key.', 'Send 50 copies', async () => {
        const before = await balance(you);
        const key = crypto.randomUUID();
        const results = await Promise.all(Array.from({ length: 50 }, () => pay(you, friend, 100, key)));
        const different = new Set(results.map((r) => r.transactionId)).size;
        return [h('p', null, `50 answers, ${different} payment. ${money(before - await balance(you))} left your wallet.`),
          different !== 1 && h('p.error', null, 'Expected exactly one payment.'), await checkBooks()];
      }),
      card('Empty your wallet to a stranger', 'What a thief does with a stolen login: send everything to an account opened minutes ago. Your friend opens that account. The risk check scores the payment before any money moves.', 'Send everything', async () => {
        const available = await balance(you);
        if (available < 1n) throw new Error('There is no money in your wallet. Open the Friend page and pay yourself back first.');
        const stranger = { apiKey: friend.apiKey, accountId: (await post(friend, '/v1/accounts', { kind: 'WALLET', currency: 'INR' })).accountId };
        const scored = (risk) => h('p', null, riskText(risk));
        let r;
        try {
          r = await pay(you, stranger, available);
        } catch (e) {
          if (e.data?.type !== 'urn:event-store:risk-blocked') throw e;
          return [h('p.verdict', null, 'Blocked'), scored(e.data), h('p', null, `Nothing moved: ${money(await balance(you))} is still yours.`), await checkBooks()];
        }
        if (r.holdId) {
          // Held for review: reserved, not paid. The receiver may refuse it, which gives the money back.
          await post(friend, `/v1/holds/${r.holdId}/void`);
          return [h('p.verdict', null, 'Held for review'), scored(r.risk),
            h('p', null, 'The money was reserved, not paid. An operator would approve or reject it within 24 hours. Your friend refused it instead, so it is back in your wallet.'), await checkBooks()];
        }
        await pay(stranger, you, available);
        return [h('p.verdict.fail', null, r.risk ? `Allowed with score ${r.risk.score}` : 'Not checked'),
          !r.risk && h('p', null, 'The risk check is off on this server. Start it with LEDGER_RISK=true to see it stop this payment.'),
          h('p', null, 'Your friend has paid you back.'), await checkBooks()];
      }),
      card('Edit history as the app', 'What a hacker could do after taking over this server’s database login.', 'Edit an event', tamper('EDIT_AS_APP')),
      card('Edit one entry as the database owner', 'The owner is allowed to change anything. The two sides no longer match.', 'Edit an entry', tamper('EDIT_ENTRY')),
      card('Forge everything consistently', 'Halves the payment in the event, both entries and both balances. All sums are right. Only the signed seal knows.', 'Forge the payment', tamper('FORGE_EVERYTHING')),
      card('Delete the newest seals', 'Removes the evidence. A copy of every seal is published outside the database.', 'Delete the seals', tamper('DELETE_SEALS')))),
  ];
}

async function proof() {
  const who = session.customer ?? session.shop;
  const { steps, currency } = await get(who, `/v1/accounts/${who.accountId}/explain`);
  if (!steps.length) return [h('section.band', null, h('h1', null, 'Prove a payment'), h('p', null, 'Make a payment first.'))];
  const checks = h('div.result', { 'aria-live': 'polite' });
  const editor = h('textarea', { id: 'event', spellcheck: false });
  let loaded;
  let loading = 0;
  const load = async (id) => {
    const mine = ++loading;
    checks.replaceChildren(h('p.soft', null, 'Waiting for the seal…'));
    const r = await receipt(who.apiKey, id);
    let published = null;
    for (let i = 0; i < 10 && !published; i++) { // published a moment after it is sealed
      published = await call(null, 'GET', `/public/seals/${r.batch.number}`).catch((e) => { if (e.status !== 404) throw e; return null; });
      if (!published) await new Promise((done) => setTimeout(done, 400));
    }
    const key = await call(null, 'GET', '/public/key');
    if (mine !== loading) return; // another transaction was chosen in the meantime
    loaded = { receipt: r, published, key };
    editor.value = r.event;
    await check();
  };
  const check = async () => {
    if (!loaded) return;
    const list = await verifyReceipt({ ...loaded.receipt, event: editor.value }, loaded.key, loaded.published);
    const ok = list.every((c) => c.ok);
    checks.replaceChildren(h(`p.verdict${ok ? '' : '.fail'}`, null, ok ? 'This payment is proven.' : 'This is not what the ledger sealed.'),
      h('ul.checks', null, list.map((c) => h('li', null, h(`strong${c.ok ? '.good' : '.bad'}`, null, `${c.ok ? 'Yes' : 'No'}: ${c.title}`), h('div.soft.small', null, c.detail)))));
  };
  editor.addEventListener('input', () => check().catch((e) => toast(e.message)));
  const pick = choice('Transaction', 'tx', steps.slice(0, 20).map((s) => [s.transactionId, `${TYPES[s.type]} ${money(s.change, currency, true)}, ${when(s.effectiveAt)}`]));
  const reload = () => load(pick.querySelector('select').value).catch((e) => checks.replaceChildren(h('p.error', null, e.message)));
  pick.addEventListener('change', reload);
  setTimeout(reload);
  return [h('section.band', null, h('h1', null, 'Prove a payment without trusting the ledger'),
    h('p', null, 'Your browser does this check with a public key. The server is not asked whether the receipt is valid.'),
    h('div.cols', null,
      h('div', null, h('div.form', null, pick, h('label', null, 'Sealed event. Change one character and watch the proof fail.', editor)),
        h('div.row', null, button('Put it back', async () => { editor.value = loaded.receipt.event; await check(); }, '.plain'),
          button('Download receipt', async () => {
            const url = URL.createObjectURL(new Blob([JSON.stringify(loaded.receipt)], { type: 'application/json' }));
            h('a', { href: url, download: 'receipt.json' }).click();
          }, '.plain'))),
      checks))];
}

const riskText = (risk) => `Score ${risk.score} of 1000. Reasons: ${risk.reasons.map((r) => r.toLowerCase().replaceAll('_', ' ')).join(', ') || 'none'}.`;

async function staff() {
  const keys = session.operatorKeys ?? [];
  const me = { apiKey: keys[operator] ?? session.auditorKey };
  const can = keys.length > 0;
  const [trial, accounts, waiting, reviews] = await Promise.all([get(me, '/v1/reports/trial-balance'), get(me, '/v1/accounts'), get(me, '/v1/adjustments'), get(me, '/v1/risk/reviews')]);
  const customers = accounts.filter((a) => ['WALLET', 'MERCHANT'].includes(a.kind));
  const label = (a) => `${nameOf(a.accountId) ?? short(a.accountId)} · ${KINDS[a.kind]} · ${money(a.balance, a.currency)}${a.status === 'ACTIVE' ? '' : ` · ${a.status.toLowerCase()}`}`;
  // The server puts the newest change first. A fixed order stops the chosen account from changing after each action.
  customers.sort((a, b) => !nameOf(a.accountId) - !nameOf(b.accountId) || a.accountId.localeCompare(b.accountId));
  const options = customers.map((a) => [a.accountId, label(a)]);
  const currencyOf = (id) => accounts.find((a) => a.accountId === id).currency;
  const result = h('div.result', { 'aria-live': 'polite' });
  const done = (message) => { toast(message); return refresh(); };
  return [
    h('section.band', null, h('h1', null, 'Staff'),
      can ? h('p', null, 'Operators add money and correct mistakes. One operator cannot approve their own correction.') : h('p', null, 'You are an auditor: you can read and check everything, and change nothing.'),
      keys.length > 1 && h('div.row', null, keys.map((_, i) => h(`button${i === operator ? '' : '.plain'}`, { type: 'button', 'aria-pressed': String(i === operator), onclick: () => { operator = i; refresh(); } }, `Operator ${i + 1}`))),
      h('div.row', null, button('Check the whole ledger', async () => {
        const r = await get(me, '/v1/integrity');
        result.replaceChildren(h(`p.verdict${r.ok ? '' : '.fail'}`, null, r.ok ? `The books balance. All ${r.eventsChecked} events checked.` : `${r.problems.length} problems found`),
          !r.ok && h('ul', null, r.problems.slice(0, 20).map((p) => h('li', null, p))) || '');
      })), result),
    h('section.band', null, h('h2', null, 'Trial balance'), h('p', null, 'What each kind of account received and gave. For each currency, both columns add up to the same amount.'),
      trial.length ? grid(['Currency', 'Accounts', 'Number', 'Debits', 'Credits'], trial.map((l) => [l.currency, KINDS[l.kind], String(l.accounts), money(l.debits, l.currency), money(l.credits, l.currency)])) : h('p.soft', null, 'No money has moved yet.')),
    h('section.band', null, h('h2', null, 'Corrections waiting for a decision'),
      waiting.length ? h('ul.list', null, waiting.map((a) => h('li', null,
        h('span.what', null, `${a.direction === 'CREDIT' ? 'Give to' : 'Take from'} ${nameOf(a.accountId) ?? short(a.accountId)}: ${a.reason}`), h('span.amount.num', null, money(a.amount)),
        can && h('div.row', null, button('Approve', async () => { await post(me, `/v1/adjustments/${a.adjustmentId}/approve`); await done('Approved'); }),
          button('Reject', async () => { await post(me, `/v1/adjustments/${a.adjustmentId}/reject`); await done('Rejected'); }, '.plain'))))) : h('p.soft', null, 'None.')),
    h('section.band', null, h('h2', null, 'Payments held by the risk check'),
      h('p', null, 'Approving pays a held transfer, or lets the receiver take a held reservation. Rejecting gives the money back. Nobody deciding before it expires also gives it back.'),
      reviews.length ? h('ul.list', null, reviews.map((r) => h('li', null,
        h('span.what', null, `${r.subject === 'TRANSFER' ? 'Payment' : 'Reservation'} from ${nameOf(r.fromAccountId) ?? short(r.fromAccountId)} to ${nameOf(r.toAccountId) ?? short(r.toAccountId)}. ${riskText(r)} Expires ${new Date(r.expiresAt).toLocaleString()}.`),
        h('span.amount.num', null, money(r.amount, r.currency)),
        can && h('div.row', null, button('Approve', async () => { await post(me, `/v1/risk/reviews/${r.holdId}/approve`); await done('Approved'); }),
          button('Reject', async () => { await post(me, `/v1/risk/reviews/${r.holdId}/reject`); await done('Rejected. The money is back.'); }, '.plain'))))) : h('p.soft', null, 'None.')),
    can && options.length > 0 && h('section.band', null, h('div.cols', null,
      h('div', null, h('h2', null, 'Add money'), form([choice('Account', 'accountId', options), amountField(), field('When it happened, if earlier', 'effectiveAt', { type: 'datetime-local' })], {
        'Add money': async (v) => { await post(me, '/v1/deposits', { accountId: v.accountId, amount: minor(v.amount, currencyOf(v.accountId)), effectiveAt: v.effectiveAt ? new Date(v.effectiveAt).toISOString() : null }); await done('Added'); } })),
      h('div', null, h('h2', null, 'Ask for a correction'), form([choice('Account', 'accountId', options), choice('Direction', 'direction', [['CREDIT', 'Give money'], ['DEBIT', 'Take money']]), amountField(), field('Reason', 'reason', { maxlength: 500, required: true })], {
        'Ask for approval': async (v) => { if (!v.reason.trim()) throw new Error('Enter a reason'); await post(me, '/v1/adjustments', { ...v, amount: minor(v.amount, currencyOf(v.accountId)) }); await done('Now a different operator must approve it'); } })),
      h('div', null, h('h2', null, 'Undo a payment'), form([field('Transaction ID', 'id', { required: true })], {
        'Undo all of it': async (v) => { await post(me, `/v1/transactions/${validId(v.id, 'transaction ID. Each payment shows it under "Show both sides"')}/reversal`); await done('Undone, including the fee'); } })),
      h('div', null, h('h2', null, 'Freeze or close an account'), form([choice('Account', 'accountId', options), choice('New status', 'status', [['FROZEN', 'Frozen'], ['ACTIVE', 'Active'], ['CLOSED', 'Closed forever']])], {
        'Change status': async (v) => { await post(me, `/v1/accounts/${v.accountId}/status`, { status: v.status }); await done('Changed'); } })),
      h('div', null, h('h2', null, 'Close accounting days'), form([field('Up to and including, in UTC', 'day', { type: 'date', required: true })], {
        'Close these days': async (v) => { if (!v.day) throw new Error('Choose a day'); await post(me, '/v1/periods', { closedThrough: v.day }); await done('Closed. Nothing can be dated on those days any more.'); } })))),
  ];
}

async function developer() {
  const who = session.customer ?? session.shop;
  const [me, hooks] = await Promise.all([get(who, '/v1/me'), get(who, '/v1/webhooks')]);
  const deliveries = await Promise.all(hooks.map((w) => get(who, `/v1/webhooks/${w.webhookId}/deliveries`)));
  const shown = h('code.id', null, '••••••••••••');
  return [
    h('section.band', null, h('h1', null, 'Use it from your own program'), h('div.cols', null,
      h('div', null, h('h2', null, 'Your API key'), h('p', null, `Signed in as ${me.name}.`), h('p', null, shown),
        h('div.row', null, button('Show key', async () => { shown.textContent = who.apiKey; }, '.plain'),
          button('Replace key', async () => {
            const old = who.apiKey;
            const next = await call(old, 'POST', '/v1/me/rotate-key');
            for (const p of ['customer', 'friend', 'shop']) if (session[p]?.apiKey === old) session[p].apiKey = next.apiKey;
            save(session);
            toast('The old key no longer works');
            await refresh();
          }, '.plain')), h('p.soft.small', null, 'The ledger stores only a fingerprint of the key.')),
      h('div', null, h('h2', null, 'Ask for your balance'), h('pre', null, `curl ${location.origin}/v1/accounts/${who.accountId}/balance \\\n  -H "Authorization: Bearer <API key>"`),
        h('p', null, h('a', { href: 'swagger-ui.html' }, 'All endpoints, with a form to try them'))))),
    h('section.band', null, h('h2', null, 'Webhooks'),
      h('p', null, 'The ledger calls your server when something happens on your accounts. Every message is signed, and is sent again for about 20 minutes if your server does not answer. ',
        h('a', { href: 'https://github.com/Kkushak16/Event-Store/blob/main/verify/webhook-receiver.mjs', rel: 'noopener' }, 'An example server that checks the signature'), '.'),
      hooks.length >= 3 ? h('p', null, 'You have the most webhooks a client can have. Delete one to add another.') : form([field('Address of your server', 'url', { type: 'url', placeholder: 'https://example.com/ledger', required: true })], {
        'Add webhook': async (v) => { if (hooks.some((w) => w.url === v.url)) throw new Error('You already have this address'); await post(who, '/v1/webhooks', { url: v.url }); toast('Added. Make a payment to see a message.'); await refresh(); } }),
      hooks.map((w, i) => h('div', null, h('div.row', null, h('h3.id', null, w.url),
        button('Delete', async () => { await call(who.apiKey, 'DELETE', `/v1/webhooks/${w.webhookId}`); await refresh(); }, '.plain'), button('Update list', () => refresh(), '.plain')),
      deliveries[i].length ? grid(['Event', 'Result', 'Attempts', ''], deliveries[i].slice(0, 10).map((d) => [`${d.type} #${d.eventSeq}`,
        d.status === 'DELIVERED' ? `Delivered ${when(d.deliveredAt)}` : d.status === 'FAILED' ? `Gave up: ${d.lastError}` : `${d.lastError ? `${d.lastError}. Next try` : 'Sending'} ${when(d.nextAttemptAt)}`,
        String(d.attempts), button('Send again', async () => { await post(who, `/v1/webhooks/${w.webhookId}/deliveries/${d.deliveryId}/retry`); toast('Sending again'); setTimeout(refresh, 1500); }, '.plain')])) : h('p.soft', null, 'No messages yet.')))),
  ];
}

$('leave').addEventListener('click', () => {
  if (session?.demo && !confirm('Leave? This demo account cannot be opened again.')) return;
  save(null); location.hash = 'start'; refresh(false);
});
// Choosing the current page again shows its newest data.
$('nav').addEventListener('click', (e) => { if (e.target.hash === location.hash) refresh(); });
// Not a page: the address must stay the same.
document.querySelector('.skip').addEventListener('click', (e) => { e.preventDefault(); main.focus(); });
addEventListener('hashchange', () => refresh(false));
refresh();
