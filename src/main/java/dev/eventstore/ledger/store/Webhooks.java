package dev.eventstore.ledger.store;

import static dev.eventstore.ledger.store.Journal.notFound;
import static dev.eventstore.ledger.store.Journal.rejected;

import java.net.URI;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/**
 * Tells clients about events on their accounts. Journal adds a delivery in the same transaction as the
 * event. A delivery can arrive twice, after a timeout for example, so receivers must check its ID.
 */
@Service
@Transactional
public class Webhooks {
	private static final int MAX_PER_CLIENT = 3;
	private static final int MAX_ATTEMPTS = 8;

	private final JdbcClient db;
	private final Journal journal;
	private final JsonMapper json;
	private final SealKey key;
	private final WebhookAddress address;

	Webhooks(JdbcClient db, Journal journal, JsonMapper json, SealKey key, WebhookAddress address) {
		this.db = db;
		this.journal = journal;
		this.json = json;
		this.key = key;
		this.address = address;
	}

	public record WebhookView(UUID webhookId, String url, OffsetDateTime createdAt) {
	}

	public record DeliveryView(UUID deliveryId, long eventSeq, String type, String status, int attempts,
			String lastError, OffsetDateTime nextAttemptAt, OffsetDateTime deliveredAt) {
	}

	/** One message, ready to send. */
	public record Delivery(UUID id, URI url, String body) {
	}

	private record Due(UUID id, String url, long seq, String type, OffsetDateTime effectiveAt, String payload) {
	}

	public String create(Client caller, String idempotencyKey, String url) {
		return journal.once(caller, idempotencyKey, List.of("createWebhook", url), () -> {
			address.check(url);
			// One at a time per client, so that the limit holds.
			db.sql("SELECT id FROM api_clients WHERE id = ? FOR NO KEY UPDATE").param(caller.id()).query(UUID.class).single();
			if (list(caller).size() >= MAX_PER_CLIENT) {
				throw rejected("A client can have " + MAX_PER_CLIENT + " webhooks");
			}
			return db.sql("INSERT INTO webhooks (client_id, url) VALUES (?, ?) RETURNING id AS webhook_id, url, created_at")
				.params(caller.id(), url)
				.query(WebhookView.class)
				.single();
		});
	}

	@Transactional(readOnly = true)
	public List<WebhookView> list(Client caller) {
		return db.sql("""
				SELECT id AS webhook_id, url, created_at FROM webhooks
				WHERE client_id = ? AND deleted_at IS NULL ORDER BY created_at""")
			.param(caller.id())
			.query(WebhookView.class)
			.list();
	}

	public void delete(Client caller, UUID id) {
		requireOwn(caller, id);
		db.sql("UPDATE webhooks SET deleted_at = now() WHERE id = ?").param(id).update();
		db.sql("UPDATE webhook_deliveries SET status = 'FAILED', last_error = 'Webhook deleted' WHERE webhook_id = ? AND status = 'PENDING'")
			.param(id)
			.update();
	}

	@Transactional(readOnly = true)
	public List<DeliveryView> deliveries(Client caller, UUID id) {
		requireOwn(caller, id);
		return db.sql("""
				SELECT d.id AS delivery_id, d.event_seq, e.type, d.status, d.attempts, d.last_error,
				       CASE d.status WHEN 'PENDING' THEN d.next_attempt_at END AS next_attempt_at, d.delivered_at
				FROM webhook_deliveries d JOIN events e ON e.seq = d.event_seq
				WHERE d.webhook_id = ? ORDER BY d.event_seq DESC LIMIT 50""").param(id).query(DeliveryView.class).list();
	}

	/** Sends a failed or delivered message again, with the same ID. */
	public void redeliver(Client caller, UUID id, UUID deliveryId) {
		requireOwn(caller, id);
		int found = db.sql("""
				UPDATE webhook_deliveries SET status = 'PENDING', attempts = 0, next_attempt_at = now()
				WHERE id = ? AND webhook_id = ?""").params(deliveryId, id).update();
		if (found == 0) {
			throw notFound("Delivery");
		}
	}

	private void requireOwn(Client caller, UUID id) {
		if (list(caller).stream().noneMatch(w -> w.webhookId().equals(id))) {
			throw notFound("Webhook");
		}
	}

	/**
	 * Takes due messages for one minute, so nothing is locked while they are sent. If this server dies,
	 * another one takes them after that minute.
	 */
	// shortcut: a few per webhook, so one slow receiver cannot delay others, but twenty could. Use a worker per webhook then.
	public List<Delivery> take(int count) {
		return db.sql("""
				UPDATE webhook_deliveries d SET attempts = attempts + 1, next_attempt_at = now() + interval '1 minute'
				FROM (SELECT next.id, w.url FROM webhooks w CROSS JOIN LATERAL (
				          SELECT id FROM webhook_deliveries
				          WHERE webhook_id = w.id AND status = 'PENDING' AND next_attempt_at <= now()
				          ORDER BY next_attempt_at LIMIT 5 FOR UPDATE SKIP LOCKED) next
				      WHERE w.deleted_at IS NULL LIMIT ?) due, events e
				WHERE d.id = due.id AND e.seq = d.event_seq
				RETURNING d.id, due.url, e.seq, e.type, e.effective_at, e.payload::text AS payload""")
			.param(count)
			.query(Due.class)
			.list()
			.stream()
			.map(d -> new Delivery(d.id(), URI.create(d.url()),
					json.writeValueAsString(Map.of("id", d.id(), "seq", d.seq(), "type", d.type(), "effectiveAt",
							d.effectiveAt(), "data", json.readTree(d.payload())))))
			.toList();
	}

	/** A null error means success. Waits 10 s, 20 s, 40 s and so on between attempts. */
	public void finish(UUID id, String error) {
		db.sql("""
				UPDATE webhook_deliveries SET last_error = :error,
				    status = CASE WHEN :error::text IS NULL THEN 'DELIVERED' WHEN attempts >= :max THEN 'FAILED' ELSE 'PENDING' END,
				    delivered_at = CASE WHEN :error::text IS NULL THEN now() END,
				    next_attempt_at = now() + interval '5 seconds' * power(2, attempts)
				WHERE id = :id AND status = 'PENDING'""")
			.param("error", error)
			.param("max", MAX_ATTEMPTS)
			.param("id", id)
			.update();
	}

	/** Signed with the seal key, so receivers need only the public key and no shared secret is stored. */
	public String sign(String timestamp, String body) {
		return key.sign(String.join("\n", "event-store-webhook-v1", timestamp, body));
	}
}
