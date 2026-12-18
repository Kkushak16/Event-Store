package dev.eventstore.ledger.store;

import java.security.SecureRandom;
import java.util.HexFormat;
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

	Clients(JdbcClient db, @Value("${ledger.operator-key}") String operatorKey) {
		Assert.isTrue(operatorKey.length() >= 16, "LEDGER_OPERATOR_KEY must have at least 16 characters");
		this.db = db;
		db.sql("""
				INSERT INTO api_clients (name, role, key_hash) VALUES ('bootstrap', 'OPERATOR', ?)
				ON CONFLICT DO NOTHING""").param(Hash.sha256(operatorKey)).update();
	}

	public record NewClient(UUID id, String apiKey) {
	}

	/** The key is returned once. Only its hash is stored. */
	public NewClient create(String name, Client.Role role) {
		byte[] secret = new byte[32];
		random.nextBytes(secret);
		String key = "esk_" + HexFormat.of().formatHex(secret);
		UUID id = db.sql("INSERT INTO api_clients (name, role, key_hash) VALUES (?, ?, ?) RETURNING id")
			.params(name, role.name(), Hash.sha256(key))
			.query(UUID.class)
			.single();
		return new NewClient(id, key);
	}

	public Optional<Client> authenticate(String key) {
		return db.sql("SELECT id, role FROM api_clients WHERE key_hash = ?")
			.param(Hash.sha256(key))
			.query(Client.class)
			.optional();
	}
}
