package dev.eventstore.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** Endpoints that exist for the website: demo accounts, attacks, lists, reports and API keys. */
class WebsiteTest extends IntegrationTest {

	private JsonNode session() {
		Response r = post(null, "/demo/sessions", "{}");
		assertThat(r.status()).isEqualTo(201);
		return r.body();
	}

	@Test
	void visitorCanPayAndCorrectWithTheDemoAccounts() {
		JsonNode s = session();
		String key = s.get("customer").get("apiKey").asString();
		String wallet = s.get("customer").get("accountId").asString();
		String shop = s.get("shop").get("accountId").asString();
		String payment = post(key, "/v1/transfers", transfer(wallet, shop, "10000")).text("transactionId");
		assertThat(balance(key, wallet)).isEqualTo(90_000);

		Response details = get(key, "/v1/transactions/" + payment);
		assertThat(details.body().get("entries")).hasSize(3);
		assertThat(get(newClient("CLIENT"), "/v1/transactions/" + payment).status()).isEqualTo(404);

		assertThat(s.get("operatorKeys")).hasSize(2);
		assertThat(get(s.get("auditorKey").asString(), "/v1/me").text("role")).isEqualTo("AUDITOR");
		assertThat(get(key, "/v1/accounts").body()).hasSize(1);
		assertThat(get(OPERATOR, "/v1/accounts").body().size()).isGreaterThan(1);
	}

	@Test
	void everyAttackIsStoppedOrReportedAndLeavesNothingBehind() throws Exception {
		JsonNode s = session();
		String key = s.get("customer").get("apiKey").asString();
		String wallet = s.get("customer").get("accountId").asString();
		String payment = post(key, "/v1/transfers",
				transfer(wallet, s.get("friend").get("accountId").asString(), "5000")).text("transactionId");
		waitUntil(() -> get(key, "/v1/transactions/" + payment + "/receipt").status() == 200);
		Map<String, String> found = new HashMap<>();
		for (String attack : new String[] { "EDIT_AS_APP", "EDIT_ENTRY", "FORGE_EVERYTHING", "DELETE_SEALS" }) {
			Response r = attack(key, payment, attack);
			assertThat(r.status()).as(r.body().toString()).isEqualTo(200);
			found.put(attack, r.body().get("databaseError") + " " + r.body().get("problems"));
		}
		assertThat(found.get("EDIT_AS_APP")).contains("permission denied");
		assertThat(found.get("EDIT_ENTRY")).contains("does not balance").contains("should have entries");
		assertThat(found.get("FORGE_EVERYTHING")).contains("was changed after it was sealed").doesNotContain("should have");
		assertThat(found.get("DELETE_SEALS")).contains("is not the one that was published");
		assertThat(balance(key, wallet)).isEqualTo(95_000);

		assertThat(attack(newClient("CLIENT"), payment, "EDIT_ENTRY").status()).isEqualTo(404);
		// Staff can read every payment, but must not be able to lock other people's accounts.
		assertThat(attack(s.get("auditorKey").asString(), payment, "FORGE_EVERYTHING").status()).isEqualTo(403);
	}

	private Response attack(String key, String payment, String attack) {
		return post(key, "/v1/demo/attacks", "{\"transactionId\":\"" + payment + "\",\"attack\":\"" + attack + "\"}");
	}

	@Test
	void rotatedAndRevokedKeysStopWorking() {
		Response created = post(OPERATOR, "/v1/clients", "{\"name\":\"key test\",\"role\":\"CLIENT\"}");
		String first = created.text("apiKey");
		Response rotated = post(first, "/v1/me/rotate-key", "{}");
		String second = rotated.text("apiKey");
		assertThat(rotated.text("id")).isEqualTo(created.text("id"));
		assertThat(get(first, "/v1/me").status()).isEqualTo(401);
		assertThat(get(second, "/v1/me").status()).isEqualTo(200);

		String path = "/v1/clients/" + created.text("id") + "/revoke";
		assertThat(post(second, path, "{}").status()).isEqualTo(403);
		assertThat(post(OPERATOR, path, "{}").body().hasNonNull("revokedAt")).isTrue();
		assertThat(get(second, "/v1/me").status()).isEqualTo(401);
		assertThat(post(OPERATOR, "/v1/clients/" + UUID.randomUUID() + "/revoke", "{}").status()).isEqualTo(404);

		// The operator key from the settings would come back at the next start.
		assertThat(post(OPERATOR, "/v1/me/rotate-key", "{}").status()).isEqualTo(422);
		assertThat(post(OPERATOR, "/v1/clients/" + get(OPERATOR, "/v1/me").text("id") + "/revoke", "{}").status()).isEqualTo(422);
		assertThat(post(newClient("OPERATOR"), "/v1/clients/" + get(OPERATOR, "/v1/me").text("id") + "/revoke", "{}").status()).isEqualTo(422);
		assertThat(get(second, "/v1/clients").status()).isEqualTo(401);
		assertThat(get(OPERATOR, "/v1/clients").body().toString()).contains("key test").doesNotContain("esk_");
	}

	@Test
	void trialBalanceHasEqualSidesInEveryCurrency() {
		String alice = newClient("CLIENT");
		fundedWallet(alice, 12_345);
		var totals = new HashMap<String, Long>();
		for (JsonNode line : get(OPERATOR, "/v1/reports/trial-balance").body()) {
			totals.merge(line.get("currency").asString(),
					Long.parseLong(line.get("debits").asString()) - Long.parseLong(line.get("credits").asString()), Long::sum);
		}
		assertThat(totals).isNotEmpty();
		assertThat(totals.values()).containsOnly(0L);
		assertThat(get(alice, "/v1/reports/trial-balance").status()).isEqualTo(403);
	}

	@Test
	void statementDownloadUsesWholeUnits() throws Exception {
		String alice = newClient("CLIENT");
		String wallet = fundedWallet(alice, 12_345);
		post(alice, "/v1/transfers", transfer(wallet, openAccount(alice, "WALLET", "INR"), "5"));
		var lines = getText(alice, "/v1/accounts/" + wallet + "/statement.csv").lines().toList();
		assertThat(lines).hasSize(3);
		assertThat(lines.get(0)).startsWith("effective_at,");
		assertThat(lines.get(1)).contains("TransferPosted").endsWith("INR,-0.05");
		assertThat(lines.get(2)).contains("FundsDeposited").endsWith("INR,123.45");
		assertThat(get(newClient("CLIENT"), "/v1/accounts/" + wallet + "/holds").status()).isEqualTo(404);
	}

	@Test
	void pageAndPublicSealsNeedNoKey() throws Exception {
		waitUntil(() -> get(null, "/public/seals/latest").status() == 200);
		Response latest = get(null, "/public/seals/latest");
		Response same = get(null, "/public/seals/" + latest.body().get("number").asLong());
		assertThat(same.body()).isEqualTo(latest.body());
		assertThat(get(null, "/public/seals/999999999").status()).isEqualTo(404);
		assertThat(getText("none", "/public/key")).startsWith("-----BEGIN PUBLIC KEY-----");
		assertThat(getText("none", "/v3/api-docs")).contains("/v1/transfers").doesNotContain("\"caller\"");
	}

	@Test
	void veryLargeRequestIsRefused() {
		assertThat(post(OPERATOR, "/v1/clients", "{\"name\":\"" + "x".repeat(70_000) + "\"}").status()).isEqualTo(413);
	}

	@Test
	void onlyOneOfManyKeyReplacementsWins() throws Exception {
		Response created = post(OPERATOR, "/v1/clients", "{\"name\":\"key test\",\"role\":\"CLIENT\"}");
		String key = created.text("apiKey");
		var won = simultaneously(10, i -> post(i, key, null, "/v1/me/rotate-key", "{}")).stream()
			.filter(r -> r.status() == 200)
			.toList();
		assertThat(won).hasSize(1);
		assertThat(get(won.getFirst().text("apiKey"), "/v1/me").status()).isEqualTo(200);

		String reset = "/v1/clients/" + created.text("id") + "/reset-key";
		assertThat(post(won.getFirst().text("apiKey"), reset, "{}").status()).isEqualTo(403);
		String next = post(OPERATOR, reset, "{}").text("apiKey");
		assertThat(get(won.getFirst().text("apiKey"), "/v1/me").status()).isEqualTo(401);
		assertThat(get(next, "/v1/me").status()).isEqualTo(200);
		String auditor = get(newClient("AUDITOR"), "/v1/me").text("id");
		assertThat(post(OPERATOR, "/v1/clients/" + auditor + "/reset-key", "{}").status()).isEqualTo(422);
	}

	@Test
	void encodedPathStillNeedsAKey() {
		assertThat(get(null, "/%761/accounts").status()).isEqualTo(401);
		assertThat(get(null, "/v1/accounts").status()).isEqualTo(401);
	}
}
