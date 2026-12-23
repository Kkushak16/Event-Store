package dev.eventstore.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

/** The other tests run with the risk check off. Only the first instance has it on, so this uses only that one. */
@TestPropertySource(properties = "ledger.risk.enabled=true")
class RiskTest extends IntegrationTest {

	private long checks(String payer) {
		return appDb.sql("SELECT count(*) FROM risk_checks WHERE payer_account_id = ?::uuid")
			.param(payer)
			.query(Long.class)
			.single();
	}

	@Test
	void anAllowedTransferCarriesItsDecisionAndRecordsIt() {
		String alice = newClient("CLIENT");
		String wallet = fundedWallet(alice, 100_000);
		String other = openAccount(newClient("CLIENT"), "WALLET", "INR");

		Response r = post(alice, "/v1/transfers", transfer(wallet, other, "1000"));

		assertThat(r.status()).isEqualTo(201);
		var risk = r.body().get("risk");
		assertThat(risk.get("decision").asString()).isEqualTo("ALLOW");
		assertThat(risk.get("scorerVersion").asString()).isEqualTo("rules-1");
		assertThat(risk.get("reasons").toString()).contains("NEW_RECEIVER");
		// The event names the payment it is about.
		String subject = appDb.sql("""
				SELECT payload ->> 'subjectId' FROM events
				WHERE type = 'RiskChecked' AND payload ->> 'checkId' = ?""")
			.param(risk.get("checkId").asString())
			.query(String.class)
			.single();
		assertThat(subject).isEqualTo(r.text("transactionId"));
		assertThat(checks(wallet)).isEqualTo(1);
	}

	@Test
	void aBlockedPaymentMovesNothingAndARetryGetsTheSameBlock() {
		String alice = newClient("CLIENT");
		String wallet = fundedWallet(alice, 10_000);
		String known = openAccount(newClient("CLIENT"), "WALLET", "INR");
		String stranger = openAccount(newClient("CLIENT"), "WALLET", "INR");
		assertThat(post(alice, "/v1/transfers", transfer(wallet, known, "100")).status()).isEqualTo(201);

		// Everything left, to a brand-new receiver, 99 times the usual payment.
		String key = UUID.randomUUID().toString();
		Response first = post(0, alice, key, "/v1/transfers", transfer(wallet, stranger, "9900"));
		Response retry = post(0, alice, key, "/v1/transfers", transfer(wallet, stranger, "9900"));

		assertThat(first.status()).isEqualTo(422);
		assertThat(first.text("type")).isEqualTo("urn:event-store:risk-blocked");
		assertThat(first.body().get("reasons").toString()).contains("AMOUNT_FAR_ABOVE_USUAL", "DRAINS_BALANCE");
		assertThat(retry.status()).isEqualTo(422);
		assertThat(retry.text("checkId")).isEqualTo(first.text("checkId"));
		assertThat(checks(wallet)).as("the retry is not scored again").isEqualTo(2);
		assertThat(balance(alice, wallet)).isEqualTo(9_900);
		assertThat(balance(OPERATOR, stranger)).isZero();
		// A block has no subject: no transaction exists for it.
		assertThat(appDb.sql("""
				SELECT payload -> 'subjectId' = 'null' FROM events
				WHERE type = 'RiskChecked' AND payload ->> 'checkId' = ?""")
			.param(first.text("checkId"))
			.query(Boolean.class)
			.single()).isTrue();
	}

	@Test
	void tenPaymentsInTenMinutesBlockTheNextOneHoldsIncluded() {
		String alice = newClient("CLIENT");
		String wallet = fundedWallet(alice, 100_000);
		String shop = openAccount(newClient("CLIENT"), "MERCHANT", "INR");

		Response hold = post(alice, "/v1/holds", """
				{"fromAccountId":"%s","toAccountId":"%s","amount":"1"}""".formatted(wallet, shop));
		assertThat(hold.status()).isEqualTo(201);
		assertThat(hold.body().get("risk").get("decision").asString()).isEqualTo("ALLOW");
		for (int i = 0; i < 9; i++) {
			assertThat(post(alice, "/v1/transfers", transfer(wallet, shop, "1")).status()).isEqualTo(201);
		}

		Response eleventh = post(alice, "/v1/holds", """
				{"fromAccountId":"%s","toAccountId":"%s","amount":"1"}""".formatted(wallet, shop));

		assertThat(eleventh.status()).isEqualTo(422);
		assertThat(eleventh.body().get("reasons").toString()).contains("MANY_PAYMENTS_10_MINUTES");
		assertThat(get(alice, "/v1/accounts/" + wallet + "/balance").text("held")).isEqualTo("1");
	}
}
