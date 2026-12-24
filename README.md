# Event Store: an event-sourced double-entry ledger

[![CI](https://github.com/Kkushak16/Event-Store/actions/workflows/ci.yml/badge.svg)](https://github.com/Kkushak16/Event-Store/actions/workflows/ci.yml)

Event Store is a backend service, written in Java, that moves money between accounts and stays correct under races, retries and concurrent servers. Every change is an immutable event. Every transaction has debits equal to credits. Every balance can be rebuilt from the events, and signed seals reveal changes to history, even by someone who controls the database.

It comes with a website where you can pay, ask why a balance is what it is, and attack the ledger yourself.

Built with Java 21, Spring Boot, PostgreSQL and plain SQL. **This is a learning project that uses play money only.**

![The attack page: 40 payments sent at once from a wallet with money for 10](docs/attack.png)

## What the tests prove

The tests run two API instances against a real PostgreSQL database, and rebuild every balance from the events after each integration test.

| Attack | Result |
|---|---|
| 1,000 simultaneous ₹1 payments from a ₹100 wallet | Exactly 100 succeed, 900 are rejected, balance is ₹0 |
| The same payment sent 1,000 times at once | Money moves once; every caller gets the same answer |
| 500 transfers in opposite directions at once | No deadlocks, totals unchanged |
| Unbalanced, edited, deleted or backdated rows written directly to the database | PostgreSQL rejects them |
| 200 simultaneous captures and voids of one hold | Exactly one wins |
| 100 simultaneous refunds of a tenth of a payment each | Exactly 10 succeed |
| A reversal and a refund of the same payment at once | Only one happens |
| 199 backdated deposits while their accounting day is being closed | None slips in after the close |
| 1,200 random operations from 8 groups of customers at once, covering every event type | Every rule still holds |
| All of history replayed with unchanged rules, after each integration test | Exactly the real balances |
| One client reading or spending another's money | `404`, nothing moves |
| The database owner edits an entry | The integrity check reports it |
| The database owner changes a payment in the event, entries and balances, so that everything still adds up | The seal reports it |
| The database owner recalculates the hashes | The signature is wrong without the signing key |
| The database owner deletes the newest seals | The published seals reveal it |
| Two servers making the same repeated payment | Each date is paid once |
| A webhook receiver that fails, or a server that dies while sending | The message is sent again, with the same ID |
| A request with a misspelled field, such as `amuont` | Refused, instead of capturing the full amount |
| A payment the risk check blocks, then sent again | Nothing moves; the retry gets the same block |
| An 11th payment within 10 minutes | Blocked, with held payments counted too |
| A risk scorer that hangs or throws | Abandoned after 50 ms; the rules decide and the event says so |
| History replayed with the same risk scorer | Every decision comes out the same |

Run them yourself. You need Java 21, Docker and Node 20 or later:

```bash
./mvnw verify
```

## Load and crash tests

k6 simulates 1,000 users against two API servers in containers. Full numbers and limits are in the [test report](docs/results/README.md).

| Test | Result |
|---|---|
| PostgreSQL killed during traffic | 20,207 confirmed payments, 0 lost, 0 duplicated |
| One API server killed during traffic | 25,770 confirmed payments, 0 lost, 0 duplicated |
| 1,000 users for one minute, all on one laptop | 51,358 requests, no errors, transfer p95 631 ms (target was 200 ms) |

```bash
load/run.sh kill-db
```

## Run it

```bash
docker compose up --build
```

Then open http://localhost:8081 and choose **Open a demo account**. The endpoints are documented at http://localhost:8081/swagger-ui.html.

This starts PostgreSQL and two API instances, on ports 8081 and 8082. Add `--profile monitoring` before `up` for a Grafana dashboard on port 3000. The operator key for local use is `local-operator-key`.

To put it on the internet with HTTPS, see [deploy/README.md](deploy/README.md).

### Use the API

```bash
# Create a client. The API key is shown once.
curl localhost:8081/v1/clients -H "Authorization: Bearer local-operator-key" \
  -H "Content-Type: application/json" -d '{"name":"alice","role":"CLIENT"}'

# Open a wallet with that key.
curl localhost:8081/v1/accounts -H "Authorization: Bearer <apiKey>" -H "Idempotency-Key: wallet-1" \
  -H "Content-Type: application/json" -d '{"kind":"WALLET","currency":"INR"}'

# Add ₹100.00 of play money. Amounts are whole paise, sent as strings.
curl localhost:8081/v1/deposits -H "Authorization: Bearer local-operator-key" -H "Idempotency-Key: deposit-1" \
  -H "Content-Type: application/json" -d '{"accountId":"<accountId>","amount":"10000"}'

# Rebuild all balances from events and compare.
curl localhost:8082/v1/integrity -H "Authorization: Bearer local-operator-key"
```

| Endpoint | Who | Purpose |
|---|---|---|
| `POST /v1/clients` | Operator | Create an API client |
| `GET /v1/clients` | Operator | The 100 newest clients |
| `POST /v1/clients/{id}/revoke` | Operator | Stop a client's key, webhooks and repeated payments for good |
| `POST /v1/clients/{id}/reset-key` | Operator | New key for a customer who lost theirs |
| `GET /v1/me` | Anyone with a key | Who am I |
| `POST /v1/me/rotate-key` | Anyone with a key | Replace your own key |
| `POST /v1/accounts` | Client | Open a wallet or merchant account |
| `GET /v1/accounts` | Owner; operator and auditor see all | Accounts and balances |
| `POST /v1/deposits` | Operator | Add play money |
| `POST /v1/transfers` | Client | Move money; merchants pay a 2% fee |
| `POST /v1/holds` | Client | Reserve money for a receiver, for 7 days by default |
| `POST /v1/holds/{id}/capture` | Receiver | Take all or part of the money; the rest is released |
| `POST /v1/holds/{id}/void` | Receiver, operator | Release the money |
| `GET /v1/accounts/{id}/holds` | Owner, operator, auditor | Holds to and from an account |
| `GET /v1/holds/{id}` | Payer, receiver, operator, auditor | Status of a hold |
| `POST /v1/transactions/{id}/refunds` | Receiver, operator | Give back all or part of a payment |
| `POST /v1/transactions/{id}/reversal` | Operator | Undo a whole deposit or payment, including the fee |
| `POST /v1/adjustments` | Operator | Ask for a manual correction |
| `GET /v1/adjustments` | Operator, auditor | Corrections waiting for a decision |
| `POST /v1/adjustments/{id}/approve` or `/reject` | A different operator | Decide on it |
| `POST /v1/accounts/{id}/status` | Operator | Freeze, unfreeze or close an account |
| `POST /v1/periods` | Operator | Close every accounting day up to a date (UTC) |
| `GET /v1/accounts/{id}/balance` | Owner, operator, auditor | Balance, held and available money |
| `GET /v1/accounts/{id}/balance?as_of=&known_at=` | Owner, operator, auditor | Balance at a past time, as known at a past time |
| `GET /v1/accounts/{id}/explain` | Owner, operator, auditor | Why the balance is what it is, step by step |
| `GET /v1/accounts/{id}/entries` | Owner, operator, auditor | Statement, newest first |
| `GET /v1/accounts/{id}/statement.csv` | Owner, operator, auditor | The newest 10,000 entries for a spreadsheet |
| `GET /v1/transactions/{id}` | Owner of an account in it, operator, auditor | Both sides of a transaction |
| `GET /v1/transactions/{id}/receipt` | Owner of an account in it, operator, auditor | Signed proof of a transaction |
| `POST /v1/forks` | Operator, auditor | Replay history with a different merchant fee or risk scorer |
| `GET /v1/risk/reviews` | Operator, auditor | Payments the risk check held, oldest first, with score and reasons |
| `POST /v1/risk/reviews/{holdId}/approve` or `/reject` | Operator | Decide on a payment the risk check held |
| `GET /v1/risk/checks?account=` | Operator, auditor | Risk decisions on an account's payments, newest first |
| `GET /v1/integrity` | Operator, auditor | Check the whole ledger and all seals |
| `GET /v1/reports/trial-balance` | Operator, auditor | Total debits and credits for each kind of account |
| `POST`, `GET /v1/standing-orders`, `DELETE /v1/standing-orders/{id}` | Client | Repeated payments |
| `POST`, `GET /v1/webhooks`, `DELETE /v1/webhooks/{id}` | Client | Where to send messages about your accounts |
| `GET /v1/webhooks/{id}/deliveries`, `POST .../{deliveryId}/retry` | Client | What was sent, and send it again |
| `GET /public/key`, `/public/seals/latest`, `/public/seals/{number}` | Anyone, no key | Check receipts and messages yourself |

Every `POST` that moves money or creates something needs an `Idempotency-Key` header. Requests that manage API keys do not, because the saved answer would contain a secret.

## Time travel

Each event stores two times: when it happened (`effective_at`) and when the ledger recorded it (`recorded_at`). Suppose a deposit from 10 January is recorded on 3 February:

- `?as_of=2025-01-31T23:59:59Z` includes it. This is the correct January balance.
- `?as_of=2025-01-31T23:59:59Z&known_at=2025-02-01T00:00:00Z` does not. This is what a report printed on 1 February said.

Closing an accounting day stops any later event from taking effect on it, so closed reports cannot change.

## What if the fee had been different?

A fork replays every event in memory under a different rule, through the same code as live payments, and reports the differences. It only reads, so real balances cannot change.

```bash
# What if merchants had paid 1.5% instead of 2% since 1 January?
curl localhost:8081/v1/forks -H "Authorization: Bearer local-operator-key" \
  -H "Content-Type: application/json" -d '{"from":"2026-01-01T00:00:00Z","merchantFeeBps":150}'
```

For one payment of ₹500.00, the merchant's line in the report looks like this, in paise:

```json
{"kind":"MERCHANT","currency":"INR","realBalance":"49000","forkBalance":"49250","difference":"250"}
```

With a higher fee, a merchant may not have had enough money for a payment it really made. The fork leaves out that payment and everything that depends on it, such as its refund, and lists them as refused.

The result shows what the rules would have produced, not how customers would have behaved. Payments that the ledger refused in reality are not events, so a fork cannot show that a lower fee would have let them through.

## Risk check

Before a payment or hold takes any lock, a scorer gives it a score from 0 to 1000 and names its reasons, such as a new receiver or many payments in 10 minutes. The decision is saved as a `RiskChecked` event with the inputs it was based on.

| Decision | What happens |
|---|---|
| Allow | The payment goes through as usual: `201`. |
| Review | A transfer becomes a hold for 24 hours: `202`. An operator approves it, which pays the receiver, or rejects it, which gives the money back. The receiver can also refuse it. |
| Block | Nothing moves: `422` with the score and reasons. The block is saved with the `Idempotency-Key`, so a retry gets the same answer. |

Three scorers are built in. Choose one with `LEDGER_RISK_SCORER`:

- `rules-2`, the default: review from 500, block from 800.
- `rules-1`: the same rules without the review band.
- `linear-1`: logistic regression trained by [scripts/risk/train.py](scripts/risk/train.py) on synthetic payments. A test checks that Java gives exactly the scores the Python script gives.

A scorer gets 50 ms (`LEDGER_RISK_TIMEOUT_MS`). If it is slower or fails, `rules-2` decides and the event records the fallback. Grafana shows the decisions and the scoring time.

A fork can replay every saved decision with another scorer. Replayed with the scorer that made them, the decisions must all come out the same; every integration test checks this.

```bash
# What would rules-1 have decided?
curl localhost:8081/v1/forks -H "Authorization: Bearer local-operator-key" \
  -H "Content-Type: application/json" -d '{"from":"2026-01-01T00:00:00Z","scorer":"rules-1"}'
```

The check is on in the tests and off in `docker compose`. Start it with `LEDGER_RISK=true docker compose up --build`, then try **Empty your wallet to a stranger** on the attack page.

## Why is my balance this number?

`GET /v1/accounts/{id}/explain` lists every step behind a balance, 50 at a time. Each step shows the change, the balance after it, the fee, the payment it corrects, and whether it was recorded on a later day than it happened. Add `as_of` and `known_at` to explain a past balance.

## Tamper evidence

Database permissions stop the app from changing history, but not the database's own administrator. So every second, a worker seals the new events:

1. Each event is hashed, and the hashes are combined into a Merkle tree with one root.
2. The root, together with the previous root, is signed with an Ed25519 key that is never in the database.
3. The signed root is added to a file outside the database.

Changing an old event changes the root, which breaks the signature. Deleting the newest batches leaves valid signatures, but the published file still lists them.

A receipt proves that one transaction is in a signed batch, without showing the other events. Anyone can check it without trusting the ledger. The checker shares no code with the server:

```bash
curl localhost:8081/v1/transactions/<transactionId>/receipt -H "Authorization: Bearer <apiKey>" > receipt.json
docker compose cp api1:/seals/public.pem .
docker compose cp api1:/seals/anchors.log .
node verify/verify.mjs receipt.json public.pem anchors.log
```

What this does not do:

- It detects changes and does not prevent them.
- An event is unprotected until it is sealed and published, normally one to two seconds.
- The published file is only as safe as the place it is stored. Locally it is in a Docker volume. In real use, copy it to a place that the ledger's administrators cannot change.
- Someone who controls the running server has the signing key. Only copies of the published file that are stored elsewhere protect against that.

## Webhooks

The ledger calls your server when something happens on your accounts. The message is saved in the same database transaction as the event (a transactional outbox), so a message exists exactly when its event does.

- A message that fails is sent again after 10 seconds, then 20, 40 and so on, up to 8 times. It can arrive twice, so receivers must remember the `id`.
- Each message is signed with the seal key. Receivers need only the public key, so there is no shared secret to leak. They should refuse messages older than a few minutes.
- Addresses inside private networks are refused, when the webhook is added and again before each message. Redirects are not followed.

```bash
node verify/webhook-receiver.mjs http://localhost:8081 9000
curl localhost:8081/v1/webhooks -H "Authorization: Bearer <apiKey>" -H "Idempotency-Key: hook-1" \
  -H "Content-Type: application/json" -d '{"url":"http://host.docker.internal:9000/"}'
```

## Repeated payments

A standing order pays every day, week or month. The payment and the step to the next date are one database transaction, so a crash or a second server cannot pay twice or skip a date. Dates are counted from the first one: 31 January, 28 February, 31 March. If there is too little money, that date is skipped and the reason is shown.

## How it fits together

![A website or app sends a payment to one of two API servers, which write to PostgreSQL in one transaction. Background workers inside the API servers read new events, publish signed seals to a file outside the database and send webhooks to the customer's server. A separate verifier checks the published seals.](docs/diagrams/architecture.svg)

The database enforces the rules, and the published seals reveal it if someone rewrites the database.

## How a transfer works

<img src="docs/diagrams/payment.svg" width="700" alt="One payment between the client, an API server and PostgreSQL. The steps are listed below. Afterwards, in the background, the event is sealed and a signed webhook is sent.">

One database transaction does all of this:

1. Claim the `Idempotency-Key`. A duplicate waits here, then gets the saved response.
2. Lock the customer balances in account order, which prevents deadlocks.
3. Check the available funds.
4. Insert the event, the transaction and its entries, then update the balances. The shared fee and cash accounts come last, so their locks are short.
5. Save the response and commit. PostgreSQL checks that debits equal credits before it accepts the commit.

## Design choices

- **The database enforces the rules, not only the code.** The app connects as a role that cannot update or delete history. A deferred trigger rejects unbalanced transactions, and a check constraint stops overdrafts.
- **Row locks instead of `SERIALIZABLE`.** Transfers that conflict wait their turn, so no retry loop is needed.
- **Idempotency keys live in PostgreSQL, not Redis.** The key and the money must commit together. With two stores, a crash between them could charge twice.
- **Live writes and replay share the same code.** `LedgerEvent.changes()` is the only place that decides how an event changes balances and held money. Forks use it too.
- **Unclear requests are refused.** Unknown fields, duplicate fields and wrong types get `400`. In a ledger, guessing costs money.
- **Mistakes are corrected, never edited.** Reversals, refunds and adjustments are new transactions, and reversals and refunds link to the original.
- **Two people for manual corrections.** A database constraint also stops an operator from approving their own request.
- **A frozen account keeps its promises.** It cannot start payments or holds, but a receiver can still capture a hold placed earlier.

## Known limits

- All paid transfers in one currency update the same fee account, so those updates run one at a time. This is the first bottleneck found in the load tests.
- The integrity check and forks replay every event, so they get slower as the ledger grows.
- A fork can change two rules: the merchant fee and the risk scorer.
- `linear-1` learned from synthetic payments, not real fraud. Its scores show the method, not real accuracy.
- A blocked payment never happens, so nobody learns whether it was really fraud.
- Payments sent at the same moment do not see each other's risk checks until they commit, so a burst can get past the 10-minute count.
- There is one signing key and no way to replace it yet.
- Time travel and explanations add up every entry of the account, so they get slower for accounts with a long history.
- Time travel covers balances, not held money.
- A refund does not return the platform fee. A reversal does.
- The rate limit, 50 requests per second for each API key, is counted on each server separately.
- Any operator can create another operator, so the two-person rule stops mistakes and one careless person, not a determined one.
- Webhook addresses are checked just before sending. An attacker who controls a domain name's answers to the millisecond could still get past that check.
- The website keeps API keys in the browser tab until it is closed. That is fine for play money, not for a bank.

## License

[MIT](LICENSE). The website font, Schibsted Grotesk, has its own [Open Font License](src/main/resources/static/fonts/OFL.txt).
