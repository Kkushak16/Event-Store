package dev.eventstore.ledger.worker;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import dev.eventstore.ledger.store.WebhookAddress;
import dev.eventstore.ledger.store.Webhooks;
import dev.eventstore.ledger.store.Webhooks.Delivery;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** Sends webhook messages. Runs on every server. */
@Component
class WebhookSender {
	private static final Logger log = LoggerFactory.getLogger(WebhookSender.class);
	private static final int BATCH = 20;

	private final Webhooks webhooks;
	private final WebhookAddress address;
	private final HttpClient http = HttpClient.newBuilder()
		.version(HttpClient.Version.HTTP_1_1)
		.followRedirects(HttpClient.Redirect.NEVER) // a redirect could lead into our own network
		.connectTimeout(Duration.ofSeconds(3))
		.build();

	WebhookSender(Webhooks webhooks, WebhookAddress address) {
		this.webhooks = webhooks;
		this.address = address;
	}

	@Scheduled(fixedDelay = 500)
	void run() {
		try {
			for (int size = BATCH; size == BATCH;) {
				var batch = webhooks.take(BATCH);
				size = batch.size();
				if (size > 0) {
					try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
						batch.forEach(d -> threads.submit(() -> deliver(d)));
					}
				}
			}
		}
		catch (RuntimeException e) {
			log.warn("Could not send webhooks, will try again: {}", e.getMessage());
		}
	}

	private void deliver(Delivery d) {
		try {
			webhooks.finish(d.id(), send(d));
		}
		catch (RuntimeException e) {
			log.warn("Could not save the result of webhook delivery {}: {}", d.id(), e.getMessage());
		}
	}

	/** Returns what went wrong, or null. */
	private String send(Delivery d) {
		try {
			address.check(d.url().toString());
			String timestamp = Instant.now().toString();
			var request = HttpRequest.newBuilder(d.url())
				.header("Content-Type", "application/json")
				.header("Ledger-Timestamp", timestamp)
				.header("Ledger-Signature", webhooks.sign(timestamp, d.body()))
				.POST(HttpRequest.BodyPublishers.ofString(d.body()))
				.build();
			var sending = http.sendAsync(request, HttpResponse.BodyHandlers.discarding());
			try {
				int status = sending.get(5, TimeUnit.SECONDS).statusCode();
				return status / 100 == 2 ? null : "HTTP " + status;
			}
			finally {
				sending.cancel(true); // also stops an answer that never ends
			}
		}
		catch (ResponseStatusException e) {
			return e.getReason();
		}
		catch (TimeoutException e) {
			return "No answer within 5 seconds";
		}
		catch (ExecutionException | InterruptedException | RuntimeException e) {
			return "Could not connect";
		}
	}
}
