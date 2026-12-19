package dev.eventstore.ledger.store;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

import dev.eventstore.ledger.domain.AccountStatus;
import dev.eventstore.ledger.domain.BalanceChange;
import dev.eventstore.ledger.domain.Direction;
import dev.eventstore.ledger.domain.LedgerEvent;
import dev.eventstore.ledger.domain.LedgerEvent.AccountOpened;
import dev.eventstore.ledger.domain.LedgerEvent.AccountStatusChanged;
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

	private record Total(UUID accountId, Direction direction, long amount) {
	}

	// One snapshot for all queries, so writes in progress cannot look like problems.
	// shortcut: replays all events on every call, add checkpoints when this gets slow.
	@Transactional(isolation = Isolation.REPEATABLE_READ, readOnly = true)
	public Report check() {
		var problems = new ArrayList<String>();
		report(problems, "Transaction %s does not balance", """
				SELECT t.id::text FROM transactions t LEFT JOIN entries e ON e.transaction_id = t.id
				GROUP BY t.id, e.currency
				HAVING coalesce(sum(CASE direction WHEN 'DEBIT' THEN amount ELSE -amount END), 1) <> 0""");
		report(problems, "%s ledger does not sum to zero", """
				SELECT currency FROM entries GROUP BY currency
				HAVING sum(CASE direction WHEN 'DEBIT' THEN amount ELSE -amount END) <> 0""");
		report(problems, "Transaction %s was refunded for more than its amount", """
				SELECT t.refunds_id::text
				FROM transactions t
				JOIN events refund ON refund.seq = t.event_seq
				JOIN transactions o ON o.id = t.refunds_id
				JOIN events original ON original.seq = o.event_seq
				GROUP BY t.refunds_id, original.payload
				HAVING sum((refund.payload ->> 'amount')::bigint) > (original.payload ->> 'amount')::bigint""");
		report(problems, "Event %s was added to a closed period", """
				SELECT e.seq::text FROM events e
				JOIN period_closes p ON e.seq > p.event_seq
				WHERE (e.effective_at AT TIME ZONE 'UTC')::date <= p.closed_through GROUP BY e.seq""");

		var accounts = new HashMap<UUID, AccountOpened>();
		var replayed = new HashMap<UUID, BalanceChange>();
		var statuses = new HashMap<UUID, AccountStatus>();
		long[] count = { 0 };
		try (var events = db.sql("SELECT seq, type, payload::text AS payload FROM events ORDER BY seq")
			.withFetchSize(1000)
			.query(StoredEvent.class)
			.stream()) {
			events.forEach(row -> {
				count[0]++;
				LedgerEvent event = row.parse(json);
				if (event instanceof AccountOpened a) {
					accounts.put(a.accountId(), a);
					replayed.put(a.accountId(), BalanceChange.NONE);
				}
				if (event instanceof AccountStatusChanged s) {
					statuses.put(s.accountId(), s.status());
				}
				event.changes(id -> accounts.get(id).kind())
					.forEach((id, change) -> replayed.merge(id, change, BalanceChange::plus));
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
		var cached = new HashMap<UUID, BalanceChange>();
		db.sql("SELECT account_id, balance, held, status FROM account_balances").query(rs -> {
			UUID id = rs.getObject(1, UUID.class);
			AccountStatus status = statuses.getOrDefault(id, AccountStatus.ACTIVE);
			if (!status.name().equals(rs.getString(4))) {
				problems.add("Account %s: events give %s, the cache gives %s".formatted(id, status, rs.getString(4)));
			}
			cached.put(id, new BalanceChange(rs.getLong(2), rs.getLong(3)));
		});
		var held = new HashMap<UUID, Long>();
		db.sql("SELECT from_account_id, sum(amount)::bigint FROM holds WHERE status = 'PLACED' GROUP BY 1").query(rs -> {
			held.put(rs.getObject(1, UUID.class), rs.getLong(2));
		});

		compare("entries", replayed, BalanceChange::balance, fromEntries::get, problems);
		compare("the cache", replayed, Function.identity(), cached::get, problems);
		compare("open holds", replayed, BalanceChange::held, id -> held.getOrDefault(id, 0L), problems);
		accounts.forEach((id, a) -> {
			if (a.minBalance() != null && replayed.get(id).available() < a.minBalance()) {
				problems.add("Account " + id + " is below its minimum balance");
			}
		});
		return new Report(problems.isEmpty(), count[0], problems);
	}

	private void report(List<String> problems, String message, String sql) {
		db.sql(sql).query(String.class).list().forEach(id -> problems.add(message.formatted(id)));
	}

	private static <T> void compare(String name, Map<UUID, BalanceChange> replayed, Function<BalanceChange, T> part,
			Function<UUID, T> actual, List<String> problems) {
		replayed.forEach((id, change) -> {
			if (!part.apply(change).equals(actual.apply(id))) {
				problems.add("Account %s: events give %s, %s gives %s".formatted(id, part.apply(change), name,
						actual.apply(id)));
			}
		});
	}
}
