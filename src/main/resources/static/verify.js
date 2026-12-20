// Checks a receipt in the browser. Same steps as verify/verify.mjs, with the browser's own cryptography.
const bytes = (hex) => Uint8Array.from(hex.match(/../g) ?? [], (b) => parseInt(b, 16));
const hex = (b) => Array.from(b, (x) => x.toString(16).padStart(2, '0')).join('');
const base64 = (text) => Uint8Array.from(atob(text), (c) => c.charCodeAt(0));
const text = (t) => new TextEncoder().encode(t);

async function sha256(...parts) {
  const all = new Uint8Array(parts.reduce((n, p) => n + p.length, 0));
  let at = 0;
  for (const p of parts) { all.set(p, at); at += p.length; }
  return new Uint8Array(await crypto.subtle.digest('SHA-256', all));
}

async function rootOf({ event, position, path, batch }) {
  let hash = await sha256(Uint8Array.of(0), text(event));
  const rest = path.map(bytes);
  if (!(position >= 0 && position < batch.eventCount)) return null;
  for (let i = position, size = batch.eventCount; size > 1; i = Math.floor(i / 2), size = Math.ceil(size / 2)) {
    if (i % 2 === 0 && i + 1 === size) continue; // no neighbour: moves up unchanged
    const neighbour = rest.shift();
    if (!neighbour) return null;
    hash = i % 2 ? await sha256(Uint8Array.of(1), neighbour, hash) : await sha256(Uint8Array.of(1), hash, neighbour);
  }
  return rest.length ? null : hex(hash);
}

/** Returns one line for each check: { ok, title, detail }. */
export async function verifyReceipt(receipt, publicPem, published) {
  const { batch } = receipt;
  const root = await rootOf(receipt);
  const checks = [{
    ok: root === batch.root,
    title: 'The event is in the sealed batch',
    detail: `Recomputed root ${root?.slice(0, 16) ?? 'missing'}…, sealed root ${batch.root.slice(0, 16)}…`,
  }];
  const statement = ['event-store-seal-v1', batch.number, batch.previousRoot, batch.root, batch.eventCount, batch.sealedAt].join('\n');
  let signed = false;
  let detail = `Ed25519 signature over batch ${batch.number}, sealed ${batch.sealedAt}`;
  try {
    const key = await crypto.subtle.importKey('spki', base64(publicPem.replace(/-----[^-]+-----|\s/g, '')), 'Ed25519', false, ['verify']);
    signed = await crypto.subtle.verify('Ed25519', key, base64(batch.signature), text(statement));
  } catch {
    detail = 'This browser cannot check Ed25519 signatures. Use verify/verify.mjs from the source code.';
  }
  checks.push({ ok: signed, title: 'The ledger signed that batch', detail });
  checks.push({
    ok: published?.root === batch.root && published?.signature === batch.signature,
    title: 'The same seal was published outside the database',
    detail: published ? `Published batch ${published.number}` : 'This batch was not published',
  });
  return checks;
}
