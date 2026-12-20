// Example server for webhook messages. Needs Node 20 or later and no packages.
// node verify/webhook-receiver.mjs [ledger address] [port]
import { createServer } from 'node:http';
import { verify } from 'node:crypto';

const ledger = process.argv[2] ?? 'http://localhost:8081';
const port = Number(process.argv[3] ?? 9000);
const key = await (await fetch(`${ledger}/public/key`)).text();
const seen = new Set(); // a real receiver stores this in its database

createServer(async (request, response) => {
  const parts = [];
  for await (const part of request) parts.push(part);
  const body = Buffer.concat(parts).toString();
  const time = request.headers['ledger-timestamp'] ?? '';
  const signature = Buffer.from(request.headers['ledger-signature'] ?? '', 'base64');

  const signed = verify(null, Buffer.from(`event-store-webhook-v1\n${time}\n${body}`), key, signature);
  const recent = Math.abs(Date.now() - Date.parse(time)) < 5 * 60_000; // an old message may be a replay
  if (!signed || !recent) {
    console.log('Refused: not signed by the ledger, or too old');
    response.writeHead(400).end();
    return;
  }
  const event = JSON.parse(body);
  console.log(seen.has(event.id) ? 'Again, ignored:' : 'New:', event.type, `#${event.seq}`);
  seen.add(event.id); // the same message can arrive twice
  response.writeHead(204).end();
}).listen(port, () => console.log(`Waiting for messages on port ${port}`));
