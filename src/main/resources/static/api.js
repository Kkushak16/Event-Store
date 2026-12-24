// Talks to the ledger. Every value from the server is shown as text, never as HTML.
const DECIMALS = { JPY: 0, KWD: 3 };
const SYMBOLS = { INR: '₹', USD: '$', EUR: '€', JPY: '¥', KWD: 'KD ' };
const decimals = (currency) => DECIMALS[currency] ?? 2;

/** "123456" paise to "₹1,234.56". Works on the text, because large amounts do not fit in a number. */
export function money(minor, currency = 'INR', sign = false) {
  const negative = String(minor).startsWith('-');
  const d = decimals(currency);
  const digits = String(minor).replace('-', '').padStart(d + 1, '0');
  const whole = BigInt(digits.slice(0, digits.length - d)).toLocaleString(currency === 'INR' ? 'en-IN' : 'en-US');
  return `${negative ? '−' : sign ? '+' : ''}${SYMBOLS[currency] ?? `${currency} `}${whole}${d ? `.${digits.slice(-d)}` : ''}`;
}

/** "1250" to "12.50", for an input. */
export function plain(minorAmount, currency = 'INR') {
  const d = decimals(currency);
  const digits = String(minorAmount).padStart(d + 1, '0');
  return digits.slice(0, digits.length - d) + (d ? `.${digits.slice(-d)}` : '');
}

/** "12.5" to "1250". Throws a message for the user. */
export function minor(text, currency = 'INR') {
  const d = decimals(currency);
  // Commas only where they separate thousands, also the Indian way (1,00,000). "5,5" could mean 5.5, so it is refused.
  const grouped = /^\d{1,3}(,\d{2,3})*,\d{3}(\.\d+)?$/.test(text.trim());
  const m = /^(\d{0,12})(?:\.(\d+))?$/.exec(grouped ? text.trim().replace(/,/g, '') : text.trim());
  if (!m?.[0] || (m[2] ?? '').length > d) throw new Error(`Enter an amount such as ${d ? `12.${'50'.padEnd(d, '0')}` : '12'}`);
  const value = (m[1] + (m[2] ?? '').padEnd(d, '0')).replace(/^0+/, '');
  if (!value) throw new Error('The amount must be more than zero');
  return value;
}

const wait = (ms) => new Promise((done) => setTimeout(done, ms));

export class ApiError extends Error {
  /** data is the problem the server sent, such as the reasons for a risk block. */
  constructor(status, message, data) { super(message); this.status = status; this.data = data; }
}

/**
 * Sends one request. A lost answer is asked for again with the same Idempotency-Key, so nothing can
 * happen twice.
 */
export async function call(key, method, path, body, idempotencyKey = crypto.randomUUID()) {
  const headers = {};
  if (key) headers.Authorization = `Bearer ${key}`;
  if (method === 'POST') { headers['Idempotency-Key'] = idempotencyKey; headers['Content-Type'] = 'application/json'; }
  // Creating a client or a demo session has no key to repeat it with.
  const repeatable = method !== 'POST' || (path.startsWith('/v1/') && !/\/(clients|rotate-key|attacks)$/.test(path));
  for (let attempt = 1; ; attempt++) {
    let response;
    try {
      response = await fetch(path, { method, headers, body: method === 'POST' ? JSON.stringify(body ?? {}) : undefined });
    } catch {
      if (repeatable && attempt < 4) { await wait(500 * attempt); continue; }
      throw new ApiError(0, 'The server does not answer. Try again in a moment.');
    }
    if (response.status >= 500 && repeatable && attempt < 4) { await wait(500 * attempt); continue; }
    // Too fast. A longer wait, such as for demo accounts, is left to the visitor.
    const pause = Number(response.headers.get('Retry-After'));
    if (response.status === 429 && pause <= 2 && attempt < 6) { await wait(1000 * pause * attempt); continue; }
    const text = await response.text();
    let data = text;
    try { data = text ? JSON.parse(text) : null; } catch { /* plain text, such as a CSV file */ }
    if (!response.ok) throw new ApiError(response.status, data?.detail || `The server answered with status ${response.status}`, data);
    return data;
  }
}

/** Waits until the new events are sealed, normally one or two seconds. */
export async function receipt(key, transaction) {
  for (let i = 0; ; i++) {
    try {
      return await call(key, 'GET', `/v1/transactions/${transaction}/receipt`);
    } catch (e) {
      if (e.status !== 409 || i === 20) throw e;
      await wait(500);
    }
  }
}
