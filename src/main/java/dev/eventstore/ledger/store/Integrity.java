package dev.eventstore.ledger.store;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import dev.eventstore.ledger.domain.Direction;
import dev.eventstore.ledger.domain.LedgerEvent;
import dev.eventstore.ledger.domain.LedgerEvent.AccountOpened;
import dev.eventstore.ledger.domain.LedgerEvent.FundsDeposited;
import dev.eventstore.ledger.domain.LedgerEvent.MoneyMoved;
import dev.eventstore.ledger.domain.LedgerEvent.TransferPosted;
import dev.eventstore.ledger.domain.Posting;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** Rebuilds every balance from the events and compares the result with what is stored. */
@Service
public class Integrity {
	private final JdbcClient db;
	private final JsonMapper json;

	Integrity(JdbcClient db, JsonMapper json) {
		this.db = db;
		this.json = json;
	}

	public record Report(boolean ok, long eventsChecked, List<String> problems) {
	}

	private record Event(long seq, String type, String payload) {
	}

	private record Total(UUID accountId, Direction direction, long amount) {
	}

	// One snapshot for all queries, so writes in progress cannot look like problems.
	// shortcut: replays all events on every call, add checkpoints when this gets slow.
	@Transactional(isolation = Isolation.REPEATABLE_READ, readOnly = true)
	public Report check() {
		var problems = new ArrayList<String>();
		db.sql("""
				SELECT t.id FROM transactions t LEFT JOIN entries e ON e.transaction_id = t.id
				GROUP BY t.id, e.currency
				HAVING coalesce(sum(CASE direction WHEN 'DEBIT' THEN amount ELSE -amount END), 1) <> 0""")
			.query(UUID.class)
			.list()
			.forEach(id -> problems.add("Transaction " + id + " does not balance"));
		db.sql("""
				SELECT currency FROM entries GROUP BY currency
				HAVING sum(CASE direction WHEN 'DEBIT' THEN amount ELSE -amount END) <> 0""")
			.query(String.class)
			.list()
			.forEach(currency -> problems.add(currency + " ledger does not sum to zero"));

		var accounts = new HashMap<UUID, AccountOpened>();
		var replayed = new HashMap<UUID, Long>();
		long[] count = { 0 };
		try (var events = db.sql("SELECT seq, type, payload::text AS payload FROM events ORDER BY seq")
			.withFetchSize(1000)
			.query(Event.class)
			.stream()) {
			events.forEach(row -> {
				count[0]++;
				switch (parse(row)) {
					case AccountOpened a -> {
						accounts.put(a.accountId(), a);
						replayed.put(a.accountId(), 0L);
					}
					case MoneyMoved m -> {
						for (Posting p : m.postings()) {
							long change = accounts.get(p.accountId()).kind().change(p.direction(), p.amount());
							replayed.merge(p.accountId(), change, Math::addExact);
						}
					}
				}
			});
		}

		var fromEntries = new HashMap<UUID, Long>();
		accounts.keySet().forEach(id -> fromEntries.put(id, 0L));
		db.sql("SELECT account_id, direction, sum(amount)::bigint AS amount FROM entries GROUP BY account_id, direction")
			.query(Total.class)
			.list()
			.forEach(t -> {
				AccountOpened a = accounts.get(t.accountId());
				if (a == null) {
					problems.add("Account " + t.accountId() + " has entries but was never opened");
				}
				else {
					fromEntries.merge(t.accountId(), a.kind().change(t.direction(), t.amount()), Math::addExact);
				}
			});
		var cached = new HashMap<UUID, Long>();
		db.sql("SELECT account_id, balance FROM account_balances")
			.query(rs -> {
				cached.put(rs.getObject(1, UUID.class), rs.getLong(2));
			});

		compare("entries", replayed, fromEntries, problems);
		compare("cached balance", replayed, cached, problems);
		accounts.forEach((id, a) -> {
			if (a.minBalance() != null && replayed.get(id) < a.minBalance()) {
				problems.add("Account " + id + " is below its minimum balance");
			}
		});
		return new Report(problems.isEmpty(), count[0], problems);
	}

	private static void compare(String name, Map<UUID, Long> expected, Map<UUID, Long> actual, List<String> problems) {
		expected.forEach((id, balance) -> {
			if (!balance.equals(actual.get(id))) {
				problems.add("Account %s: events give %d, %s gives %s".formatted(id, balance, name, actual.get(id)));
			}
		});
	}

	private LedgerEvent parse(Event row) {
		Class<? extends LedgerEvent> type = switch (row.type()) {
			case "AccountOpened" -> AccountOpened.class;
			case "FundsDeposited" -> FundsDeposited.class;
			case "TransferPosted" -> TransferPosted.class;
			default -> throw new IllegalStateException("Event " + row.seq() + " has unknown type " + row.type());
		};
		return json.readValue(row.payload(), type);
	}
}
