// Checks a receipt without trusting the ledger or its database. Needs Node 20 or later and nothing else.
// Usage: node verify/verify.mjs receipt.json public.pem [anchors.log]
import { createHash, createPublicKey, verify } from 'node:crypto';
import { readFileSync } from 'node:fs';

const [receiptFile, keyFile, anchorFile] = process.argv.slice(2);
if (!keyFile) {
  console.error('Usage: node verify.mjs receipt.json public.pem [anchors.log]');
  process.exit(2);
}

function fail(reason) {
  console.error(`INVALID: ${reason}`);
  process.exit(1);
}

const sha256 = (...parts) => {
  const hash = createHash('sha256');
  parts.forEach((part) => hash.update(part));
  return hash.digest();
};

const { event, position, path, batch } = JSON.parse(readFileSync(receiptFile, 'utf8'));

// 1. Walk from the event up to the root. A node without a neighbour moves up unchanged.
let hash = sha256(Buffer.from([0]), event);
const rest = path.map((hex) => Buffer.from(hex, 'hex'));
if (!(position >= 0 && position < batch.eventCount)) fail('the position is outside the batch');
for (let i = position, size = batch.eventCount; size > 1; i = Math.floor(i / 2), size = Math.ceil(size / 2)) {
  if (i % 2 === 0 && i + 1 === size) continue;
  const neighbour = rest.shift();
  if (!neighbour) fail('the proof is too short');
  hash = i % 2 ? sha256(Buffer.from([1]), neighbour, hash) : sha256(Buffer.from([1]), hash, neighbour);
}
if (rest.length) fail('the proof is too long');
if (hash.toString('hex') !== batch.root) fail('the event is not the one that was sealed');

// 2. The root was signed by the ledger.
const statement = ['event-store-seal-v1', batch.number, batch.previousRoot, batch.root, batch.eventCount,
  batch.sealedAt].join('\n');
const key = createPublicKey(readFileSync(keyFile));
if (key.asymmetricKeyType !== 'ed25519') fail('the public key is not an Ed25519 key');
if (!verify(null, Buffer.from(statement), key, Buffer.from(batch.signature, 'base64'))) {
  fail('the signature is wrong');
}

// 3. The same seal was published.
if (anchorFile) {
  const published = readFileSync(anchorFile, 'utf8').split('\n').slice(0, -1).map((line) => JSON.parse(line))
    .find((b) => b.number === batch.number);
  if (!published) fail(`batch ${batch.number} was not published`);
  if (published.root !== batch.root || published.signature !== batch.signature) {
    fail(`a different batch ${batch.number} was published`);
  }
}

console.log(`VALID: sealed in batch ${batch.number} at ${batch.sealedAt}`);
console.log(anchorFile ? 'The published seals contain this batch.' : 'Not compared with the published seals.');
console.log(JSON.stringify(JSON.parse(event), null, 2));
