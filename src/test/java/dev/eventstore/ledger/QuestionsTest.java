package dev.eventstore.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.HashSet;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class QuestionsTest extends IntegrationTest {
	String alice;
	String shop;
	String wallet;
	String merchant;

	@BeforeEach
	void accounts() {
		alice = newClient("CLIENT");
		shop = newClient("CLIENT");
		wallet = fundedWallet(alice, 100_000);
		merchant = openAccount(shop, "MERCHANT", "INR");
	}

	private Response fork(String from, String rules) {
		return post(OPERATOR, "/v1/forks", "{\"from\":\"" + from + "\"" + rules + "}");
	}

	private JsonNode difference(Response report, String account) {
		for (JsonNode d : report.body().get("differences")) {
			if (d.get("accountId").asString().equals(account)) {
				return d;
			}
		}
		return null;
	}

	private String paid(String amount) {
		return post(alice, "/v1/transfers", transfer(wallet, merchant, amount)).text("transactionId");
	}

	@Test
	void differentFeeChangesOnlyTheFork() {
		paid("50000");
		Response report = fork("2000-01-01T00:00:00Z", ",\"merchantFeeBps\":150");
		JsonNode d = difference(report, merchant);
		assertThat(d.get("realBalance").asString()).isEqualTo("49000");
		assertThat(d.get("forkBalance").asString()).isEqualTo("49250");
		assertThat(d.get("difference").asString()).isEqualTo("250");
		assertThat(difference(report, wallet)).isNull();
		assertThat(balance(shop, merchant)).as("real money").isEqualTo(49_000);

		assertThat(fork("2000-01-01T00:00:00Z", ",\"merchantFeeBps\":200").body().get("accountsChanged").asLong()).isZero();
		assertThat(difference(fork("2000-01-01T00:00:00Z", ",\"merchantFeeBps\":10000"), merchant).get("forkBalance").asString())
			.as("a fee of 100% leaves nothing")
			.isEqualTo("0");
		Response future = fork(Instant.now().plusSeconds(3600).toString(), ",\"merchantFeeBps\":150");
		assertThat(future.body().get("accountsChanged").asLong()).as("no payment is that new").isZero();
	}

	@Test
	void forkIsForStaffAndChecksItsInput() {
		assertThat(post(alice, "/v1/forks", "{\"from\":\"2026-01-01T00:00:00Z\"}").status()).isEqualTo(403);
		assertThat(post(newClient("AUDITOR"), "/v1/forks", "{\"from\":\"2026-01-01T00:00:00Z\"}").status()).isEqualTo(200);
		assertThat(fork("2026-01-01T00:00:00Z", ",\"merchantFeeBps\":10001").status()).isEqualTo(400);
		assertThat(fork("2026-01-01T00:00:00Z", ",\"merchantFeeBps\":-1").status()).isEqualTo(400);
		assertThat(post(OPERATOR, "/v1/forks", "{}").status()).isEqualTo(400);
	}

	@Test
	void explanationShowsFeesCorrectionsLateEventsAndHolds() {
		String payment = paid("10000");
		post(OPERATOR, "/v1/transactions/" + payment + "/refunds", "{\"amount\":\"1000\"}");
		post(OPERATOR, "/v1/deposits", """
				{"accountId":"%s","amount":"700","effectiveAt":"%sT12:00:00Z"}""".formatted(merchant, nextOpenDay()));

		JsonNode e = get(shop, "/v1/accounts/" + merchant + "/explain").body();
		assertThat(e.get("balance").asString()).isEqualTo("9500");
		JsonNode deposit = e.get("steps").get(0);
		assertThat(deposit.get("recordedLate").asBoolean()).isTrue();
		assertThat(deposit.get("balanceAfter").asString()).isEqualTo("9500");
		JsonNode refund = e.get("steps").get(1);
		assertThat(refund.get("change").asString()).isEqualTo("-1000");
		assertThat(refund.get("corrects").asString()).isEqualTo(payment);
		JsonNode received = e.get("steps").get(2);
		assertThat(received.get("change").asString()).isEqualTo("9800");
		assertThat(received.get("amount").asString()).isEqualTo("10000");
		assertThat(received.get("fee").asString()).isEqualTo("200");
		assertThat(received.get("recordedLate").asBoolean()).isFalse();

		String hold = post(alice, "/v1/holds", transfer(wallet, merchant, "300")).text("holdId");
		assertThat(get(alice, "/v1/accounts/" + wallet + "/explain").body().get("openHolds").get(0).get("holdId").asString())
			.isEqualTo(hold);
		assertThat(get(alice, "/v1/accounts/" + merchant + "/explain").status()).isEqualTo(404);
	}

	@Test
	void pastBalanceIsExplainedTheSameWayAsItIsCalculated() throws Exception {
		Instant before = Instant.now();
		Thread.sleep(20);
		post(OPERATOR, "/v1/deposits", """
				{"accountId":"%s","amount":"700","effectiveAt":"%sT12:00:00Z"}""".formatted(wallet, nextOpenDay()));
		String path = "/v1/accounts/" + wallet;
		for (String time : new String[] { "?as_of=" + nextOpenDay().plusDays(1) + "T00:00:00Z", "?known_at=" + before }) {
			JsonNode e = get(alice, path + "/explain" + time).body();
			assertThat(e.get("balance").asString()).isEqualTo(get(alice, path + "/balance" + time).text("balance"));
			assertThat(e.get("steps")).hasSize(1);
			assertThat(e.get("openHolds").isNull()).isTrue();
		}
	}

	@Test
	void pagesOfAnExplanationAddUpToTheBalance() {
		for (int i = 0; i < 54; i++) {
			post(alice, "/v1/transfers", transfer(wallet, merchant, "100"));
		}
		String path = "/v1/accounts/" + wallet + "/explain";
		long sum = 0;
		int steps = 0;
		var balances = new HashSet<String>();
		for (String next = ""; next != null;) {
			JsonNode page = get(alice, path + next).body();
			balances.add(page.get("balance").asString());
			for (JsonNode step : page.get("steps")) {
				sum += Long.parseLong(step.get("change").asString());
				steps++;
			}
			next = page.get("nextBefore").isNull() ? null : "?before=" + page.get("nextBefore").asLong();
		}
		assertThat(steps).isEqualTo(55);
		assertThat(sum).isEqualTo(94_600);
		assertThat(balances).containsExactly("94600");
	}
}
