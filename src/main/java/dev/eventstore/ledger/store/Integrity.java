package dev.eventstore.ledger.store;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import dev.eventstore.ledger.domain.AccountStatus;
import dev.eventstore.ledger.domain.BalanceChange;
import dev.eventstore.ledger.domain.LedgerEvent;
import dev.eventstore.ledger.domain.LedgerEvent.MoneyMoved;
import dev.eventstore.ledger.domain.LedgerEvent.RefundPosted;
import dev.eventstore.ledger.domain.LedgerEvent.TransactionReversed;
import dev.eventstore.ledger.domain.Replay;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** Rebuilds entries and balances from the events, compares them with what is stored, and checks the seals. */
@Service
public class Integrity {
	private final JdbcClient db;
	private final JsonMapper json;
	private final Seals seals;

	Integrity(JdbcClient db, JsonMapper json, Seals seals) {
		this.db = db;
		this.json = json;
		this.seals = seals;
	}

	public record Report(boolean ok, long eventsChecked, List<String> problems) {
	}

	private record EventWithEntries(long seq, String type, String payload, String entries) {
	}

	// One snapshot for all queries, so writes in progress cannot look like problems.
	// shortcut: replays all events on every call, add checkpoints when this gets slow.
	@Transactional(isolation = Isolation.REPEATABLE_READ, readOnly = true)
	public Report check() {
		List<SealBatch> published = seals.published(); // before the first query takes the snapshot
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
		report(problems, "Risk check event %s does not match the risk_checks table", """
				SELECT coalesce(e.seq, r.event_seq)::text
				FROM (SELECT * FROM events WHERE type = 'RiskChecked') e
				FULL JOIN risk_checks r ON r.event_seq = e.seq
				WHERE e.seq IS NULL OR r.id IS NULL OR r.id::text <> e.payload ->> 'checkId'
				   OR r.payer_account_id::text <> e.payload ->> 'payerAccountId'
				   OR r.receiver_account_id::text <> e.payload ->> 'receiverAccountId'
				   OR r.amount <> (e.payload ->> 'amount')::bigint OR r.decision <> e.payload ->> 'decision'
				   OR r.score <> (e.payload ->> 'score')::int OR r.scorer_version <> e.payload ->> 'scorerVersion'
				   OR r.subject <> e.payload ->> 'subject'
				   OR r.subject_id IS DISTINCT FROM (e.payload ->> 'subjectId')::uuid""");
		report(problems, "Risk review event %s does not match the risk_reviews table", """
				SELECT coalesce(e.seq, v.event_seq)::text
				FROM (SELECT * FROM events WHERE type = 'RiskReviewed') e
				FULL JOIN risk_reviews v ON v.event_seq = e.seq
				LEFT JOIN risk_checks r ON r.id = v.check_id
				WHERE e.seq IS NULL OR v.check_id IS NULL OR v.check_id::text <> e.payload ->> 'checkId'
				   OR v.approved <> (e.payload ->> 'approved')::boolean OR v.reviewer_id <> e.actor_id
				   OR r.decision <> 'REVIEW' OR r.subject_id::text <> e.payload ->> 'holdId'""");
		report(problems, "Event %s was added to a closed period", """
				SELECT e.seq::text FROM events e
				JOIN period_closes p ON e.seq > p.event_seq
				WHERE (e.effective_at AT TIME ZONE 'UTC')::date <= p.closed_through GROUP BY e.seq""");

		var replay = new Replay();
		long[] count = { 0 };
		try (var events = db.sql("""
				SELECT ev.seq, ev.type, ev.payload::text AS payload, (
				    SELECT string_agg(concat_ws(' ', t.id, t.reverses_id, t.refunds_id, e.account_id, e.direction,
				                                e.amount, e.currency), ', ' ORDER BY e.id)
				    FROM transactions t LEFT JOIN entries e ON e.transaction_id = t.id
				    WHERE t.event_seq = ev.seq) AS entries
				FROM events ev ORDER BY ev.seq""")
			.withFetchSize(1000)
			.query(EventWithEntries.class)
			.stream()) {
			events.forEach(row -> {
				count[0]++;
				LedgerEvent event = new StoredEvent(row.seq(), row.type(), row.payload()).parse(json);
				String expected = entries(event);
				if (!Objects.equals(expected, row.entries())) {
					problems.add("Event %d should have entries [%s] but has [%s]".formatted(row.seq(), expected, row.entries()));
				}
				replay.apply(event);
			});
		}

		var cached = new HashMap<UUID, BalanceChange>();
		db.sql("SELECT account_id, balance, held, status FROM account_balances").query(rs -> {
			UUID id = rs.getObject(1, UUID.class);
			AccountStatus status = replay.status(id);
			if (status == null || !status.name().equals(rs.getString(4))) {
				problems.add("Account %s: events give %s, the cache gives %s".formatted(id, status, rs.getString(4)));
			}
			cached.put(id, new BalanceChange(rs.getLong(2), rs.getLong(3)));
		});
		var held = new HashMap<UUID, Long>();
		db.sql("SELECT from_account_id, sum(amount)::bigint FROM holds WHERE status = 'PLACED' GROUP BY 1").query(rs -> {
			held.put(rs.getObject(1, UUID.class), rs.getLong(2));
		});

		compare("the cache", replay.balances(), Function.identity(), cached::get, problems);
		compare("open holds", replay.balances(), BalanceChange::held, id -> held.getOrDefault(id, 0L), problems);
		replay.accounts().forEach((id, a) -> {
			if (!replay.balances().get(id).covers(a.minBalance())) {
				problems.add("Account " + id + " is below its minimum balance");
			}
		});
		seals.verify(published, problems);
		return new Report(problems.isEmpty(), count[0], problems);
	}

	/** In the same form as the query above. Null when the event moves no money. */
	private static String entries(LedgerEvent event) {
		if (!(event instanceof MoneyMoved m)) {
			return null;
		}
		String original = switch (m) {
			case TransactionReversed r -> r.originalId() + " ";
			case RefundPosted r -> r.originalId() + " ";
			default -> "";
		};
		return m.postings()
			.stream()
			.map(p -> "%s %s%s %s %d %s".formatted(m.transactionId(), original, p.accountId(), p.direction(), p.amount(),
					m.currency()))
			.collect(Collectors.joining(", "));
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
