package dev.eventstore.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import dev.eventstore.ledger.domain.RiskFeatures;
import dev.eventstore.ledger.domain.RiskScorer;
import dev.eventstore.ledger.domain.RulesScorer;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

/** A scorer that is slow or fails on chosen amounts, to show the deadline and the fallback. */
@TestPropertySource(properties = { "ledger.risk.enabled=true", "ledger.risk.timeout-ms=500" })
@Import(RiskFallbackTest.Scorers.class)
class RiskFallbackTest extends IntegrationTest {

	static final long SLOW = 777;
	static final long FAILING = 666;
	static final long A_LITTLE_SLOW = 555;
	/** Allowed whatever it looks like, so a fork with the rules scorer has a decision to change. */
	static final long LENIENT = 333;
	/** How many scorers run at once now, and the most seen. */
	static final AtomicInteger running = new AtomicInteger();
	static final AtomicInteger mostAtOnce = new AtomicInteger();

	@TestConfiguration
	static class Scorers {
		@Bean
		RiskScorer testScorer() {
			var rules = new RulesScorer();
			return new RiskScorer() {
				@Override
				public String version() {
					return "test-1";
				}

				@Override
				public Assessment assess(RiskFeatures f) {
					if (f.amount() == LENIENT) {
						return new Assessment(Decision.ALLOW, 0, List.of());
					}
					if (f.amount() == FAILING) {
						throw new IllegalStateException("scorer bug");
					}
					if (f.amount() == SLOW || f.amount() == A_LITTLE_SLOW) {
						mostAtOnce.accumulateAndGet(running.incrementAndGet(), Math::max);
						try {
							Thread.sleep(f.amount() == SLOW ? 5_000 : 300);
						}
						catch (InterruptedException e) {
							Thread.currentThread().interrupt();
							throw new IllegalStateException(e);
						}
						finally {
							running.decrementAndGet();
						}
					}
					return rules.assess(f);
				}
			};
		}
	}

	@Autowired
	MeterRegistry meters;

	private Response pay(long amount) {
		String alice = newClient("CLIENT");
		String wallet = fundedWallet(alice, 100_000);
		return post(alice, "/v1/transfers", transfer(wallet, openAccount(newClient("CLIENT"), "WALLET", "INR"), "" + amount));
	}

	private boolean fallback(Response r) {
		return appDb.sql("SELECT (payload ->> 'fallback')::boolean FROM events WHERE type = 'RiskChecked' AND payload ->> 'checkId' = ?")
			.param(r.body().get("risk").get("checkId").asString())
			.query(Boolean.class)
			.single();
	}

	private double decisions(String scorer, boolean fallback) {
		var counter = meters.find("ledger.risk.decisions").tag("scorer", scorer).tag("fallback", "" + fallback).counter();
		return counter == null ? 0 : counter.count();
	}

	@Test
	void theConfiguredScorerDecidesWhenItIsQuick() {
		double before = decisions("test-1", false);

		Response r = pay(1_000);

		assertThat(r.status()).isEqualTo(201);
		assertThat(r.body().get("risk").get("scorerVersion").asString()).isEqualTo("test-1");
		assertThat(fallback(r)).isFalse();
		assertThat(decisions("test-1", false)).isEqualTo(before + 1);
	}

	@Test
	void aSlowScorerIsAbandonedAtTheDeadlineAndTheRulesDecide() {
		double before = decisions("rules-2", true);
		Instant started = Instant.now();

		Response r = pay(SLOW);

		assertThat(Duration.between(started, Instant.now())).isLessThan(Duration.ofSeconds(3));
		assertThat(r.status()).isEqualTo(201);
		assertThat(r.body().get("risk").get("scorerVersion").asString()).isEqualTo("rules-2");
		assertThat(fallback(r)).isTrue();
		assertThat(decisions("rules-2", true)).isEqualTo(before + 1);
		assertThat(meters.find("ledger.risk.scoring").timer().count()).isPositive();
	}

	@Test
	void aFailingScorerFallsBackToo() {
		Response r = pay(FAILING);

		assertThat(r.status()).isEqualTo(201);
		assertThat(r.body().get("risk").get("scorerVersion").asString()).isEqualTo("rules-2");
		assertThat(fallback(r)).isTrue();
	}

	@Test
	void noLockIsHeldWhileScoring() throws Exception {
		String shop = openAccount(newClient("CLIENT"), "MERCHANT", "INR");
		String[] payers = new String[4];
		String[] wallets = new String[4];
		for (int i = 0; i < 4; i++) {
			payers[i] = newClient("CLIENT");
			wallets[i] = fundedWallet(payers[i], 100_000);
		}
		// One payment on its own, to compare with.
		Instant alone = Instant.now();
		assertThat(post(payers[0], "/v1/transfers", transfer(wallets[0], shop, "" + A_LITTLE_SLOW)).status()).isEqualTo(201);
		Duration one = Duration.between(alone, Instant.now());
		// The first parallel batch costs about a second for new connections, even with a quick scorer, so it is not timed.
		simultaneously(4, i -> post(0, payers[i], UUID.randomUUID().toString(), "/v1/transfers",
				transfer(wallets[i], shop, "" + A_LITTLE_SLOW)));
		mostAtOnce.set(0);
		Instant started = Instant.now();

		var replies = simultaneously(4, i -> post(0, payers[i], UUID.randomUUID().toString(), "/v1/transfers",
				transfer(wallets[i], shop, "" + A_LITTLE_SLOW)));

		Duration four = Duration.between(started, Instant.now());
		assertThat(mostAtOnce.get()).as("scorers running at once").isEqualTo(4);
		// One at a time would add at least 3 x 300 ms to a single payment's time.
		assertThat(four).isLessThan(one.plusMillis(600));
		assertThat(replies).allSatisfy(r -> assertThat(r.status()).isEqualTo(201));
		assertThat(replies).allSatisfy(r -> assertThat(r.body().get("risk").get("scorerVersion").asString()).isEqualTo("test-1"));
	}
}
