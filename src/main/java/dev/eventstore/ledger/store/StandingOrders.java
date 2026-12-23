package dev.eventstore.ledger.store;

import static dev.eventstore.ledger.store.Journal.notFound;
import static dev.eventstore.ledger.store.Journal.rejected;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Payments that repeat. The payment and the step to the next date are one transaction, so a crash or a
 * second server cannot pay twice or skip one. Payments missed while the servers were down are made later.
 */
@Service
@Transactional
public class StandingOrders {
	private static final int MAX_PER_CLIENT = 20;
	private static final int MAX_RUNS_PER_MINUTE_ORDER = 60;
	private static final String VIEW = """
			SELECT id AS standing_order_id, from_account_id, to_account_id, amount::text AS amount, every, status, runs,
			       max_runs, CASE status WHEN 'ACTIVE' THEN next_run_at END AS next_run_at, last_error
			FROM standing_orders
			""";

	private final JdbcClient db;
	private final Journal journal;
	private final Ledger ledger;

	StandingOrders(JdbcClient db, Journal journal, Ledger ledger) {
		this.db = db;
		this.journal = journal;
		this.ledger = ledger;
	}

	public enum Every {
		MINUTE(ChronoUnit.MINUTES), DAY(ChronoUnit.DAYS), WEEK(ChronoUnit.WEEKS), MONTH(ChronoUnit.MONTHS);

		private final ChronoUnit unit;

		Every(ChronoUnit unit) {
			this.unit = unit;
		}

		/** Counted from the first date: 31 January, 28 February, 31 March. Not from the last one, which drifts. */
		OffsetDateTime date(OffsetDateTime first, int runs) {
			return first.plus(runs, unit);
		}
	}

	public record OrderView(UUID standingOrderId, UUID fromAccountId, UUID toAccountId, String amount, Every every,
			String status, int runs, Integer maxRuns, OffsetDateTime nextRunAt, String lastError) {
	}

	/** One payment that should be made now. */
	public record Due(UUID id, int runs) {
	}

	private record Order(UUID id, UUID clientId, UUID fromAccountId, UUID toAccountId, long amount, Every every,
			OffsetDateTime firstRunAt, int runs, Integer maxRuns) {
	}

	public String create(Client caller, String key, UUID from, UUID to, long amount, Every every, Instant firstRunAt,
			Integer maxRuns) {
		var request = Arrays.asList("createStandingOrder", from, to, amount, every, firstRunAt, maxRuns);
		return journal.once(caller, key, request, () -> {
			ledger.receiverFor(caller, from, to);
			if (firstRunAt != null && firstRunAt.isBefore(Instant.now().minusSeconds(60))) {
				throw rejected("The first payment cannot be in the past");
			}
			if (every == Every.MINUTE && (maxRuns == null || maxRuns > MAX_RUNS_PER_MINUTE_ORDER)) {
				throw rejected("Every minute is for trying it out. Set the number of payments, up to " + MAX_RUNS_PER_MINUTE_ORDER);
			}
			db.sql("SELECT id FROM api_clients WHERE id = ? FOR NO KEY UPDATE").param(caller.id()).query(UUID.class).single();
			if (list(caller).stream().filter(o -> o.status().equals("ACTIVE")).count() >= MAX_PER_CLIENT) {
				throw rejected("A client can have " + MAX_PER_CLIENT + " active standing orders");
			}
			var first = (firstRunAt == null ? Instant.now() : firstRunAt).atOffset(ZoneOffset.UTC);
			UUID id = db.sql("""
					INSERT INTO standing_orders
					    (client_id, from_account_id, to_account_id, amount, every, first_run_at, next_run_at, max_runs)
					VALUES (?, ?, ?, ?, ?, ?, ?, ?::int) RETURNING id""")
				.params(Arrays.asList(caller.id(), from, to, amount, every.name(), first, first, maxRuns))
				.query(UUID.class)
				.single();
			return db.sql(VIEW + "WHERE id = ?").param(id).query(OrderView.class).single();
		});
	}

	/** Active ones first. */
	@Transactional(readOnly = true)
	public List<OrderView> list(Client caller) {
		return db.sql(VIEW + "WHERE client_id = ? ORDER BY status = 'ACTIVE' DESC, next_run_at DESC LIMIT 50")
			.param(caller.id())
			.query(OrderView.class)
			.list();
	}

	public OrderView cancel(Client caller, UUID id) {
		// Waits for a payment in progress.
		int found = db.sql("""
				UPDATE standing_orders SET status = CASE status WHEN 'ACTIVE' THEN 'CANCELLED' ELSE status END
				WHERE id = ? AND client_id = ?""").params(id, caller.id()).update();
		if (found == 0) {
			throw notFound("Standing order");
		}
		return db.sql(VIEW + "WHERE id = ?").param(id).query(OrderView.class).single();
	}

	@Transactional(readOnly = true)
	public List<Due> due() {
		return db.sql("""
				SELECT s.id, s.runs FROM standing_orders s JOIN api_clients c ON c.id = s.client_id
				WHERE s.status = 'ACTIVE' AND s.next_run_at <= now() AND c.revoked_at IS NULL
				ORDER BY s.next_run_at LIMIT 100""").query(Due.class).list();
	}

	/** Throws the same errors as a normal transfer. Nothing is saved then, and the caller reports it to skip. */
	public void pay(Due due) {
		lock(due).forEach(o -> {
			// A header cannot contain a line break, so no client can use this key first.
			ledger.transfer(new Client(o.clientId(), Client.Role.CLIENT), "standing-order\n" + o.id() + "\n" + (o.runs() + 1),
					o.fromAccountId(), o.toAccountId(), o.amount(), false);
			advance(o, null);
		});
	}

	/** The payment was refused, for example because there was too little money. The order goes on with the next date. */
	public void skip(Due due, String reason) {
		lock(due).forEach(o -> advance(o, reason));
	}

	/** Empty when another server has it or has already done it. */
	private List<Order> lock(Due due) {
		return db.sql("""
				SELECT id, client_id, from_account_id, to_account_id, amount, every, first_run_at, runs, max_runs
				FROM standing_orders WHERE id = ? AND runs = ? AND status = 'ACTIVE' FOR UPDATE SKIP LOCKED""")
			.params(due.id(), due.runs())
			.query(Order.class)
			.list();
	}

	private void advance(Order o, String error) {
		int runs = o.runs() + 1;
		boolean done = o.maxRuns() != null && runs >= o.maxRuns();
		db.sql("UPDATE standing_orders SET runs = ?, next_run_at = ?, status = ?, last_error = ? WHERE id = ?")
			.params(Arrays.asList(runs, o.every().date(o.firstRunAt(), runs), done ? "DONE" : "ACTIVE", error, o.id()))
			.update();
	}
}
