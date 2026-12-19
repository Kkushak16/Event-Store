package dev.eventstore.ledger.store;

import static dev.eventstore.ledger.store.Journal.notFound;
import static dev.eventstore.ledger.store.Journal.rejected;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import dev.eventstore.ledger.domain.AccountKind;
import dev.eventstore.ledger.domain.Direction;
import dev.eventstore.ledger.domain.LedgerEvent.AdjustmentPosted;
import dev.eventstore.ledger.domain.LedgerEvent.AdjustmentRejected;
import dev.eventstore.ledger.domain.LedgerEvent.AdjustmentRequested;
import dev.eventstore.ledger.domain.LedgerEvent.FundsDeposited;
import dev.eventstore.ledger.domain.LedgerEvent.MoneyMoved;
import dev.eventstore.ledger.domain.LedgerEvent.Payment;
import dev.eventstore.ledger.domain.LedgerEvent.PeriodClosed;
import dev.eventstore.ledger.domain.LedgerEvent.RefundPosted;
import dev.eventstore.ledger.domain.LedgerEvent.TransactionReversed;
import dev.eventstore.ledger.domain.Posting;
import dev.eventstore.ledger.store.Client.Role;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** Fixes mistakes by adding new transactions. History is never edited. */
@Service
@Transactional
public class Corrections {
	private final JdbcClient db;
	private final Journal journal;
	private final JsonMapper json;

	Corrections(JdbcClient db, Journal journal, JsonMapper json) {
		this.db = db;
		this.journal = journal;
		this.json = json;
	}

	public record AdjustmentView(UUID adjustmentId, String status, UUID accountId, Direction direction, String amount,
			String reason, OffsetDateTime effectiveAt, UUID requestedBy, UUID decidedBy) {
	}

	private record Adjustment(UUID id, String status, UUID accountId, Direction direction, long amount, String reason,
			OffsetDateTime effectiveAt, UUID requestedBy, UUID decidedBy) {

		AdjustmentView view() {
			return new AdjustmentView(id, status, accountId, direction, Long.toString(amount), reason, effectiveAt,
					requestedBy, decidedBy);
		}
	}

	private record Corrected(boolean reversed, long refunded) {
	}

	public String reverse(Client caller, String key, UUID id) {
		return journal.once(caller, key, List.of("reverse", id), () -> {
			MoneyMoved original = transaction(id);
			if (!(original instanceof Payment || original instanceof FundsDeposited)) {
				throw rejected("Only deposits and payments can be reversed");
			}
			// Refunds lock the same accounts, so the two cannot both pass this check.
			var accounts = journal.lock(original.postings().stream().map(Posting::accountId).toArray(UUID[]::new));
			Corrected before = corrected(id);
			if (before.reversed() || before.refunded() > 0) {
				throw rejected("Transaction is already reversed or refunded");
			}
			return journal.post(caller, TransactionReversed.of(original), accounts, null);
		});
	}

	/** The receiver of the payment, or an operator, gives money back. Several partial refunds are allowed. */
	public String refund(Client caller, String key, UUID id, long amount) {
		return journal.once(caller, key, List.of("refund", id, amount), () -> {
			if (!(transaction(id) instanceof Payment original)
					|| caller.role() != Role.OPERATOR
							&& !caller.id().equals(journal.find(original.toAccountId()).ownerId())) {
				throw notFound("Payment");
			}
			var accounts = journal.lock(original.fromAccountId(), original.toAccountId());
			if (caller.role() != Role.OPERATOR) {
				accounts.get(original.toAccountId()).requireActive();
			}
			Corrected before = corrected(id);
			if (before.reversed()) {
				throw rejected("Transaction is already reversed");
			}
			if (amount > original.amount() - before.refunded()) {
				throw rejected("Refunds cannot be more than the payment");
			}
			return journal.post(caller, new RefundPosted(UUID.randomUUID(), id, original.toAccountId(),
					original.fromAccountId(), original.currency(), amount), accounts, null);
		});
	}

	public String requestAdjustment(Client caller, String key, UUID accountId, Direction direction, long amount,
			String reason, Instant effectiveAt) {
		var request = Arrays.asList("requestAdjustment", accountId, direction, amount, reason, effectiveAt);
		return journal.once(caller, key, request, () -> {
			journal.customerAccount(accountId);
			UUID id = UUID.randomUUID();
			journal.append(caller, new AdjustmentRequested(id, accountId, direction, amount, reason, effectiveAt), null);
			db.sql("""
					INSERT INTO adjustments (id, account_id, direction, amount, reason, effective_at, requested_by)
					VALUES (?, ?, ?, ?, ?, ?::timestamptz, ?)""")
				.params(Arrays.asList(id, accountId, direction.name(), amount, reason,
						effectiveAt == null ? null : effectiveAt.atOffset(ZoneOffset.UTC), caller.id()))
				.update();
			return adjustment(id, "").view();
		});
	}

	public String decideAdjustment(Client caller, String key, UUID id, boolean approve) {
		return journal.once(caller, key, List.of("decideAdjustment", id, approve), () -> {
			Adjustment a = adjustment(id, "FOR UPDATE");
			if (!a.status().equals("PENDING")) {
				throw rejected("Adjustment is already " + a.status().toLowerCase());
			}
			// The database has the same rule as a constraint.
			if (a.requestedBy().equals(caller.id())) {
				throw rejected("A different operator must decide");
			}
			db.sql("UPDATE adjustments SET status = ?, decided_by = ? WHERE id = ?")
				.params(approve ? "POSTED" : "REJECTED", caller.id(), id)
				.update();
			if (!approve) {
				journal.append(caller, new AdjustmentRejected(id), null);
				return adjustment(id, "").view();
			}
			var accounts = journal.lock(a.accountId());
			String currency = accounts.get(a.accountId()).currency();
			return journal.post(caller,
					new AdjustmentPosted(UUID.randomUUID(), id, a.accountId(),
							journal.systemAccount(AccountKind.ADJUSTMENTS, currency), currency, a.direction(), a.amount()),
					accounts, a.effectiveAt() == null ? null : a.effectiveAt().toInstant());
		});
	}

	/** Oldest first, so a second operator can find what needs a decision. */
	@Transactional(readOnly = true)
	public List<AdjustmentView> pendingAdjustments() {
		return db.sql("SELECT * FROM adjustments WHERE status = 'PENDING' ORDER BY requested_at LIMIT 100")
			.query(Adjustment.class)
			.list()
			.stream()
			.map(Adjustment::view)
			.toList();
	}

	/** Closes every day up to and including this one. */
	public String closePeriod(Client caller, String key, LocalDate day) {
		return journal.once(caller, key, List.of("closePeriod", day), () -> {
			// Waits for events in progress. See check_effective_time in the migration.
			db.sql("SELECT pg_advisory_xact_lock(1)").query(rs -> {
			});
			if (!day.isBefore(LocalDate.now(ZoneOffset.UTC))) {
				throw rejected("Only finished days can be closed");
			}
			boolean closed = db.sql("SELECT EXISTS (SELECT FROM period_closes WHERE closed_through >= ?)")
				.param(day)
				.query(Boolean.class)
				.single();
			if (closed) {
				throw rejected("Accounting period is closed");
			}
			var event = new PeriodClosed(day);
			long seq = journal.append(caller, event, null);
			db.sql("INSERT INTO period_closes (closed_through, event_seq) VALUES (?, ?)").params(day, seq).update();
			return event;
		});
	}

	private MoneyMoved transaction(UUID id) {
		return db.sql("""
				SELECT ev.seq, ev.type, ev.payload::text AS payload
				FROM transactions t JOIN events ev ON ev.seq = t.event_seq WHERE t.id = ?""")
			.param(id)
			.query(StoredEvent.class)
			.optional()
			.map(e -> (MoneyMoved) e.parse(json))
			.orElseThrow(() -> notFound("Transaction"));
	}

	private Corrected corrected(UUID id) {
		return db.sql("""
				SELECT EXISTS (SELECT FROM transactions WHERE reverses_id = :id) AS reversed,
				       (SELECT coalesce(sum(e.amount), 0)::bigint FROM transactions t
				        JOIN entries e ON e.transaction_id = t.id AND e.direction = 'DEBIT'
				        WHERE t.refunds_id = :id) AS refunded""").param("id", id).query(Corrected.class).single();
	}

	private Adjustment adjustment(UUID id, String lock) {
		return db.sql("SELECT * FROM adjustments WHERE id = ? " + lock)
			.param(id)
			.query(Adjustment.class)
			.optional()
			.orElseThrow(() -> notFound("Adjustment"));
	}
}
