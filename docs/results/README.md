# Load and crash test results

19 and 20 December 2026. No ledger rule was broken in any run. The speed target was missed at 1,000 users.

Every scenario starts with an empty database. Afterwards, the runner rebuilds all balances from the events, checks that each transaction balances, and checks that each one belongs to exactly one idempotency key. The crash results are from the current version. The speed tables are from an earlier version, before holds and tamper evidence, with one run of each scenario.

## Correctness under load

| Scenario | Result |
|---|---|
| 1,000 simultaneous ₹1 payments from a ₹100 wallet | 100 accepted, 900 rejected, balance ₹0 |
| One payment sent 1,000 times at once | Charged once |
| 1,000 payments in opposite directions between two wallets | Balances unchanged |
| 1,000 users pay one merchant at once | Every payment arrived, minus the 2% fee |
| PostgreSQL killed during traffic, then restarted | 20,207 confirmed payments, 0 lost, 0 duplicated |
| One of two API servers killed, then restarted | 25,770 confirmed payments, 0 lost, 0 duplicated |

In the crash tests, the process gets `SIGKILL` at least 10 seconds into the traffic. Clients retry with the same idempotency key. "Confirmed" means a client received `201`, and every confirmed ID is then looked up in the database. This covers process crashes, not power loss or a damaged disk.

## Speed

Mixed traffic: 50% payments between users, 20% merchant payments, 30% balance checks. Times are for transfers, measured by the client.

| Load | p50 | p95 | p99 |
|---|---|---|---|
| 250 requests/s | 5 ms | 8 ms | 11 ms |
| 500 requests/s | 14 ms | 940 ms | 1,335 ms |
| 750 requests/s | 5 ms | 11 ms | 32 ms |
| 1,000 requests/s | 6 ms | 110 ms | 212 ms |
| 1,500 requests/s offered, about 990 served | 140 ms | 699 ms | 1,023 ms |
| **1,000 users for 60 s, about 860 requests/s** | **70 ms** | **631 ms** | **1,146 ms** |

**The target was p95 under 200 ms at 1,000 users. It was missed.** In calm parts of that run, p95 inside the API was 16 to 76 ms. It rose above one second when CPU use across the whole machine rose to about 75%. The slow 500 requests/s step shows the same kind of short stall, and its cause is not confirmed.

![Grafana dashboard during the 1,000-user run](dashboard.png)

## The bottleneck, and what changed

Every merchant payment updates the same fee account. At first, a payment locked that row at the start and held it until commit, so paid transfers levelled off at about 170 per second and other requests ran out of database connections while they waited.

Fee and cash accounts have no minimum balance, so nothing needs to be checked while they are locked. They are now updated last, which shortens the lock.

| | Before | After |
|---|---|---|
| 1,000 users: requests completed in 60 s | 42,608 | 51,358 |
| 1,000 users: transfer p95 | 1,265 ms | 631 ms |
| 1,500 requests/s: requests served in 10 s | 5,799 | 9,883 |

This compares one run of each. Results vary between runs, so treat it as a clear direction and not an exact gain. The next step would be splitting the fee account into several rows.

## After adding holds and corrections

The speed tables above were measured before holds, refunds and accounting periods existed. This compares both versions at 500 requests per second for 25 seconds, two runs each, in turn, without the monitoring containers. Times are for transfers.

| | Before, runs 1 and 2 | After, runs 1 and 2 |
|---|---|---|
| p50 | 4 and 5 ms | 5 and 6 ms |
| p95 | 6 and 13 ms | 8 and 10 ms |
| p99 | 8 and 43 ms | 13 and 25 ms |

A typical transfer takes about 1 ms longer. The race scenario was repeated and still gives exact results. When 1,000 users pay one merchant at once, the median wait was 3.9 s, up from 3.0 s, in one run of each.

## After adding tamper evidence

The same comparison, two runs each, between the version before sealing and the version with it:

| | Before, runs 1 and 2 | After, runs 1 and 2 |
|---|---|---|
| p50 | 5 and 4 ms | 5 and 3 ms |
| p95 | 8 and 7 ms | 8 and 5 ms |
| p99 | 20 and 11 ms | 24 and 6 ms |

Sealing has no measurable effect on transfers, because it happens in the background. After one crash test, all 34,332 events were sealed, and the full integrity check of those events took 1.5 seconds.

## After adding webhooks, standing orders and rate limits

The same comparison between the version before these features and the version with them, with the rate limit turned off and no webhooks or standing orders set up. The old version ran four times and the new one five times.

| | Before, 4 runs | After, 4 of 5 runs | After, 1 of 5 runs |
|---|---|---|---|
| p50 | 5 to 7 ms | 4 to 7 ms | 7 ms |
| p95 | 8 to 11 ms | 8 to 11 ms | 905 ms |
| p99 | 20 to 41 ms | 20 to 25 ms | 1,330 ms |

Four of the five runs show no difference. One had a stall like the one at 500 requests per second in the first table. That one happened before these features existed, but the cause of both is not confirmed.

The production setup in `deploy/` was also started on the laptop, with HTTPS and Caddy in front. With one API server stopped, the first request took 3.5 seconds and the next seven about 0.2 seconds. All succeeded.

## Replaying history as a fork

After the API crash test, a fork with unchanged rules replayed all 36,529 events and matched every stored balance. The first call took 2.3 seconds. A second fork, with a 1.5% fee, took 0.2 seconds.

## A bug these tests found

A few valid payments, about one in tens of thousands, were refused with "Effective time is in the future". The rule against future dates compared the start time of a transaction with the clock a few milliseconds later. The clock in Docker sometimes jumps back by about 2 ms, so a payment dated "now" could look like a future one. No money was lost.

The rule now always accepts "now", and a test simulates a slow clock. Four runs after the fix, with about 100,000 payments, had no refused payments.

## Limits of these tests

- The load generator, two API servers, PostgreSQL and monitoring shared one laptop: Intel i7-13620H, 16 GB RAM, Windows 11 and Docker Desktop. They competed for the same CPU.
- The traffic run lasted one minute. Slow problems, such as memory growth, need a longer run and have not been tested.
- The highest load was 1,500 requests per second. An attempt with 5,000 simulated users ran the laptop out of memory.
- With the database down under full load, an API request took 12.5 seconds to return `503`, because it queued behind others that were also waiting.
- For about 20 seconds after a restart, the Java servers are slower. That period is reported separately as `cold_start` in the JSON files.

## Run them yourself

You need Docker and Bash (Git Bash works on Windows). Allow about 6 GB of free memory.

```bash
load/run.sh races      # exact-result race conditions
load/run.sh traffic    # 1,000 users for one minute
load/run.sh ramp       # 250 to 1,500 requests per second
load/run.sh kill-db    # kill PostgreSQL during traffic
load/run.sh kill-app   # kill one API server during traffic

SECONDS_PER_STEP=600 load/run.sh traffic   # ten minutes
```

Versions: Java 21, Spring Boot 4.2.1, PostgreSQL 18.7 with default settings, k6 2.4.0. Each API server had 1 GB of memory and 10 database connections. PostgreSQL had 1 GB.
