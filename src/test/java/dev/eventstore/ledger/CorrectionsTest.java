package dev.eventstore.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class CorrectionsTest extends IntegrationTest {
	String alice;
	String shop;
	String wallet;
	String merchant;

	@BeforeEach
	void accounts() {
		alice = newClient("CLIENT");
		shop = newClient("CLIENT");
		wallet = fundedWallet(alice, 10_000);
		merchant = openAccount(shop, "MERCHANT", "INR");
	}

	private String paid(String amount) {
		return post(alice, "/v1/transfers", transfer(wallet, merchant, amount)).text("transactionId");
	}

	private Response reverse(String transaction) {
		return post(OPERATOR, "/v1/transactions/" + transaction + "/reversal", "");
	}

	private Response refund(String apiKey, String transaction, String amount) {
		return post(apiKey, "/v1/transactions/" + transaction + "/refunds", "{\"amount\":\"" + amount + "\"}");
	}

	private Response deposit(String amount, String effectiveAt) {
		return post(OPERATOR, "/v1/deposits", """
				{"accountId":"%s","amount":"%s","effectiveAt":"%s"}""".formatted(wallet, amount, effectiveAt));
	}

	@Test
	void reversalReturnsEverythingIncludingTheFeeOnce() {
		String payment = paid("5000");
		Response reversal = reverse(payment);
		assertThat(reversal.status()).isEqualTo(201);
		assertThat(balance(alice, wallet)).isEqualTo(10_000);
		assertThat(balance(shop, merchant)).isZero();
		assertThat(reverse(payment).status()).isEqualTo(422);
		assertThat(refund(shop, payment, "1").status()).isEqualTo(422);
		assertThat(reverse(reversal.text("transactionId")).status()).as("reversing a reversal").isEqualTo(422);
		assertThat(post(shop, "/v1/transactions/" + payment + "/reversal", "").status()).isEqualTo(403);
	}

	@Test
	void reversalFailsWhenTheMoneyIsAlreadySpent() {
		String payment = post(alice, "/v1/transfers", transfer(wallet, openAccount(shop, "WALLET", "INR"), "5000"))
			.text("transactionId");
		String receiver = appDb.sql("SELECT account_id::text FROM entries WHERE transaction_id = ?::uuid AND direction = 'CREDIT'")
			.param(payment)
			.query(String.class)
			.single();
		post(shop, "/v1/transfers", transfer(receiver, merchant, "1"));
		assertThat(reverse(payment).text("detail")).isEqualTo("Insufficient funds");
	}

	@Test
	void refundsCannotExceedThePayment() throws Exception {
		String payment = paid("1000");
		paid("5000"); // so the merchant can afford a refund that includes the fee

		var responses = simultaneously(100, i -> post(i, shop, UUID.randomUUID().toString(),
				"/v1/transactions/" + payment + "/refunds", "{\"amount\":\"100\"}"));

		assertThat(responses).filteredOn(r -> r.status() == 201).hasSize(10);
		assertThat(responses).filteredOn(r -> r.status() == 422).hasSize(90);
		assertThat(balance(alice, wallet)).isEqualTo(5_000);
		assertThat(reverse(payment).status()).isEqualTo(422);
	}

	@Test
	void reversalAndRefundCannotBothHappen() throws Exception {
		String payment = paid("1000");
		paid("5000");
		var responses = simultaneously(100,
				i -> i / 2 % 2 == 0
						? post(i, OPERATOR, UUID.randomUUID().toString(), "/v1/transactions/" + payment + "/reversal", "")
						: post(i, shop, UUID.randomUUID().toString(), "/v1/transactions/" + payment + "/refunds",
								"{\"amount\":\"1000\"}"));
		assertThat(responses).filteredOn(r -> r.status() == 201).hasSize(1);
		assertThat(balance(alice, wallet)).isEqualTo(5_000);
	}

	@Test
	void onlyTheReceiverOrAnOperatorCanRefund() {
		String payment = paid("1000");
		assertThat(refund(alice, payment, "1").status()).isEqualTo(404);
		assertThat(refund(newClient("CLIENT"), payment, "1").status()).isEqualTo(404);
		assertThat(refund(shop, UUID.randomUUID().toString(), "1").status()).isEqualTo(404);
		assertThat(refund(OPERATOR, payment, "1").status()).isEqualTo(201);
		setStatus(merchant, "FROZEN");
		assertThat(refund(shop, payment, "1").status()).isEqualTo(422);
		assertThat(refund(OPERATOR, payment, "1").status()).isEqualTo(201);
	}

	@Test
	void adjustmentNeedsASecondOperator() {
		String second = newClient("OPERATOR");
		String body = """
				{"accountId":"%s","direction":"CREDIT","amount":"250","reason":"Goodwill"}""".formatted(wallet);
		assertThat(post(alice, "/v1/adjustments", body).status()).isEqualTo(403);
		String id = post(OPERATOR, "/v1/adjustments", body).text("adjustmentId");
		String path = "/v1/adjustments/" + id;

		assertThat(get(second, "/v1/adjustments").body().toString()).contains(id);
		assertThat(balance(alice, wallet)).isEqualTo(10_000);
		assertThat(post(OPERATOR, path + "/approve", "").text("detail")).isEqualTo("A different operator must decide");
		assertThat(post(second, path + "/approve", "").status()).isEqualTo(201);
		assertThat(balance(alice, wallet)).isEqualTo(10_250);
		assertThat(post(second, path + "/approve", "").status()).isEqualTo(422);

		String rejected = "/v1/adjustments/" + post(OPERATOR, "/v1/adjustments", body).text("adjustmentId");
		assertThat(post(second, rejected + "/reject", "").text("status")).isEqualTo("REJECTED");
		assertThat(post(second, rejected + "/approve", "").status()).isEqualTo(422);
		assertThat(balance(alice, wallet)).isEqualTo(10_250);
	}

	@Test
	void databaseAlsoRequiresASecondOperator() {
		String id = post(OPERATOR, "/v1/adjustments", """
				{"accountId":"%s","direction":"CREDIT","amount":"250","reason":"Mine"}""".formatted(wallet))
			.text("adjustmentId");
		assertThatThrownBy(() -> appDb
			.sql("UPDATE adjustments SET status = 'POSTED', decided_by = requested_by WHERE id = ?::uuid")
			.param(id)
			.update()).hasStackTraceContaining("second_person_decides");
	}

	@Test
	void timeTravelSeparatesWhenItHappenedFromWhenWeKnew() throws Exception {
		Instant before = Instant.now();
		Thread.sleep(20);
		// Recorded now, but the money arrived in January 2025.
		assertThat(deposit("700", "2025-01-10T12:00:00Z").status()).isEqualTo(201);
		String path = "/v1/accounts/" + wallet + "/balance";

		assertThat(get(alice, path + "?as_of=2025-01-10T11:59:59Z").text("balance")).isEqualTo("0");
		assertThat(get(alice, path + "?as_of=2025-01-10T12:00:00Z").text("balance")).isEqualTo("700");
		assertThat(get(alice, path + "?as_of=2025-02-01T00:00:00Z&known_at=" + before).text("balance"))
			.as("what we believed before the late deposit was recorded")
			.isEqualTo("0");
		assertThat(get(alice, path + "?known_at=" + before).text("balance")).isEqualTo("10000");
		assertThat(get(alice, path).text("balance")).isEqualTo("10700");
		assertThat(get(shop, path + "?as_of=2025-02-01T00:00:00Z").status()).isEqualTo(404);
		assertThat(get(alice, path + "?as_of=yesterday").status()).isEqualTo(400);
	}

	@Test
	void closedPeriodRejectsNewEventsAndFutureDatesAreRefused() {
		LocalDate day = nextOpenDay();
		assertThat(deposit("5", day + "T10:00:00Z").status()).isEqualTo(201);
		assertThat(closePeriod(day).status()).isEqualTo(201);
		assertThat(deposit("5", day + "T23:59:59Z").text("detail")).isEqualTo("Accounting period is closed");
		assertThat(deposit("5", day.plusDays(1) + "T00:00:00Z").status()).isEqualTo(201);
		assertThat(closePeriod(day).status()).isEqualTo(422);
		assertThat(closePeriod(LocalDate.now(ZoneOffset.UTC)).status()).as("today is not finished").isEqualTo(422);
		assertThat(deposit("5", Instant.now().plusSeconds(3600).toString()).text("detail"))
			.isEqualTo("Effective time is in the future");
	}

	@Test
	void closingWaitsForDepositsInProgress() throws Exception {
		LocalDate day = nextOpenDay();
		var responses = simultaneously(200, i -> i == 100
				? post(i, OPERATOR, UUID.randomUUID().toString(), "/v1/periods", "{\"closedThrough\":\"" + day + "\"}")
				: post(i, OPERATOR, UUID.randomUUID().toString(), "/v1/deposits",
						"{\"accountId\":\"%s\",\"amount\":\"1\",\"effectiveAt\":\"%sT12:00:00Z\"}".formatted(wallet, day)));
		assertThat(responses.get(100).status()).isEqualTo(201);
		assertThat(responses).allMatch(r -> r.status() == 201 || r.status() == 422);
		// The integrity check after this test fails if any deposit slipped in behind the close.
	}
}
