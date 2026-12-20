package dev.eventstore.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class WebhooksTest extends IntegrationTest {
	record Message(JsonNode body, boolean signed) {
	}

	final List<Message> received = new CopyOnWriteArrayList<>();
	final AtomicInteger failures = new AtomicInteger();
	HttpServer receiver;
	String alice;
	String shop;
	String wallet;
	String merchant;
	String webhook;

	@BeforeEach
	void shopListens() throws Exception {
		receiver = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
		receiver.createContext("/", exchange -> {
			String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
			String signedText = "event-store-webhook-v1\n" + exchange.getRequestHeaders().getFirst("Ledger-Timestamp") + "\n" + body;
			received.add(new Message(new JsonMapper().readTree(body),
					signed(signedText, exchange.getRequestHeaders().getFirst("Ledger-Signature"))));
			exchange.sendResponseHeaders(failures.getAndDecrement() > 0 ? 500 : 204, -1);
			exchange.close();
		});
		receiver.start();
		alice = newClient("CLIENT");
		shop = newClient("CLIENT");
		wallet = fundedWallet(alice, 100_000);
		merchant = openAccount(shop, "MERCHANT", "INR");
		webhook = listen(shop).text("webhookId");
	}

	@AfterEach
	void stop() {
		receiver.stop(0);
	}

	private Response listen(String apiKey) {
		return post(apiKey, "/v1/webhooks", "{\"url\":\"http://localhost:" + receiver.getAddress().getPort() + "/\"}");
	}

	private static boolean signed(String text, String signature) {
		try {
			String pem = Files.readString(PUBLIC_KEY).replaceAll("-----[^-]+-----", "");
			var verifier = Signature.getInstance("Ed25519");
			verifier.initVerify(KeyFactory.getInstance("Ed25519")
				.generatePublic(new X509EncodedKeySpec(Base64.getMimeDecoder().decode(pem))));
			verifier.update(text.getBytes(StandardCharsets.UTF_8));
			return verifier.verify(Base64.getDecoder().decode(signature));
		}
		catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	private JsonNode deliveries() {
		return get(shop, "/v1/webhooks/" + webhook + "/deliveries").body();
	}

	@Test
	void paymentIsAnnouncedWithAValidSignature() throws Exception {
		String payment = post(alice, "/v1/transfers", transfer(wallet, merchant, "5000")).text("transactionId");
		waitUntil(() -> received.size() == 1);
		Message m = received.getFirst();
		assertThat(m.signed()).isTrue();
		assertThat(m.body().get("type").asString()).isEqualTo("TransferPosted");
		assertThat(m.body().get("data").get("transactionId").asString()).isEqualTo(payment);
		waitUntil(() -> deliveries().get(0).get("status").asString().equals("DELIVERED"));
	}

	@Test
	void refusedPaymentIsNotAnnounced() throws Exception {
		assertThat(post(alice, "/v1/transfers", transfer(wallet, merchant, "999999")).status()).isEqualTo(422);
		Thread.sleep(1500);
		assertThat(received).isEmpty();
		assertThat(deliveries()).isEmpty();
	}

	@Test
	void failedDeliveryIsSentAgainWithTheSameId() throws Exception {
		failures.set(1);
		post(alice, "/v1/transfers", transfer(wallet, merchant, "5000"));
		waitUntil(() -> !deliveries().isEmpty() && deliveries().get(0).hasNonNull("lastError"));
		JsonNode failed = deliveries().get(0);
		assertThat(failed.get("status").asString()).isEqualTo("PENDING");
		assertThat(failed.get("lastError").asString()).isEqualTo("HTTP 500");
		// Does not wait 10 seconds for the second attempt.
		assertThat(post(shop, "/v1/webhooks/" + webhook + "/deliveries/" + failed.get("deliveryId").asString() + "/retry", "{}")
			.status()).isEqualTo(202);
		waitUntil(() -> deliveries().get(0).get("status").asString().equals("DELIVERED"));
		assertThat(received).hasSize(2);
		assertThat(received.get(0).body().get("id")).isEqualTo(received.get(1).body().get("id"));
	}

	@Test
	void receiverOfAHoldIsToldWhenItIsReleased() throws Exception {
		String hold = post(alice, "/v1/holds", transfer(wallet, merchant, "300")).text("holdId");
		assertThat(post(shop, "/v1/holds/" + hold + "/void", "{}").status()).isEqualTo(201);
		waitUntil(() -> received.size() == 2);
		assertThat(received).extracting(m -> m.body().get("type").asString())
			.containsExactlyInAnyOrder("HoldPlaced", "HoldVoided");
	}

	@Test
	void webhooksArePrivateLimitedAndCanBeDeleted() throws Exception {
		assertThat(get(alice, "/v1/webhooks").body()).isEmpty();
		assertThat(get(alice, "/v1/webhooks/" + webhook + "/deliveries").status()).isEqualTo(404);
		assertThat(delete(alice, "/v1/webhooks/" + webhook).status()).isEqualTo(404);
		assertThat(post(shop, "/v1/webhooks/" + webhook + "/deliveries/" + UUID.randomUUID() + "/retry", "{}").status())
			.isEqualTo(404);
		for (String url : List.of("ftp://example.com/", "https:///x", "not a url", "https://user@example.com/")) {
			assertThat(post(shop, "/v1/webhooks", "{\"url\":\"" + url + "\"}").status()).as(url).isEqualTo(400);
		}

		var created = simultaneously(6, i -> post(i, shop, "hook-" + i, "/v1/webhooks", "{\"url\":\"https://example.com/\"}"));
		assertThat(created).filteredOn(r -> r.status() == 201).hasSize(2);
		assertThat(created).filteredOn(r -> r.status() == 422).hasSize(4);

		assertThat(delete(shop, "/v1/webhooks/" + webhook).status()).isEqualTo(204);
		post(alice, "/v1/transfers", transfer(wallet, merchant, "5000"));
		Thread.sleep(1000);
		assertThat(received).isEmpty();
	}

	@Test
	void revokedClientIsNotToldAnything() throws Exception {
		post(OPERATOR, "/v1/clients/" + get(shop, "/v1/me").text("id") + "/revoke", "{}");
		post(alice, "/v1/transfers", transfer(wallet, merchant, "5000"));
		Thread.sleep(1500);
		assertThat(received).isEmpty();
	}

	@Test
	void givesUpAfterEightAttempts() throws Exception {
		failures.set(100);
		post(alice, "/v1/transfers", transfer(wallet, merchant, "5000"));
		for (int attempt = 1; attempt <= 8; attempt++) {
			int n = attempt;
			waitUntil(() -> received.size() == n && deliveries().get(0).hasNonNull("lastError"));
			// As if the waiting time had passed.
			OWNER_DB.sql("UPDATE webhook_deliveries SET next_attempt_at = now(), last_error = NULL WHERE webhook_id = ?::uuid AND status = 'PENDING'")
				.param(webhook)
				.update();
		}
		waitUntil(() -> deliveries().get(0).get("status").asString().equals("FAILED"));
	}

	@Test
	void messageOfAStoppedServerIsSentByAnother() throws Exception {
		post(alice, "/v1/transfers", transfer(wallet, merchant, "5000"));
		waitUntil(() -> !deliveries().isEmpty() && deliveries().get(0).get("status").asString().equals("DELIVERED"));
		// A server took the message for a minute and then died. The minute is over.
		OWNER_DB.sql("UPDATE webhook_deliveries SET status = 'PENDING', next_attempt_at = now() WHERE webhook_id = ?::uuid")
			.param(webhook)
			.update();
		waitUntil(() -> received.size() == 2);
		assertThat(received.get(0).body().get("id")).isEqualTo(received.get(1).body().get("id"));
	}
}
