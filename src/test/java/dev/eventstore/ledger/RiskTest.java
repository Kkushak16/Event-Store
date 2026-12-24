package dev.eventstore.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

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
		assertThat(risk.get("scorerVersion").asString()).isEqualTo("rules-2");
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

	/** A new wallet sends all of its money to a brand-new account: 100 + 100 + 200 + 200 = 600, a review. */
	private Response heldTransfer(String payer, String wallet, String receiver) {
		Response r = post(payer, "/v1/transfers", transfer(wallet, receiver, "5000"));
		assertThat(r.status()).isEqualTo(202);
		assertThat(r.text("status")).isEqualTo("PLACED");
		assertThat(r.body().get("risk").get("decision").asString()).isEqualTo("REVIEW");
		assertThat(r.body().get("risk").get("score").asInt()).isEqualTo(600);
		return r;
	}

	@Test
	void aReviewedTransferWaitsAsAHoldAndApprovalPaysIt() {
		String alice = newClient("CLIENT");
		String wallet = fundedWallet(alice, 5_000);
		String bob = newClient("CLIENT");
		String fresh = openAccount(bob, "WALLET", "INR");
		String key = UUID.randomUUID().toString();
		Response first = post(0, alice, key, "/v1/transfers", transfer(wallet, fresh, "5000"));
		assertThat(first.status()).isEqualTo(202);
		String hold = first.text("holdId");

		Response retry = post(0, alice, key, "/v1/transfers", transfer(wallet, fresh, "5000"));
		assertThat(retry.status()).as("a retry gets the same 202").isEqualTo(202);
		assertThat(retry.text("holdId")).isEqualTo(hold);
		assertThat(get(alice, "/v1/accounts/" + wallet + "/balance").text("held")).isEqualTo("5000");
		// The receiver cannot take the money while it waits.
		assertThat(post(bob, "/v1/holds/" + hold + "/capture", "{}").status()).isEqualTo(422);
		assertThat(post(alice, "/v1/risk/reviews/" + hold + "/approve", "").status()).isEqualTo(403);

		Response approved = post(OPERATOR, "/v1/risk/reviews/" + hold + "/approve", "");

		assertThat(approved.status()).isEqualTo(200);
		assertThat(balance(alice, wallet)).isZero();
		assertThat(balance(bob, fresh)).isEqualTo(5_000);
		assertThat(post(OPERATOR, "/v1/risk/reviews/" + hold + "/reject", "").status()).isEqualTo(422);
	}

	@Test
	void aRejectedTransferGivesTheMoneyBack() {
		String alice = newClient("CLIENT");
		String wallet = fundedWallet(alice, 5_000);
		String fresh = openAccount(newClient("CLIENT"), "WALLET", "INR");
		String hold = heldTransfer(alice, wallet, fresh).text("holdId");

		Response rejected = post(OPERATOR, "/v1/risk/reviews/" + hold + "/reject", "");

		assertThat(rejected.status()).isEqualTo(200);
		assertThat(rejected.text("status")).isEqualTo("VOIDED");
		assertThat(balance(alice, wallet)).isEqualTo(5_000);
		assertThat(get(alice, "/v1/accounts/" + wallet + "/balance").text("held")).isEqualTo("0");
		assertThat(post(OPERATOR, "/v1/risk/reviews/" + hold + "/approve", "").status()).isEqualTo(422);
	}

	@Test
	void theReceiverCanRefuseAHeldTransfer() {
		String alice = newClient("CLIENT");
		String wallet = fundedWallet(alice, 5_000);
		String bob = newClient("CLIENT");
		String hold = heldTransfer(alice, wallet, openAccount(bob, "WALLET", "INR")).text("holdId");

		assertThat(post(bob, "/v1/holds/" + hold + "/void", "").status()).isEqualTo(201);

		assertThat(balance(alice, wallet)).isEqualTo(5_000);
		assertThat(get(alice, "/v1/accounts/" + wallet + "/balance").text("held")).isEqualTo("0");
	}

	@Test
	void anApprovedHoldRequestIsCapturedByTheReceiverAsUsual() {
		String alice = newClient("CLIENT");
		String wallet = fundedWallet(alice, 5_000);
		String bob = newClient("CLIENT");
		String fresh = openAccount(bob, "WALLET", "INR");
		Response placed = post(alice, "/v1/holds", """
				{"fromAccountId":"%s","toAccountId":"%s","amount":"5000"}""".formatted(wallet, fresh));
		assertThat(placed.status()).isEqualTo(201);
		assertThat(placed.body().get("risk").get("decision").asString()).isEqualTo("REVIEW");
		String hold = placed.text("holdId");
		assertThat(post(bob, "/v1/holds/" + hold + "/capture", "{}").status()).isEqualTo(422);

		assertThat(post(OPERATOR, "/v1/risk/reviews/" + hold + "/approve", "").text("status")).isEqualTo("PLACED");

		assertThat(post(bob, "/v1/holds/" + hold + "/capture", "{}").status()).isEqualTo(201);
		assertThat(balance(bob, fresh)).isEqualTo(5_000);
	}

	/** Pages through the review queue, oldest first, as an operator would. */
	private JsonNode waitingReview(String hold) {
		long after = 0;
		while (true) {
			JsonNode page = get(OPERATOR, "/v1/risk/reviews?after=" + after).body();
			for (JsonNode review : page) {
				if (review.get("holdId").asString().equals(hold)) {
					return review;
				}
			}
			if (page.size() < 50) {
				return null;
			}
			after = page.get(page.size() - 1).get("seq").asLong();
		}
	}

	@Test
	void operatorsSeeTheReviewQueueAndEachAccountsDecisions() {
		String alice = newClient("CLIENT");
		String wallet = fundedWallet(alice, 5_000);
		String fresh = openAccount(newClient("CLIENT"), "WALLET", "INR");
		String hold = heldTransfer(alice, wallet, fresh).text("holdId");

		JsonNode waiting = waitingReview(hold);
		assertThat(waiting).isNotNull();
		assertThat(waiting.get("subject").asString()).isEqualTo("TRANSFER");
		assertThat(waiting.get("amount").asString()).isEqualTo("5000");
		assertThat(waiting.get("score").asInt()).isEqualTo(600);
		assertThat(waiting.get("reasons").toString()).contains("NEW_RECEIVER");
		assertThat(get(alice, "/v1/risk/reviews").status()).isEqualTo(403);
		assertThat(get(alice, "/v1/risk/checks?account=" + wallet).status()).isEqualTo(403);

		JsonNode checks = get(newClient("AUDITOR"), "/v1/risk/checks?account=" + wallet).body();
		assertThat(checks).hasSize(1);
		assertThat(checks.get(0).get("decision").asString()).isEqualTo("REVIEW");
		assertThat(checks.get(0).get("subjectId").asString()).isEqualTo(hold);
		assertThat(checks.get(0).get("receiverAccountId").asString()).isEqualTo(fresh);

		assertThat(post(OPERATOR, "/v1/risk/reviews/" + hold + "/reject", "").status()).isEqualTo(200);
		assertThat(waitingReview(hold)).as("a decided review leaves the queue").isNull();
	}

	@Test
	void anUnreviewedHoldExpiresAndGivesTheMoneyBack() throws Exception {
		String alice = newClient("CLIENT");
		String wallet = fundedWallet(alice, 5_000);
		String fresh = openAccount(newClient("CLIENT"), "WALLET", "INR");
		Response placed = post(alice, "/v1/holds", """
				{"fromAccountId":"%s","toAccountId":"%s","amount":"5000","expiresInSeconds":1}""".formatted(wallet, fresh));
		assertThat(placed.body().get("risk").get("decision").asString()).isEqualTo("REVIEW");
		String path = "/v1/holds/" + placed.text("holdId");

		waitUntil(() -> get(alice, path).text("status").equals("EXPIRED"));

		assertThat(get(alice, "/v1/accounts/" + wallet + "/balance").text("held")).isEqualTo("0");
		assertThat(balance(alice, wallet)).isEqualTo(5_000);
		assertThat(waitingReview(placed.text("holdId"))).isNull();
		assertThat(post(OPERATOR, "/v1/risk/reviews/" + placed.text("holdId") + "/approve", "").status())
			.isEqualTo(422);
	}

	private String features(String checkId) {
		return appDb.sql("SELECT e.payload ->> 'features' FROM risk_checks r JOIN events e ON e.seq = r.event_seq WHERE r.id = ?::uuid")
			.param(checkId)
			.query(String.class)
			.single();
	}

	@Test
	void aDepositBackdatedToBeforeAPaymentDoesNotChangeWhatItWasScoredOn() {
		String alice = newClient("CLIENT");
		String wallet = fundedWallet(alice, 10_000);
		Response paid = post(alice, "/v1/transfers", transfer(wallet, openAccount(alice, "WALLET", "INR"), "100"));
		String checkId = paid.body().get("risk").get("checkId").asString();
		String before = features(checkId);

		String backdated = Instant.now().minus(Duration.ofHours(1)).toString();
		assertThat(post(OPERATOR, "/v1/deposits", """
				{"accountId":"%s","amount":"90000","effectiveAt":"%s"}""".formatted(wallet, backdated)).status())
			.isEqualTo(201);

		// The payment was scored on what the ledger knew then; the fork in the after-test check replays it too.
		assertThat(features(checkId)).isEqualTo(before);
	}

	@Test
	void anEditedRiskDecisionIsFoundByTheSeal() throws Exception {
		String alice = newClient("CLIENT");
		String wallet = fundedWallet(alice, 5_000);
		String checkId = heldTransfer(alice, wallet, openAccount(newClient("CLIENT"), "WALLET", "INR")).body()
			.get("risk")
			.get("checkId")
			.asString();
		long event = appDb.sql("SELECT event_seq FROM risk_checks WHERE id = ?::uuid").param(checkId).query(Long.class).single();
		waitUntil(() -> appDb.sql("SELECT count(*) FROM sealed_events WHERE event_seq = ?").param(event).query(Long.class).single() == 1);
		String setScore = "UPDATE events SET payload = jsonb_set(payload, '{score}', '%d') WHERE seq = " + event;

		var problems = new ArrayList<String>();
		try {
			OWNER_DB.sql(setScore.formatted(100)).update();
			get(OPERATOR, "/v1/integrity").body().get("problems").forEach(p -> problems.add(p.asString()));
		}
		finally {
			OWNER_DB.sql(setScore.formatted(600)).update();
		}
		assertThat(problems).contains("Event " + event + " was changed after it was sealed");
	}

	@Test
	void anUnknownReviewIsNotFound() {
		assertThat(post(OPERATOR, "/v1/risk/reviews/" + UUID.randomUUID() + "/approve", "").status()).isEqualTo(404);
	}
}
