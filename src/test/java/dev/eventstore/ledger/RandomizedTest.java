package dev.eventstore.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.stream.Stream;

import dev.eventstore.ledger.domain.LedgerEvent;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

/**
 * Random operations, including invalid ones, from several groups of customers at once. Each request must
 * be accepted or cleanly refused, and the integrity check afterwards must find nothing wrong. The risk
 * check is on in the first instance only, like during a rolling deploy: its blocks must not break any rule.
 */
@TestPropertySource(properties = "ledger.risk.enabled=true")
class RandomizedTest extends IntegrationTest {
	private static final int GROUPS = 8;
	private static final int STEPS = 150;

	private static Stream<Class<?>> records(Class<?> type) {
		return type.isRecord() ? Stream.of(type)
				: Arrays.stream(type.getPermittedSubclasses()).flatMap(RandomizedTest::records);
	}

	@Test
	void randomOperationsKeepEveryRule() throws Exception {
		long seed = System.nanoTime();
		System.out.println("RandomizedTest seed: " + seed);
		long firstSeq = appDb.sql("SELECT max(seq) FROM events").query(Long.class).single();
		String secondOperator = newClient("OPERATOR");

		simultaneously(GROUPS, group -> {
			new Group(new Random(seed + group), group, secondOperator).run(seed);
			return null;
		});

		for (int i = 0; i < 100 && openHoldsOverdue(); i++) {
			Thread.sleep(100);
		}
		var seen = appDb.sql("SELECT DISTINCT type FROM events WHERE seq > ?").param(firstSeq).query(String.class).list();
		var all = records(LedgerEvent.class).map(Class::getSimpleName).distinct().toList();
		assertThat(seen).as("every event type happened, seed %d", seed).containsExactlyInAnyOrderElementsOf(all);
		forkStillBalances(0);
		forkStillBalances(new Random(seed).nextInt(300, 10_001));
	}

	/** Whatever the fee, debits equal credits in the fork: what we own changes by as much as what we owe. */
	private void forkStillBalances(int feeBps) {
		var report = post(OPERATOR, "/v1/forks", "{\"from\":\"2000-01-01T00:00:00Z\",\"merchantFeeBps\":" + feeBps + "}").body();
		assertThat(report.get("accountsChanged").asLong()).as("all differences are listed").isBetween(1L, 100L);
		long sum = 0;
		for (var d : report.get("differences")) {
			boolean owned = List.of("PLATFORM_CASH", "ADJUSTMENTS").contains(d.get("kind").asString());
			sum += Long.parseLong(d.get("difference").asString()) * (owned ? -1 : 1);
			if (List.of("WALLET", "MERCHANT").contains(d.get("kind").asString())) {
				assertThat(Long.parseLong(d.get("forkBalance").asString()))
					.isGreaterThanOrEqualTo(Long.parseLong(d.get("forkHeld").asString()));
			}
		}
		assertThat(sum).as("fee %d: %s", feeBps, report).isZero();
	}

	private boolean openHoldsOverdue() {
		return appDb.sql("SELECT EXISTS (SELECT FROM holds WHERE status = 'PLACED' AND expires_at < now() + interval '5 s')")
			.query(Boolean.class)
			.single();
	}

	private class Group {
		final Random random;
		final int instance;
		final String secondOperator;
		final String alice = newClient("CLIENT");
		final String shop = newClient("CLIENT");
		final String merchant = openAccount(shop, "MERCHANT", "INR");
		final List<String> wallets = List.of(fundedWallet(alice, 5_000), fundedWallet(alice, 5_000));
		final List<String> transactions = new ArrayList<>();
		final List<String> holds = new ArrayList<>();

		Group(Random random, int instance, String secondOperator) {
			this.random = random;
			this.instance = instance;
			this.secondOperator = secondOperator;
		}

		void run(long seed) {
			for (int step = 0; step < STEPS; step++) {
				int operation = random.nextInt(13);
				Response r = run(operation, "" + random.nextInt(1, 3_000));
				assertThat(r.status()).as("seed %d, group %d, step %d, operation %d: %s", seed, instance, step, operation, r.body())
					.isIn(200, 201, 202, 422);
				if (r.body().has("transactionId")) {
					transactions.add(r.text("transactionId"));
				}
				// A transfer held for review (202) may go to alice's own wallet, which the shop cannot see.
				if (r.status() == 201 && r.body().has("holdId") && !holds.contains(r.text("holdId"))) {
					holds.add(r.text("holdId"));
				}
			}
			// Time travel to now must agree with the cached balance.
			for (String account : wallets) {
				String path = "/v1/accounts/" + account + "/balance";
				assertThat(get(OPERATOR, path + "?as_of=" + Instant.now().plusSeconds(60)).text("balance"))
					.isEqualTo(get(OPERATOR, path).text("balance"));
			}
		}

		private Response send(String apiKey, String path, String body) {
			return post(instance + random.nextInt(2), apiKey, UUID.randomUUID().toString(), path, body);
		}

		private String pick(List<String> list) {
			return list.get(random.nextInt(list.size()));
		}

		private Response run(int operation, String amount) {
			String wallet = pick(wallets);
			return switch (operation) {
				case 0 -> send(OPERATOR, "/v1/deposits",
						"{\"accountId\":\"%s\",\"amount\":\"%s\",\"effectiveAt\":\"%s\"}".formatted(wallet, amount,
								nextOpenDay().minusDays(random.nextInt(2)) + "T06:00:00Z"));
				case 1 -> send(alice, "/v1/transfers",
						transfer(wallet, wallets.get(1 - wallets.indexOf(wallet)), amount));
				case 2 -> send(alice, "/v1/transfers", transfer(wallet, merchant, amount));
				case 3, 4 -> send(alice, "/v1/holds",
						"{\"fromAccountId\":\"%s\",\"toAccountId\":\"%s\",\"amount\":\"%s\",\"expiresInSeconds\":%d}"
							.formatted(wallet, merchant, amount, random.nextBoolean() ? 1 : 3600));
				case 5 -> holds.isEmpty() ? run(3, amount)
						: send(shop, "/v1/holds/" + pick(holds) + "/capture", "{\"amount\":\"" + amount + "\"}");
				case 6 -> holds.isEmpty() ? run(3, amount) : send(shop, "/v1/holds/" + pick(holds) + "/void", "");
				case 7 -> transactions.isEmpty() ? run(2, amount)
						: send(OPERATOR, "/v1/transactions/" + pick(transactions) + "/reversal", "");
				case 8 -> refund(amount);
				case 9 -> setStatus(wallet, random.nextInt(4) == 0 ? "FROZEN" : "ACTIVE");
				case 10 -> adjust(wallet, amount);
				case 11 -> review();
				default -> random.nextBoolean() ? closePeriod(nextOpenDay()) : closeNewAccount();
			};
		}

		private Response refund(String amount) {
			Response payment = run(2, amount);
			return payment.status() != 201 ? payment : send(shop,
					"/v1/transactions/" + payment.text("transactionId") + "/refunds",
					"{\"amount\":\"" + random.nextInt(1, 3_000) + "\"}");
		}

		private Response adjust(String wallet, String amount) {
			Response request = send(OPERATOR, "/v1/adjustments",
					"{\"accountId\":\"%s\",\"direction\":\"%s\",\"amount\":\"%s\",\"reason\":\"random\"}".formatted(wallet,
							random.nextBoolean() ? "CREDIT" : "DEBIT", amount));
			return send(secondOperator, "/v1/adjustments/" + request.text("adjustmentId")
					+ (random.nextInt(3) == 0 ? "/reject" : "/approve"), "");
		}

		/**
		 * A new wallet sends all its money to a new account, which the risk check always sends to review. Only
		 * the first instance has the check on, so the payment goes there.
		 */
		private Response review() {
			String fresh = fundedWallet(alice, 5_000);
			Response held = post(0, alice, UUID.randomUUID().toString(), "/v1/transfers",
					transfer(fresh, openAccount(shop, "WALLET", "INR"), "5000"));
			assertThat(held.status()).as("%s", held.body()).isEqualTo(202);
			return send(OPERATOR, "/v1/risk/reviews/" + held.text("holdId")
					+ (random.nextBoolean() ? "/reject" : "/approve"), "");
		}

		private Response closeNewAccount() {
			return setStatus(openAccount(alice, "WALLET", "INR"), "CLOSED");
		}
	}
}
