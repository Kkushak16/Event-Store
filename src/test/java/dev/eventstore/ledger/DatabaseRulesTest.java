package dev.eventstore.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.DriverManager;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Skips the Java code and attacks the database directly with the app's own credentials. */
class DatabaseRulesTest extends IntegrationTest {
	@Autowired
	PlatformTransactionManager transactions;

	UUID rupees;
	UUID moreRupees;
	UUID dollars;

	@BeforeEach
	void accounts() {
		String client = newClient("CLIENT");
		rupees = UUID.fromString(fundedWallet(client, 1_000));
		moreRupees = UUID.fromString(openAccount(client, "WALLET", "INR"));
		dollars = UUID.fromString(openAccount(client, "WALLET", "USD"));
	}

	private void inTransaction(Runnable work) {
		new TransactionTemplate(transactions).executeWithoutResult(s -> work.run());
	}

	private UUID newTransaction() {
		UUID id = UUID.randomUUID();
		long seq = appDb.sql("INSERT INTO events (type, payload) VALUES ('Forged', '{}') RETURNING seq")
			.query(Long.class)
			.single();
		appDb.sql("INSERT INTO transactions (id, event_seq) VALUES (?, ?)").params(id, seq).update();
		return id;
	}

	private void entry(UUID transaction, UUID account, String currency, String direction, long amount) {
		appDb.sql("INSERT INTO entries (transaction_id, account_id, currency, direction, amount) VALUES (?, ?, ?, ?, ?)")
			.params(transaction, account, currency, direction, amount)
			.update();
	}

	@Test
	void unbalancedTransactionCannotCommit() {
		assertThatThrownBy(() -> inTransaction(() -> {
			UUID t = newTransaction();
			entry(t, rupees, "INR", "DEBIT", 100);
			entry(t, moreRupees, "INR", "CREDIT", 99);
		})).hasStackTraceContaining("does not balance");
	}

	@Test
	void transactionWithoutEntriesCannotCommit() {
		assertThatThrownBy(() -> inTransaction(this::newTransaction)).hasStackTraceContaining("does not balance");
	}

	@Test
	void currenciesMustBalanceSeparately() {
		assertThatThrownBy(() -> inTransaction(() -> {
			UUID t = newTransaction();
			entry(t, rupees, "INR", "DEBIT", 100);
			entry(t, dollars, "USD", "CREDIT", 100);
		})).hasStackTraceContaining("does not balance");
	}

	@Test
	void balanceCheckCannotBeSkippedByRunningItEarly() {
		assertThatThrownBy(() -> inTransaction(() -> {
			UUID t = newTransaction();
			entry(t, rupees, "INR", "DEBIT", 100);
			entry(t, moreRupees, "INR", "CREDIT", 100);
			appDb.sql("SET CONSTRAINTS ALL IMMEDIATE").update();
			entry(t, moreRupees, "INR", "CREDIT", 1);
		})).hasStackTraceContaining("does not balance");
	}

	@Test
	void entryMustUseTheAccountsCurrency() {
		assertThatThrownBy(() -> inTransaction(() -> entry(newTransaction(), rupees, "USD", "DEBIT", 1)))
			.hasStackTraceContaining("violates foreign key constraint");
	}

	@Test
	void committedTransactionCannotGainEntries() {
		UUID old = appDb.sql("SELECT transaction_id FROM entries WHERE account_id = ?")
			.param(rupees)
			.query(UUID.class)
			.single();
		assertThatThrownBy(() -> entry(old, rupees, "INR", "DEBIT", 1)).hasStackTraceContaining("already committed");
	}

	@Test
	void balanceCannotGoBelowTheMinimum() {
		assertThatThrownBy(() -> appDb.sql("UPDATE account_balances SET balance = -1 WHERE account_id = ?")
			.param(rupees)
			.update()).hasStackTraceContaining("violates check constraint");
	}

	@ParameterizedTest
	@ValueSource(strings = { "UPDATE events SET payload = '{}'", "DELETE FROM events", "TRUNCATE events CASCADE",
			"UPDATE entries SET amount = 1", "DELETE FROM entries", "TRUNCATE entries",
			"UPDATE transactions SET id = id", "DELETE FROM transactions", "DELETE FROM idempotency_keys",
			"UPDATE account_balances SET min_balance = NULL", "DELETE FROM period_closes",
			"UPDATE adjustments SET amount = 1", "UPDATE holds SET amount = 1",
			"UPDATE seal_batches SET root = ''", "DELETE FROM sealed_events",
			"INSERT INTO events (type, payload, recorded_at) VALUES ('Backdated', '{}', '2000-01-01')" })
	void appCannotRewriteHistory(String sql) {
		assertThatThrownBy(() -> appDb.sql(sql).update()).hasStackTraceContaining("permission denied");
	}

	@Test
	void eventHappeningNowIsAcceptedWhenTheClockReadsEarlier() throws Exception {
		try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
				var sql = connection.createStatement()) {
			connection.setAutoCommit(false); // never committed, so nothing is left behind
			sql.execute("CREATE SCHEMA slow");
			sql.execute("CREATE FUNCTION slow.clock_timestamp() RETURNS timestamptz LANGUAGE sql AS "
					+ "'SELECT pg_catalog.now() - interval ''1 second'''");
			sql.execute("SET LOCAL search_path = slow, public, pg_catalog");
			assertThat(sql.executeUpdate("INSERT INTO events (type, payload) VALUES ('Now', '{}')")).isEqualTo(1);
			assertThatThrownBy(() -> sql.executeUpdate(
					"INSERT INTO events (type, payload, effective_at) VALUES ('Later', '{}', now() + interval '1 second')"))
				.hasStackTraceContaining("in the future");
		}
	}

	@Test
	void integrityCheckFindsAnEditMadeByTheDatabaseOwner() {
		String edit = "UPDATE entries SET amount = amount + ? WHERE account_id = ?";
		OWNER_DB.sql(edit).params(1, rupees).update();
		try {
			Response report = get(OPERATOR, "/v1/integrity");
			assertThat(report.body().get("ok").asBoolean()).isFalse();
			assertThat(report.body().get("problems").toString()).contains("does not balance", rupees.toString());
		}
		finally {
			OWNER_DB.sql(edit).params(-1, rupees).update();
		}
	}
}
