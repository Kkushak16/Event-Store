# Event Store: an event-sourced double-entry ledger

[![CI](https://github.com/Kkushak16/Event-Store/actions/workflows/ci.yml/badge.svg)](https://github.com/Kkushak16/Event-Store/actions/workflows/ci.yml)

A backend service that moves money between accounts and stays correct under races, retries and concurrent servers. Every change is an immutable event. Every transaction has debits equal to credits. Every balance can be rebuilt from the events.

Built with Java 21, Spring Boot, PostgreSQL and plain SQL. **This is a learning project that uses play money only.**

## What the tests prove

The tests run two API instances against a real PostgreSQL database, and rebuild every balance from the events after each integration test.

| Attack | Result |
|---|---|
| 1,000 simultaneous ₹1 payments from a ₹100 wallet | Exactly 100 succeed, 900 are rejected, balance is ₹0 |
| The same payment sent 1,000 times at once | Money moves once; every caller gets the same answer |
| 500 transfers in opposite directions at once | No deadlocks, totals unchanged |
| Unbalanced, edited, deleted or backdated rows written directly to the database | PostgreSQL rejects them |
| One client reading or spending another's money | `404`, nothing moves |
| The database owner edits an entry | The integrity check reports it |

Run them yourself. You need Java 21 and Docker:

```bash
./mvnw verify
```

## Load and crash tests

k6 simulates 1,000 users against two API servers in containers. Full numbers and limits are in the [test report](docs/results/README.md).

| Test | Result |
|---|---|
| PostgreSQL killed during traffic | 19,793 confirmed payments, 0 lost, 0 duplicated |
| One API server killed during traffic | 26,029 confirmed payments, 0 lost, 0 duplicated |
| 1,000 users for one minute, all on one laptop | 51,358 requests, no errors, transfer p95 631 ms (target was 200 ms) |

```bash
load/run.sh kill-db
```

## Run it

```bash
docker compose up --build
```

This starts PostgreSQL and two API instances, on ports 8081 and 8082. Add `--profile monitoring` before `up` for a Grafana dashboard on port 3000. The operator key for local use is `local-operator-key`.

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
| `POST /v1/accounts` | Client | Open a wallet or merchant account |
| `POST /v1/deposits` | Operator | Add play money |
| `POST /v1/transfers` | Client | Move money; merchants pay a 2% fee |
| `GET /v1/accounts/{id}/balance` | Owner, operator, auditor | Current balance |
| `GET /v1/accounts/{id}/entries` | Owner, operator, auditor | Statement, newest first |
| `GET /v1/integrity` | Operator, auditor | Check the whole ledger |

## How a transfer works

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
- **Live writes and replay share the same code.** `LedgerEvent.postings()` is the only place that decides which accounts are debited and credited.

## Known limits

- All paid transfers in one currency update the same fee account, so those updates run one at a time. This is the first bottleneck found in the load tests.
- The integrity check replays every event, so it gets slower as the ledger grows.
- Someone with full database access could change events, entries and balances consistently. Detecting that needs signed hashes stored elsewhere, which is planned.
- There is no rate limiting, TLS or API key revocation yet.

## Next

Holds, refunds and time-travel queries, then tamper evidence, then replaying history under different rules.
