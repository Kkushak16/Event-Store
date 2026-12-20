package dev.eventstore.ledger.store;

import static dev.eventstore.ledger.store.Journal.rejected;
import static org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

import dev.eventstore.ledger.domain.AccountKind;
import dev.eventstore.ledger.domain.LedgerEvent.TransferPosted;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.PermissionDeniedDataAccessException;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/** For the play-money website only. Off unless LEDGER_DEMO=true. */
@Service
@ConditionalOnProperty("ledger.demo")
public class Demo {
	private final JdbcClient db;
	private final JsonMapper json;
	private final Clients clients;
	private final Ledger ledger;
	private final Seals seals;
	private final SealKey key;
	private final AnchorFile anchors;
	private final String url;
	private final String owner;
	private final String ownerPassword;
	private final String operatorKey;
	private final boolean staff;

	Demo(JdbcClient db, JsonMapper json, Clients clients, Ledger ledger, Seals seals, SealKey key, AnchorFile anchors,
			@Value("${spring.datasource.url}") String url, @Value("${spring.flyway.user}") String owner,
			@Value("${spring.flyway.password}") String ownerPassword, @Value("${ledger.operator-key}") String operatorKey,
			@Value("${ledger.demo-staff}") boolean staff) {
		this.db = db;
		this.json = json;
		this.clients = clients;
		this.ledger = ledger;
		this.seals = seals;
		this.key = key;
		this.anchors = anchors;
		this.url = url;
		this.owner = owner;
		this.ownerPassword = ownerPassword;
		this.operatorKey = operatorKey;
		this.staff = staff;
	}

	public record Person(String apiKey, String accountId) {
	}

	/** Two operators, because a manual correction needs two people. Empty on a public website. */
	public record Session(Person customer, Person friend, Person shop, String auditorKey, List<String> operatorKeys) {
	}

	public enum Attack {
		/** The app's own database user edits an event. */
		EDIT_AS_APP,
		/** The database owner edits one entry. */
		EDIT_ENTRY,
		/** The database owner changes the event, the entries and the balances, so that everything adds up. */
		FORGE_EVERYTHING,
		/** The database owner deletes the newest seals. */
		DELETE_SEALS
	}

	public record AttackReport(Attack attack, List<String> statements, String databaseError, List<String> problems) {
	}

	private record Target(long eventSeq, long batch, TransferPosted payment) {
	}

	@Transactional
	public Session open() {
		Client bank = clients.authenticate(operatorKey)
			.orElseThrow(() -> new ResponseStatusException(SERVICE_UNAVAILABLE, "The demo is closed"));
		return new Session(person(bank, "You", AccountKind.WALLET, 100_000), person(bank, "Friend", AccountKind.WALLET, 50_000),
				person(bank, "Shop", AccountKind.MERCHANT, 0), clients.create("Demo auditor", Client.Role.AUDITOR).apiKey(),
				staff ? List.of(clients.create("Demo operator 1", Client.Role.OPERATOR).apiKey(),
						clients.create("Demo operator 2", Client.Role.OPERATOR).apiKey()) : List.of());
	}

	private Person person(Client bank, String name, AccountKind kind, long amount) {
		var created = clients.create("Demo: " + name, Client.Role.CLIENT);
		String account = json.readTree(ledger.openAccount(new Client(created.id(), Client.Role.CLIENT), "open", kind, "INR"))
			.get("accountId")
			.asString();
		if (amount > 0) {
			ledger.deposit(bank, "demo:" + account, UUID.fromString(account), amount, null);
		}
		return new Person(created.apiKey(), account);
	}

	/**
	 * Really changes the tables, runs the real integrity check on the result, and rolls everything back. Other
	 * users never see the change, because it is never committed.
	 */
	public AttackReport attack(Client caller, UUID transactionId, Attack attack) {
		Target target = target(caller, transactionId);
		long seq = target.eventSeq();
		if (attack == Attack.EDIT_AS_APP) {
			String sql = "UPDATE events SET payload = '{}' WHERE seq = " + seq;
			try {
				db.sql(sql).update();
				throw new IllegalStateException("The app could edit an event");
			}
			catch (PermissionDeniedDataAccessException | BadSqlGrammarException e) {
				return new AttackReport(attack, List.of(sql), e.getMostSpecificCause().getMessage(), List.of());
			}
		}
		long amount = target.payment().amount();
		long forged = amount > 1 ? amount / 2 : 2;
		long gain = amount - forged;
		List<String> statements = switch (attack) {
			case EDIT_ENTRY -> List.of("UPDATE entries SET amount = %d WHERE transaction_id = '%s' AND direction = 'CREDIT'"
				.formatted(forged, transactionId));
			case FORGE_EVERYTHING -> List.of(
					"UPDATE events SET payload = jsonb_set(payload, '{amount}', '%d') WHERE seq = %d".formatted(forged, seq),
					"UPDATE entries SET amount = %d WHERE transaction_id = '%s'".formatted(forged, transactionId),
					"UPDATE account_balances SET balance = balance + (%d) WHERE account_id = '%s'".formatted(gain,
							target.payment().fromAccountId()),
					"UPDATE account_balances SET balance = balance - (%d) WHERE account_id = '%s'".formatted(gain,
							target.payment().toAccountId()));
			case DELETE_SEALS -> List.of("DELETE FROM sealed_events WHERE batch >= " + target.batch(),
					"DELETE FROM seal_batches WHERE number >= " + target.batch());
			case EDIT_AS_APP -> throw new IllegalStateException();
		};
		try (var connection = DriverManager.getConnection(url, owner, ownerPassword)) {
			var ownerDb = JdbcClient.create(new SingleConnectionDataSource(connection, true));
			ownerDb.sql("SET lock_timeout = '5s'").update();
			ownerDb.sql("SET statement_timeout = '20s'").update();
			// Keeps the sealer out until the connection closes, or it could publish a seal in the middle.
			ownerDb.sql("SELECT pg_advisory_lock(2)").query(rs -> {
			});
			connection.setAutoCommit(false);
			connection.setTransactionIsolation(java.sql.Connection.TRANSACTION_REPEATABLE_READ);
			try {
				if (attack == Attack.FORGE_EVERYTHING) {
					// In the same order as payments, which prevents deadlocks.
					ownerDb.sql("SELECT FROM account_balances WHERE account_id IN (?, ?) ORDER BY account_id FOR UPDATE")
						.params(target.payment().fromAccountId(), target.payment().toAccountId())
						.query(rs -> {
						});
				}
				statements.forEach(sql -> ownerDb.sql(sql).update());
				var report = new Integrity(ownerDb, json, new Seals(ownerDb, key, anchors)).check();
				return new AttackReport(attack, statements, null, report.problems().stream().limit(20).toList());
			}
			finally {
				connection.rollback();
			}
		}
		catch (SQLException e) {
			throw new ResponseStatusException(SERVICE_UNAVAILABLE, "The database is busy. Try again.");
		}
	}

	/** The receipt check also makes sure that the caller may see the payment and that it is sealed. */
	private Target target(Client caller, UUID id) {
		long batch = seals.receipt(caller, id).batch().number();
		seals.publish(); // or deleting this seal would go unnoticed for a moment
		return db.sql("""
				SELECT e.seq, e.type, e.payload::text AS payload FROM transactions t JOIN events e ON e.seq = t.event_seq
				WHERE t.id = ?""")
			.param(id)
			.query(StoredEvent.class)
			.optional()
			.filter(e -> e.parse(json) instanceof TransferPosted t && t.fee() == 0)
			.map(e -> new Target(e.seq(), batch, (TransferPosted) e.parse(json)))
			.orElseThrow(() -> rejected("Choose a payment between two wallets"));
	}
}
