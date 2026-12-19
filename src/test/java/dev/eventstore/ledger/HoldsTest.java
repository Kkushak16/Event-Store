package dev.eventstore.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class HoldsTest extends IntegrationTest {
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

	private Response place(String amount, long seconds) {
		return post(alice, "/v1/holds", """
				{"fromAccountId":"%s","toAccountId":"%s","amount":"%s","expiresInSeconds":%d}"""
			.formatted(wallet, merchant, amount, seconds));
	}

	private String placed(String amount) {
		return place(amount, 3600).text("holdId");
	}

	private void assertWallet(long balance, long held) {
		Response r = get(alice, "/v1/accounts/" + wallet + "/balance");
		assertThat(r.text("balance")).isEqualTo("" + balance);
		assertThat(r.text("held")).isEqualTo("" + held);
		assertThat(r.text("available")).isEqualTo("" + (balance - held));
	}

	@Test
	void holdReservesMoneyWithoutMovingIt() {
		placed("6000");
		assertWallet(10_000, 6_000);
		assertThat(post(alice, "/v1/transfers", transfer(wallet, merchant, "4001")).status()).isEqualTo(422);
		assertThat(place("4001", 60).status()).isEqualTo(422);
		assertThat(post(alice, "/v1/transfers", transfer(wallet, merchant, "4000")).status()).isEqualTo(201);
		assertWallet(6_000, 6_000);
	}

	@Test
	void partialCaptureReleasesTheRest() {
		String hold = placed("6000");
		Response r = post(shop, "/v1/holds/" + hold + "/capture", "{\"amount\":\"5000\"}");
		assertThat(r.status()).isEqualTo(201);
		assertThat(r.text("fee")).isEqualTo("100");
		assertWallet(5_000, 0);
		assertThat(balance(shop, merchant)).isEqualTo(4_900);
		assertThat(post(shop, "/v1/holds/" + hold + "/capture", "{}").status()).isEqualTo(422);
	}

	@Test
	void onlyTheReceiverCanCaptureAndThePayerCannotVoid() {
		String hold = placed("6000");
		String path = "/v1/holds/" + hold;
		assertThat(post(alice, path + "/capture", "{}").status()).isEqualTo(404);
		assertThat(post(alice, path + "/void", "").status()).isEqualTo(404);
		assertThat(get(newClient("CLIENT"), path).status()).isEqualTo(404);
		assertThat(get(alice, path).text("status")).isEqualTo("PLACED");
		assertThat(post(shop, path + "/capture", "{\"amount\":\"6001\"}").status()).isEqualTo(422);
		assertThat(post(shop, path + "/void", "").text("status")).isEqualTo("VOIDED");
		assertWallet(10_000, 0);
	}

	@Test
	void uncapturedHoldExpires() throws Exception {
		String path = "/v1/holds/" + place("6000", 1).text("holdId");
		for (int i = 0; i < 100 && !get(alice, path).text("status").equals("EXPIRED"); i++) {
			Thread.sleep(100);
		}
		assertThat(get(alice, path).text("status")).isEqualTo("EXPIRED");
		assertWallet(10_000, 0);
		assertThat(post(shop, path + "/capture", "{}").status()).isEqualTo(422);
	}

	@Test
	void onlyOneOfManyCapturesAndVoidsWins() throws Exception {
		String path = "/v1/holds/" + placed("6000");
		var responses = simultaneously(200, i -> post(i, shop, UUID.randomUUID().toString(),
				path + (i / 2 % 2 == 0 ? "/capture" : "/void"), i / 2 % 2 == 0 ? "{}" : ""));
		assertThat(responses).filteredOn(r -> r.status() == 201).hasSize(1);
		assertThat(responses).filteredOn(r -> r.status() == 422).hasSize(199);
		boolean captured = get(alice, path).text("status").equals("CAPTURED");
		assertWallet(captured ? 4_000 : 10_000, 0);
	}

	@Test
	void frozenAccountCannotSpendButKeepsItsPromises() {
		String hold = placed("6000");
		assertThat(setStatus(wallet, "FROZEN").status()).isEqualTo(201);
		assertThat(post(alice, "/v1/transfers", transfer(wallet, merchant, "1")).status()).isEqualTo(422);
		assertThat(place("1", 60).status()).isEqualTo(422);
		assertThat(post(shop, "/v1/holds/" + hold + "/capture", "{}").status()).isEqualTo(201);
		setStatus(wallet, "ACTIVE");
		assertThat(post(alice, "/v1/transfers", transfer(wallet, merchant, "1")).status()).isEqualTo(201);
	}

	@Test
	void accountClosesOnlyWhenEmptyAndThenStaysClosed() {
		assertThat(setStatus(wallet, "CLOSED").status()).isEqualTo(422);
		String hold = placed("6000");
		assertThat(setStatus(merchant, "CLOSED").status()).as("expects money from a hold").isEqualTo(422);
		post(shop, "/v1/holds/" + hold + "/void", "");
		assertThat(setStatus(merchant, "CLOSED").status()).isEqualTo(201);
		assertThat(post(alice, "/v1/transfers", transfer(wallet, merchant, "1")).status()).isEqualTo(422);
		assertThat(place("1", 60).status()).isEqualTo(422);
		assertThat(setStatus(merchant, "ACTIVE").status()).isEqualTo(422);
	}
}
