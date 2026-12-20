package dev.eventstore.ledger.store;

import static dev.eventstore.ledger.store.Journal.notFound;
import static dev.eventstore.ledger.store.Journal.rejected;

import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.Assert;

@Repository
public class Clients {
	private final JdbcClient db;
	private final SecureRandom random = new SecureRandom();
	private final byte[] operatorKeyHash;

	Clients(JdbcClient db, @Value("${ledger.operator-key}") String operatorKey) {
		Assert.isTrue(operatorKey.length() >= 16, "LEDGER_OPERATOR_KEY must have at least 16 characters");
		this.db = db;
		operatorKeyHash = Hash.sha256(operatorKey);
		db.sql("""
				INSERT INTO api_clients (name, role, key_hash) VALUES ('bootstrap', 'OPERATOR', ?)
				ON CONFLICT DO NOTHING""").param(operatorKeyHash).update();
	}

	public record NewClient(UUID id, String apiKey) {
	}

	public record ClientView(UUID id, String name, Client.Role role, OffsetDateTime createdAt, OffsetDateTime revokedAt) {
	}

	/** The key is returned once. Only its hash is stored. */
	public NewClient create(String name, Client.Role role) {
		String key = newKey();
		UUID id = db.sql("INSERT INTO api_clients (name, role, key_hash) VALUES (?, ?, ?) RETURNING id")
			.params(name, role.name(), Hash.sha256(key))
			.query(UUID.class)
			.single();
		return new NewClient(id, key);
	}

	public Optional<Client> authenticate(String key) {
		return authenticateHash(Hash.sha256(key));
	}

	private Optional<Client> authenticateHash(byte[] hash) {
		return db.sql("SELECT id, role FROM api_clients WHERE key_hash = ? AND revoked_at IS NULL")
			.param(hash)
			.query(Client.class)
			.optional();
	}

	/** The old key stops working at once. It is the one that the caller sent, so of two requests only one wins. */
	public NewClient rotateKey(Client caller, String currentKey) {
		byte[] current = Hash.sha256(currentKey);
		if (Arrays.equals(current, operatorKeyHash)) {
			throw rejected("This key comes from LEDGER_OPERATOR_KEY. Change it there, restart, then revoke this client.");
		}
		return replaceKey(caller.id(), current);
	}

	/** For a client that lost its key. Not for staff: an operator could then act as a second one. */
	public NewClient resetKey(UUID id) {
		if (view(id).role() != Client.Role.CLIENT) {
			throw rejected("Only the key of a customer can be reset");
		}
		byte[] current = db.sql("SELECT key_hash FROM api_clients WHERE id = ? AND revoked_at IS NULL")
			.param(id)
			.query((rs, n) -> rs.getBytes(1))
			.optional()
			.orElseThrow(() -> rejected("This client is revoked"));
		return replaceKey(id, current);
	}

	private NewClient replaceKey(UUID id, byte[] current) {
		String key = newKey();
		int replaced = db.sql("UPDATE api_clients SET key_hash = ? WHERE id = ? AND key_hash = ?")
			.params(Hash.sha256(key), id, current)
			.update();
		if (replaced == 0) {
			throw rejected("Another request has just replaced this key");
		}
		return new NewClient(id, key);
	}

	/** Permanent. The client's accounts and history stay, but nothing is paid or sent for it any more. */
	@Transactional
	public ClientView revoke(Client caller, UUID id) {
		if (caller.id().equals(id)) {
			throw rejected("You cannot revoke your own key");
		}
		if (authenticateHash(operatorKeyHash).filter(c -> c.id().equals(id)).isPresent()) {
			throw rejected("This key is LEDGER_OPERATOR_KEY. Change it there first.");
		}
		db.sql("UPDATE api_clients SET revoked_at = coalesce(revoked_at, now()) WHERE id = ?").param(id).update();
		db.sql("UPDATE standing_orders SET status = 'CANCELLED' WHERE client_id = ? AND status = 'ACTIVE'").param(id).update();
		db.sql("UPDATE webhooks SET deleted_at = now() WHERE client_id = ? AND deleted_at IS NULL").param(id).update();
		return view(id);
	}

	public ClientView view(UUID id) {
		return db.sql("SELECT id, name, role, created_at, revoked_at FROM api_clients WHERE id = ?")
			.param(id)
			.query(ClientView.class)
			.optional()
			.orElseThrow(() -> notFound("Client"));
	}

	public List<ClientView> newest() {
		return db.sql("SELECT id, name, role, created_at, revoked_at FROM api_clients ORDER BY created_at DESC LIMIT 100")
			.query(ClientView.class)
			.list();
	}

	private String newKey() {
		byte[] secret = new byte[32];
		random.nextBytes(secret);
		return "esk_" + HexFormat.of().formatHex(secret);
	}
}
