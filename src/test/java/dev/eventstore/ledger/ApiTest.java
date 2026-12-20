package dev.eventstore.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ApiTest extends IntegrationTest {

	@Test
	void merchantPaymentTakesAFee() {
		String alice = newClient("CLIENT");
		String shop = newClient("CLIENT");
		String wallet = fundedWallet(alice, 50_000);
		String merchant = openAccount(shop, "MERCHANT", "INR");

		Response paid = post(alice, "/v1/transfers", transfer(wallet, merchant, "10000"));

		assertThat(paid.status()).isEqualTo(201);
		assertThat(paid.text("fee")).isEqualTo("200");
		assertThat(balance(alice, wallet)).isEqualTo(40_000);
		assertThat(balance(shop, merchant)).isEqualTo(9_800);
	}

	@Test
	void keyCannotBeReusedForADifferentRequest() {
		String alice = newClient("CLIENT");
		String wallet = fundedWallet(alice, 1_000);
		String other = openAccount(alice, "WALLET", "INR");

		assertThat(post(0, alice, "k", "/v1/transfers", transfer(wallet, other, "1")).status()).isEqualTo(201);
		assertThat(post(0, alice, "k", "/v1/transfers", transfer(wallet, other, "2")).status()).isEqualTo(422);
		// Keys belong to one client, so another client can use the same one.
		assertThat(post(0, newClient("CLIENT"), "k", "/v1/accounts", "{\"kind\":\"WALLET\",\"currency\":\"INR\"}")
			.status()).isEqualTo(201);
	}

	@Test
	void rejectedRequestCanBeRetriedWithTheSameKey() {
		String alice = newClient("CLIENT");
		String wallet = openAccount(alice, "WALLET", "INR");
		String other = openAccount(alice, "WALLET", "INR");
		String body = transfer(wallet, other, "500");

		assertThat(post(0, alice, "retry", "/v1/transfers", body).status()).isEqualTo(422);
		post(OPERATOR, "/v1/deposits", "{\"accountId\":\"%s\",\"amount\":\"500\"}".formatted(wallet));
		assertThat(post(0, alice, "retry", "/v1/transfers", body).status()).isEqualTo(201);
	}

	@Test
	void clientsCannotSeeOrSpendEachOthersMoney() {
		String alice = newClient("CLIENT");
		String mallory = newClient("CLIENT");
		String wallet = fundedWallet(alice, 1_000);
		String stash = openAccount(mallory, "WALLET", "INR");

		assertThat(get(mallory, "/v1/accounts/" + wallet + "/balance").status()).isEqualTo(404);
		assertThat(get(mallory, "/v1/accounts/" + wallet + "/entries").status()).isEqualTo(404);
		assertThat(post(mallory, "/v1/transfers", transfer(wallet, stash, "1")).status()).isEqualTo(404);
		assertThat(balance(alice, wallet)).isEqualTo(1_000);
	}

	@Test
	void rolesAreEnforced() {
		String alice = newClient("CLIENT");
		String auditor = newClient("AUDITOR");
		String wallet = openAccount(alice, "WALLET", "INR");
		String deposit = "{\"accountId\":\"%s\",\"amount\":\"1\"}".formatted(wallet);

		assertThat(get(null, "/v1/integrity").status()).isEqualTo(401);
		assertThat(get("wrong", "/v1/integrity").status()).isEqualTo(401);
		assertThat(get(alice, "/v1/integrity").status()).isEqualTo(403);
		assertThat(get(auditor, "/v1/integrity").status()).isEqualTo(200);
		assertThat(post(alice, "/v1/deposits", deposit).status()).isEqualTo(403);
		assertThat(post(auditor, "/v1/deposits", deposit).status()).isEqualTo(403);
		assertThat(post(alice, "/v1/clients", "{\"name\":\"x\",\"role\":\"OPERATOR\"}").status()).isEqualTo(403);
	}

	@ParameterizedTest
	@ValueSource(strings = { "0", "-5", "1.5", "1e3", "", "abc", "999999999999999" })
	void invalidAmountsAreRejected(String amount) {
		String alice = newClient("CLIENT");
		String wallet = fundedWallet(alice, 1_000);
		String other = openAccount(alice, "WALLET", "INR");
		assertThat(post(alice, "/v1/transfers", transfer(wallet, other, amount)).status()).isEqualTo(400);
	}

	@Test
	void otherInvalidRequestsAreRejected() {
		String alice = newClient("CLIENT");
		String rupees = fundedWallet(alice, 1_000);
		String dollars = openAccount(alice, "WALLET", "USD");

		assertThat(post(0, alice, null, "/v1/transfers", transfer(rupees, dollars, "1")).status()).isEqualTo(400);
		assertThat(post(alice, "/v1/transfers", transfer(rupees, rupees, "1")).status()).isEqualTo(400);
		assertThat(post(alice, "/v1/transfers", transfer(rupees, dollars, "1")).status()).isEqualTo(422);
		assertThat(post(alice, "/v1/transfers", transfer(rupees, UUID.randomUUID().toString(), "1")).status())
			.isEqualTo(404);
		assertThat(post(alice, "/v1/accounts", "{\"kind\":\"FEE_REVENUE\",\"currency\":\"INR\"}").status())
			.isEqualTo(400);
		assertThat(post(alice, "/v1/accounts", "{\"kind\":\"WALLET\",\"currency\":\"XXX\"}").status()).isEqualTo(400);
		assertThat(post(alice, "/v1/transfers", "{}").status()).isEqualTo(400);
	}

	@Test
	void statementIsPagedNewestFirst() {
		String alice = newClient("CLIENT");
		String wallet = fundedWallet(alice, 1_000);
		String other = openAccount(alice, "WALLET", "INR");
		for (int i = 1; i <= 50; i++) {
			post(alice, "/v1/transfers", transfer(wallet, other, Integer.toString(i % 10 + 1)));
		}
		Response first = get(alice, "/v1/accounts/" + wallet + "/entries");
		Response second = get(alice,
				"/v1/accounts/" + wallet + "/entries?before=" + first.body().get("nextBefore").asLong());

		assertThat(first.body().get("entries").size()).isEqualTo(50);
		assertThat(second.body().get("entries").size()).isEqualTo(1);
		assertThat(second.body().get("entries").get(0).get("type").asString()).isEqualTo("FundsDeposited");
		assertThat(second.body().get("nextBefore").isNull()).isTrue();
	}

	@Test
	void unclearRequestsAreRefused() {
		String alice = newClient("CLIENT");
		String shop = newClient("CLIENT");
		String from = fundedWallet(alice, 1_000);
		String to = openAccount(shop, "MERCHANT", "INR");
		String hold = post(alice, "/v1/holds", transfer(from, to, "1000")).text("holdId");
		// A typing mistake must not capture everything.
		assertThat(post(shop, "/v1/holds/" + hold + "/capture", "{\"amuont\":\"10\"}").status()).isEqualTo(400);
		assertThat(balance(shop, to)).isZero();

		String order = transfer(from, to, "1").replace("}", ",\"every\":\"DAY\",%s}");
		for (String rest : new String[] { "\"maxRun\":1", "\"maxRuns\":1.5", "\"maxRuns\":\"\"", "\"amount\":\"500\"",
				"\"firstRunAt\":\"+294277-01-01T00:00:00Z\"" }) {
			assertThat(post(alice, "/v1/standing-orders", order.formatted(rest)).status()).as(rest).isEqualTo(400);
		}
		assertThat(post(OPERATOR, "/v1/clients", "{\"name\":\"a\",\"role\":0}").status()).isEqualTo(400);
		assertThat(post(OPERATOR, "/v1/clients", "{\"name\":\"a\\u0000b\",\"role\":\"CLIENT\"}").status()).isEqualTo(400);
		assertThat(get(alice, "/v1/accounts/" + from + "/balance?as_of=%2B294277-01-01T00:00:00Z").status()).isEqualTo(400);
		assertThat(get(alice, "/v1/accounts/" + from + "/explain?known_at=%2B294277-01-01T00:00:00Z").status()).isEqualTo(400);
	}
}
