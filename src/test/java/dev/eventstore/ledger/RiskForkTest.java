package dev.eventstore.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

/** Same settings as RiskFallbackTest, so both share one application and its lenient test scorer. */
@TestPropertySource(properties = { "ledger.risk.enabled=true", "ledger.risk.timeout-ms=500" })
@Import(RiskFallbackTest.Scorers.class)
class RiskForkTest extends IntegrationTest {

	private JsonNode fork(String scorer) {
		Response r = post(OPERATOR, "/v1/forks", "{\"from\":\"2000-01-01T00:00:00Z\",\"scorer\":\"" + scorer + "\"}");
		assertThat(r.status()).as("%s", r.body()).isEqualTo(200);
		return r.body().get("scorer");
	}

	private static List<String> transitions(JsonNode replay) {
		var list = new ArrayList<String>();
		replay.get("transitions").forEach(t -> list.add(t.get("real").asString() + " to " + t.get("fork").asString()));
		return list;
	}

	@Test
	void theRulesWouldHaveBlockedAPaymentTheLenientScorerAllowedAndItWasReversed() {
		String alice = newClient("CLIENT");
		String wallet = fundedWallet(alice, 380);
		String known = openAccount(newClient("CLIENT"), "WALLET", "INR");
		String stranger = openAccount(newClient("CLIENT"), "WALLET", "INR");
		assertThat(post(alice, "/v1/transfers", transfer(wallet, known, "10")).status()).isEqualTo(201);
		// Rules: far above the usual 10, new receiver, new account, new payer, drains the balance = 900.
		Response lenient = post(alice, "/v1/transfers", transfer(wallet, stranger, "" + RiskFallbackTest.LENIENT));
		assertThat(lenient.status()).isEqualTo(201);
		assertThat(post(OPERATOR, "/v1/transactions/" + lenient.text("transactionId") + "/reversal", "").status())
			.isEqualTo(201);

		JsonNode replay = fork("rules-2");

		assertThat(replay.get("scorer").asString()).isEqualTo("rules-2");
		assertThat(replay.get("sameScorerMismatches").asLong()).as("rules-2 reproduces its own decisions").isZero();
		assertThat(transitions(replay)).contains("ALLOW to BLOCK");
		assertThat(replay.get("newlyBlockedLaterUndone").asLong()).isPositive();
		String checkId = lenient.body().get("risk").get("checkId").asString();
		var change = new ArrayList<JsonNode>();
		replay.get("changes").forEach(c -> {
			if (c.get("checkId").asString().equals(checkId)) {
				change.add(c);
			}
		});
		assertThat(change).hasSize(1);
		assertThat(change.get(0).get("scorerVersion").asString()).isEqualTo("test-1");
		assertThat(change.get(0).get("forkScore").asInt()).isEqualTo(900);
		assertThat(change.get(0).get("amount").asString()).isEqualTo("333");
	}

	@Test
	void rulesOneWouldHaveAllowedAPaymentSentToReview() {
		String alice = newClient("CLIENT");
		String wallet = fundedWallet(alice, 5_000);
		String fresh = openAccount(newClient("CLIENT"), "WALLET", "INR");
		assertThat(post(alice, "/v1/transfers", transfer(wallet, fresh, "5000")).status()).isEqualTo(202);

		JsonNode replay = fork("rules-1");

		assertThat(transitions(replay)).contains("REVIEW to ALLOW");
	}

	@Test
	void theTrainedScorerCanReplayEveryDecision() {
		String alice = newClient("CLIENT");
		String wallet = fundedWallet(alice, 100_000);
		assertThat(post(alice, "/v1/transfers", transfer(wallet, openAccount(newClient("CLIENT"), "WALLET", "INR"), "1000"))
			.status()).isEqualTo(201);

		JsonNode replay = fork("linear-1");

		assertThat(replay.get("scorer").asString()).isEqualTo("linear-1");
		assertThat(replay.get("checksReplayed").asLong()).isPositive();
	}

	@Test
	void anUnknownScorerIsRefused() {
		assertThat(post(OPERATOR, "/v1/forks", "{\"from\":\"2000-01-01T00:00:00Z\",\"scorer\":\"magic-9\"}").status())
			.isEqualTo(400);
	}
}
