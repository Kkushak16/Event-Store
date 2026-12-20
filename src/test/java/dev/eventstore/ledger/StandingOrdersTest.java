package dev.eventstore.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class StandingOrdersTest extends IntegrationTest {
	String alice;
	String bob;
	String from;
	String to;

	@BeforeEach
	void wallets() {
		alice = newClient("CLIENT");
		bob = newClient("CLIENT");
		from = fundedWallet(alice, 1_000);
		to = openAccount(bob, "WALLET", "INR");
	}

	private Response order(String amount, String rest) {
		return post(alice, "/v1/standing-orders", transfer(from, to, amount).replace("}", "," + rest + "}"));
	}

	private JsonNode only() {
		JsonNode orders = get(alice, "/v1/standing-orders").body();
		assertThat(orders).hasSize(1);
		return orders.get(0);
	}

	/** Makes the next payment due, as if time had passed. */
	private void makeDue(String id) {
		OWNER_DB.sql("UPDATE standing_orders SET next_run_at = now() WHERE id = ?::uuid AND status = 'ACTIVE'").param(id).update();
	}

	@Test
	void paysOnceForEachDateOnTwoServers() throws Exception {
		port(1); // two servers compete for every payment
		String id = order("100", "\"every\":\"MONTH\",\"maxRuns\":3").text("standingOrderId");
		for (int run = 1; run <= 3; run++) {
			int n = run;
			waitUntil(() -> only().get("runs").asInt() == n);
			assertThat(balance(bob, to)).isEqualTo(100 * n);
			makeDue(id);
		}
		Thread.sleep(2_000);
		assertThat(only().get("status").asString()).isEqualTo("DONE");
		assertThat(balance(bob, to)).isEqualTo(300);
	}

	@Test
	void skipsADateWithoutEnoughMoneyAndGoesOn() throws Exception {
		String id = order("1500", "\"every\":\"DAY\"").text("standingOrderId");
		waitUntil(() -> only().get("runs").asInt() == 1);
		assertThat(only().get("lastError").asString()).isEqualTo("Insufficient funds");
		assertThat(balance(alice, from)).isEqualTo(1_000);
		post(OPERATOR, "/v1/deposits", "{\"accountId\":\"%s\",\"amount\":\"600\"}".formatted(from));
		makeDue(id);
		waitUntil(() -> only().get("runs").asInt() == 2);
		assertThat(only().get("lastError").isNull()).isTrue();
		assertThat(balance(bob, to)).isEqualTo(1_500);
	}

	@Test
	void cancelledOrderPaysNothing() throws Exception {
		String id = order("100", "\"every\":\"DAY\",\"firstRunAt\":\"2099-01-01T00:00:00Z\"").text("standingOrderId");
		assertThat(delete(bob, "/v1/standing-orders/" + id).status()).isEqualTo(404);
		assertThat(delete(alice, "/v1/standing-orders/" + id).text("status")).isEqualTo("CANCELLED");
		makeDue(id);
		Thread.sleep(1_500);
		assertThat(balance(bob, to)).isZero();
	}

	@Test
	void ordersFollowTheRulesOfTransfers() {
		String stranger = newClient("CLIENT");
		assertThat(post(stranger, "/v1/standing-orders", transfer(from, to, "1").replace("}", ",\"every\":\"DAY\"}")).status())
			.isEqualTo(404);
		assertThat(order("0", "\"every\":\"DAY\"").status()).isEqualTo(400);
		assertThat(order("1", "\"every\":\"YEAR\"").status()).isEqualTo(400);
		assertThat(order("1", "\"every\":\"MINUTE\"").status()).isEqualTo(422);
		assertThat(order("1", "\"every\":\"MINUTE\",\"maxRuns\":61").status()).isEqualTo(422);
		assertThat(order("1", "\"every\":\"DAY\",\"firstRunAt\":\"2020-01-01T00:00:00Z\"").status()).isEqualTo(422);
		assertThat(delete(alice, "/v1/standing-orders/" + UUID.randomUUID()).status()).isEqualTo(404);
	}

	@Test
	void revokedClientPaysNothing() throws Exception {
		String id = order("100", "\"every\":\"DAY\",\"firstRunAt\":\"2099-01-01T00:00:00Z\"").text("standingOrderId");
		post(OPERATOR, "/v1/clients/" + get(alice, "/v1/me").text("id") + "/revoke", "{}");
		assertThat(OWNER_DB.sql("SELECT status FROM standing_orders WHERE id = ?::uuid").param(id).query(String.class).single())
			.isEqualTo("CANCELLED");
	}
}
