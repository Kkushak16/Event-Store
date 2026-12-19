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
		return db.sql("SELECT id, role FROM api_clients WHERE key_hash = ? AND revoked_at IS NULL")
			.param(Hash.sha256(key))
			.query(Client.class)
			.optional();
	}

	/** The old key stops working at once. */
	public NewClient rotateKey(Client caller) {
		String key = newKey();
		byte[] current = db.sql("SELECT key_hash FROM api_clients WHERE id = ?")
			.param(caller.id())
			.query((rs, n) -> rs.getBytes(1))
			.single();
		if (Arrays.equals(current, operatorKeyHash)) {
			throw rejected("This key comes from LEDGER_OPERATOR_KEY. Change it there.");
		}
		db.sql("UPDATE api_clients SET key_hash = ? WHERE id = ?").params(Hash.sha256(key), caller.id()).update();
		return new NewClient(caller.id(), key);
	}

	/** Permanent. The client's accounts and history stay. */
	public ClientView revoke(Client caller, UUID id) {
		if (caller.id().equals(id)) {
			throw rejected("You cannot revoke your own key");
		}
		db.sql("UPDATE api_clients SET revoked_at = coalesce(revoked_at, now()) WHERE id = ?").param(id).update();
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
