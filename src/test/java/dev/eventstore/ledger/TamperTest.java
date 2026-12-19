package dev.eventstore.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/**
 * Attacks as the owner of the database, who can change every table but has no signing key and cannot
 * reach the published seals. Every attack is undone, because all tests share one database.
 */
class TamperTest extends IntegrationTest {
	String alice;
	String wallet;
	String payment;
	long event;
	long batch;
	Connection connection;
	JdbcClient owner;

	@BeforeEach
	void sealedPaymentAndStoppedSealer() throws Exception {
		alice = newClient("CLIENT");
		wallet = fundedWallet(alice, 1_000);
		payment = post(alice, "/v1/transfers", transfer(wallet, openAccount(alice, "WALLET", "INR"), "500"))
			.text("transactionId");
		batch = receipt(alice, payment).body().get("batch").get("number").asLong();
		for (int i = 0; i < 100 && !Files.readString(ANCHORS).contains("{\"number\":" + batch + ","); i++) {
			Thread.sleep(100);
		}
		// Holding the sealer's lock keeps it from sealing or publishing in the middle of an attack.
		connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
		owner = JdbcClient.create(new SingleConnectionDataSource(connection, true));
		owner.sql("SELECT pg_advisory_lock(2)").query(rs -> {
		});
		event = owner.sql("SELECT event_seq FROM transactions WHERE id = ?::uuid").param(payment).query(Long.class).single();
	}

	@AfterEach
	void startSealerAgain() throws Exception {
		connection.close();
	}

	private Response receipt(String apiKey, String transaction) throws InterruptedException {
		Response r = get(apiKey, "/v1/transactions/" + transaction + "/receipt");
		for (int i = 0; i < 100 && r.status() == 409; i++) {
			Thread.sleep(100);
			r = get(apiKey, "/v1/transactions/" + transaction + "/receipt");
		}
		return r;
	}

	/** Runs the attack, collects what the integrity check says, and undoes the attack. */
	private List<String> problemsAfter(List<String> attack, List<String> undo) {
		try {
			attack.forEach(sql -> owner.sql(sql).update());
			var problems = new ArrayList<String>();
			get(OPERATOR, "/v1/integrity").body().get("problems").forEach(p -> problems.add(p.asString()));
			return problems;
		}
		finally {
			undo.forEach(sql -> owner.sql(sql).update());
		}
	}

	private String setAmount(int amount) {
		return "UPDATE events SET payload = jsonb_set(payload, '{amount}', '%d') WHERE seq = %d".formatted(amount, event);
	}

	private String setEntries(int amount) {
		return "UPDATE entries SET amount = %d WHERE transaction_id = '%s'".formatted(amount, payment);
	}

	private String moveBalances(int amount) {
		return """
				UPDATE account_balances b SET balance = balance + %d * CASE e.direction WHEN 'DEBIT' THEN 1 ELSE -1 END
				FROM entries e WHERE e.account_id = b.account_id AND e.transaction_id = '%s'"""
			.formatted(amount, payment);
	}

	@Test
	void forgeryThatKeepsTheBooksConsistentIsFoundByTheSealOnly() {
		// The payment becomes 400 in the event, the entries and the balances. Everything still adds up.
		var problems = problemsAfter(List.of(setAmount(400), setEntries(400), moveBalances(100)),
				List.of(setAmount(500), setEntries(500), moveBalances(-100)));
		assertThat(problems).containsExactly("Event " + event + " was changed after it was sealed",
				"Seal batch " + batch + " does not match its events");
	}

	@Test
	void recalculatedHashesNeedTheSigningKey() {
		var problems = problemsAfter(
				List.of("CREATE TABLE real_batch AS SELECT * FROM seal_batches WHERE number = " + batch,
						"UPDATE seal_batches SET root = repeat('ab', 32) WHERE number = " + batch),
				List.of("UPDATE seal_batches b SET root = r.root FROM real_batch r WHERE r.number = b.number",
						"DROP TABLE real_batch"));
		assertThat(problems).contains("Seal batch " + batch + " has an invalid signature",
				"Seal batch " + batch + " is not the one that was published");
	}

	@Test
	void deletingTheNewestBatchesIsFoundInThePublishedSeals() {
		var problems = problemsAfter(
				List.of("CREATE TABLE real_batches AS SELECT * FROM seal_batches WHERE number >= " + batch,
						"CREATE TABLE real_events AS SELECT * FROM sealed_events WHERE batch >= " + batch,
						"DELETE FROM sealed_events WHERE batch >= " + batch,
						"DELETE FROM seal_batches WHERE number >= " + batch),
				List.of("INSERT INTO seal_batches SELECT * FROM real_batches",
						"INSERT INTO sealed_events SELECT * FROM real_events", "DROP TABLE real_batches",
						"DROP TABLE real_events"));
		assertThat(problems).contains("Seal batch " + batch + " is not the one that was published")
			.allMatch(p -> p.endsWith("is not the one that was published"));
	}

	@Test
	void entriesMustMatchTheirOwnEvent() {
		String second = post(alice, "/v1/transfers",
				transfer(wallet, openAccount(alice, "WALLET", "INR"), "100")).text("transactionId");
		// Alice's account total stays the same, and both transactions still balance.
		String swap = """
				UPDATE entries SET amount = CASE WHEN amount = 500 THEN 100 ELSE 500 END
				WHERE transaction_id IN ('%s', '%s')""".formatted(payment, second);
		var problems = problemsAfter(List.of(swap), List.of(swap));
		assertThat(problems).hasSize(2).allMatch(p -> p.contains("should have entries"));
	}

	@Test
	void eventThatCommitsLateIsStillSealed() throws Exception {
		connection.close(); // lets the sealer run
		try (var slow = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
			slow.setAutoCommit(false);
			long late = JdbcClient.create(new SingleConnectionDataSource(slow, true))
				.sql("INSERT INTO events (type, payload) VALUES ('AdjustmentRejected', ?::jsonb) RETURNING seq")
				.param("{\"adjustmentId\":\"" + UUID.randomUUID() + "\"}")
				.query(Long.class)
				.single();
			String newer = post(alice, "/v1/transfers", transfer(wallet, openAccount(alice, "WALLET", "INR"), "1"))
				.text("transactionId");
			assertThat(receipt(alice, newer).status()).isEqualTo(200);
			slow.commit();
			String sealed = "SELECT EXISTS (SELECT FROM sealed_events WHERE event_seq = ?)";
			for (int i = 0; i < 100 && !appDb.sql(sealed).param(late).query(Boolean.class).single(); i++) {
				Thread.sleep(100);
			}
			assertThat(appDb.sql(sealed).param(late).query(Boolean.class).single()).isTrue();
		}
	}

	@Test
	void receiptIsOnlyForTheAccountOwnersAndStaff() throws Exception {
		assertThat(receipt(newClient("CLIENT"), payment).status()).isEqualTo(404);
		assertThat(receipt(OPERATOR, payment).status()).isEqualTo(200);
		assertThat(receipt(alice, UUID.randomUUID().toString()).status()).isEqualTo(404);
		String unsealed = post(alice, "/v1/transfers", transfer(wallet, openAccount(alice, "WALLET", "INR"), "1"))
			.text("transactionId");
		assertThat(get(alice, "/v1/transactions/" + unsealed + "/receipt").status()).isEqualTo(409);
	}

	@Test
	void separateVerifierAcceptsTheReceiptAndRejectsForgeries(@TempDir Path folder) throws Exception {
		String receipt = receipt(alice, payment).body().toString();
		assertThat(verify(folder, receipt, ANCHORS)).startsWith("0 VALID").contains("\"amount\": 500");
		assertThat(verify(folder, receipt.replace("\\\"amount\\\": 500", "\\\"amount\\\": 900"), ANCHORS))
			.startsWith("1 INVALID: the event");
		assertThat(verify(folder, receipt.replaceFirst("\"sealedAt\":\"2", "\"sealedAt\":\"1"), ANCHORS))
			.startsWith("1 INVALID: the signature");
		assertThat(verify(folder, receipt, Files.createFile(folder.resolve("empty.log"))))
			.startsWith("1 INVALID: batch");
	}

	private String verify(Path folder, String receipt, Path anchors) throws Exception {
		Path file = Files.writeString(folder.resolve("receipt.json"), receipt);
		Process node = new ProcessBuilder("node", "verify/verify.mjs", file.toString(), PUBLIC_KEY.toString(),
				anchors.toString()).redirectErrorStream(true).start();
		String output = new String(node.getInputStream().readAllBytes());
		return node.waitFor() + " " + output;
	}
}
