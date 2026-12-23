package dev.eventstore.ledger.store;

import static org.springframework.http.HttpStatus.NOT_FOUND;
import static org.springframework.http.HttpStatus.UNPROCESSABLE_CONTENT;

import java.sql.SQLException;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import dev.eventstore.ledger.domain.AccountKind;
import dev.eventstore.ledger.domain.AccountStatus;
import dev.eventstore.ledger.domain.BalanceChange;
import dev.eventstore.ledger.domain.LedgerEvent;
import dev.eventstore.ledger.domain.LedgerEvent.HoldChanged;
import dev.eventstore.ledger.domain.LedgerEvent.HoldPlaced;
import dev.eventstore.ledger.domain.LedgerEvent.MoneyMoved;
import dev.eventstore.ledger.domain.LedgerEvent.RefundPosted;
import dev.eventstore.ledger.domain.LedgerEvent.TransactionReversed;
import dev.eventstore.ledger.domain.Posting;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/**
 * The only code that writes events, entries and balances. Every write is one database transaction,
 * so a crash leaves all of it or none of it. Callers lock accounts, check their own rules, then record.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY, noRollbackFor = RiskBlocked.class)
class Journal {
	/** The usual status of a reply; the API turns it into 201 for writes. */
	static final int OK = 200;
	static final int ACCEPTED = 202;
	private static final String ACCOUNT = """
			SELECT a.id, a.kind, a.currency, b.status, a.owner_id, b.balance, b.held, b.min_balance
			FROM accounts a JOIN account_balances b ON b.account_id = a.id
			""";

	private final JdbcClient db;
	private final JsonMapper json;

	Journal(JdbcClient db, JsonMapper json) {
		this.db = db;
		this.json = json;
	}

	record Account(UUID id, AccountKind kind, String currency, AccountStatus status, UUID ownerId, long balance,
			long held, Long minBalance) {

		void requireActive() {
			if (status != AccountStatus.ACTIVE) {
				throw rejected("Account is " + status.name().toLowerCase());
			}
		}
	}

	/**
	 * Runs the work at most once per key. A concurrent duplicate blocks on the primary key until the
	 * first request commits. A rejected request rolls the key back too, so a retry is checked again. A risk
	 * block is the exception: it commits, and a retry gets the same block.
	 */
	String once(Client caller, String key, List<?> request, Supplier<?> work) {
		return reply(caller, key, request, work).body();
	}

	/** A response and its HTTP status. */
	public record Reply(String body, int status) {
	}

	/** Wraps a result that is accepted but not finished, such as a transfer held for review: HTTP 202. */
	record Accepted(Object body) {
	}

	/** Like once, for work that can answer with another status than the usual one. */
	Reply reply(Client caller, String key, List<?> request, Supplier<?> work) {
		byte[] hash = Hash.sha256(json.writeValueAsString(request));
		int inserted = db.sql("""
				INSERT INTO idempotency_keys (client_id, key, request_hash) VALUES (?, ?, ?)
				ON CONFLICT DO NOTHING""").params(caller.id(), key, hash).update();
		if (inserted == 0) {
			record Saved(byte[] requestHash, String response, Integer responseStatus) {
			}
			var saved = db.sql("""
					SELECT request_hash, response, response_status FROM idempotency_keys
					WHERE client_id = ? AND key = ?""")
				.params(caller.id(), key)
				.query(Saved.class)
				.single();
			if (!Arrays.equals(saved.requestHash(), hash)) {
				throw rejected("Idempotency-Key was already used for a different request");
			}
			if (saved.responseStatus() != null && saved.responseStatus() == RiskBlocked.STATUS) {
				throw new RiskBlocked(json.readValue(saved.response(), RiskBlocked.Block.class));
			}
			return new Reply(saved.response(), saved.responseStatus() == null ? OK : saved.responseStatus());
		}
		Object result;
		try {
			result = work.get();
		}
		catch (RiskBlocked e) {
			db.sql("UPDATE idempotency_keys SET response = ?, response_status = ? WHERE client_id = ? AND key = ?")
				.params(json.writeValueAsString(e.block()), RiskBlocked.STATUS, caller.id(), key)
				.update();
			throw e;
		}
		Integer status = result instanceof Accepted ? ACCEPTED : null;
		String response = json.writeValueAsString(result instanceof Accepted a ? a.body() : result);
		db.sql("UPDATE idempotency_keys SET response = ?, response_status = ? WHERE client_id = ? AND key = ?")
			.params(response, status, caller.id(), key)
			.update();
		return new Reply(response, status == null ? OK : status);
	}

	/**
	 * Reserves money for the receiver. Both accounts must already be locked.
	 *
	 * @return when the hold expires
	 */
	Instant placeHold(Client caller, UUID holdId, Map<UUID, Account> accounts, UUID fromId, UUID toId, long amount,
			Duration lifetime) {
		Account from = accounts.get(fromId);
		Account to = accounts.get(toId);
		from.requireActive();
		if (to.status() == AccountStatus.CLOSED) {
			throw rejected("Account is closed");
		}
		// PostgreSQL keeps microseconds, so the event and the table must not differ in nanoseconds.
		Instant expiresAt = Instant.now().plus(lifetime).truncatedTo(ChronoUnit.MICROS);
		record(caller, new HoldPlaced(holdId, from.id(), to.id(), to.currency(), amount, expiresAt), accounts, null);
		db.sql("""
				INSERT INTO holds (id, from_account_id, to_account_id, currency, amount, expires_at)
				VALUES (?, ?, ?, ?, ?, ?)""")
			.params(holdId, from.id(), to.id(), to.currency(), amount, expiresAt.atOffset(ZoneOffset.UTC))
			.update();
		return expiresAt;
	}

	/**
	 * Locks customer accounts in ID order, which prevents deadlocks. After a wait, PostgreSQL returns the
	 * latest values of the locked table only, so everything that can change must be in account_balances.
	 */
	Map<UUID, Account> lock(UUID... ids) {
		return db.sql(ACCOUNT + "WHERE a.id IN (:ids) AND b.min_balance IS NOT NULL ORDER BY a.id FOR UPDATE OF b")
			.param("ids", List.of(ids))
			.query(Account.class)
			.list()
			.stream()
			.collect(Collectors.toMap(Account::id, Function.identity()));
	}

	/** Saves the event and everything derived from it. The customer accounts must already be locked. */
	TransactionView post(Client caller, MoneyMoved event, Map<UUID, Account> accounts, Instant effectiveAt) {
		record(caller, event, accounts, effectiveAt);
		return new TransactionView(event.transactionId(), event.getClass().getSimpleName(), event.currency(),
				Long.toString(event.amount()), Long.toString(event.fee()));
	}

	void record(Client caller, LedgerEvent event, Map<UUID, Account> accounts, Instant effectiveAt) {
		var changes = event.changes(id -> accounts.computeIfAbsent(id, this::find).kind());
		changes.forEach((id, change) -> {
			Account a = accounts.get(id);
			if (a.status() == AccountStatus.CLOSED) {
				throw rejected("Account is closed");
			}
			BalanceChange after;
			try {
				after = new BalanceChange(a.balance(), a.held()).plus(change);
			}
			catch (ArithmeticException e) {
				throw rejected("The balance would be too large");
			}
			if (!after.covers(a.minBalance())) {
				throw rejected("Insufficient funds");
			}
		});
		// The event gets its number while customer accounts are locked, so event order matches balance
		// order for them.
		long seq = append(caller, event, effectiveAt);
		if (event instanceof MoneyMoved m) {
			insertTransaction(m, seq);
		}
		tellOwners(seq, accounts.keySet(), event instanceof HoldChanged h ? h.holdId() : null);
		// System accounts are shared by everyone and have no minimum to check, so they are updated last
		// to hold their lock briefly. Their events may apply out of order, hence greatest().
		changes.entrySet()
			.stream()
			.sorted(Comparator.comparing(c -> !accounts.get(c.getKey()).kind().isCustomer()))
			.forEach(c -> db.sql("""
					UPDATE account_balances
					SET balance = balance + ?, held = held + ?, last_event_seq = greatest(last_event_seq, ?)
					WHERE account_id = ?""")
				.params(c.getValue().balance(), c.getValue().held(), seq, c.getKey())
				.update());
	}

	/**
	 * Queues a webhook message for the owners of these accounts, in the same transaction as the event. The
	 * receiver of a hold is told too, even when only the payer's account changes.
	 */
	void tellOwners(long seq, Collection<UUID> accounts, UUID hold) {
		db.sql("""
				INSERT INTO webhook_deliveries (webhook_id, event_seq)
				SELECT DISTINCT w.id, :seq FROM accounts a JOIN webhooks w ON w.client_id = a.owner_id
				WHERE w.deleted_at IS NULL AND a.id IN (
				    SELECT unnest(:accounts::uuid[]) UNION ALL SELECT to_account_id FROM holds WHERE id = :hold::uuid)""")
			.param("seq", seq)
			.param("accounts", accounts.toArray(UUID[]::new), Types.ARRAY)
			.param("hold", hold)
			.update();
	}

	private void insertTransaction(MoneyMoved event, long seq) {
		db.sql("INSERT INTO transactions (id, event_seq, reverses_id, refunds_id) VALUES (?, ?, ?::uuid, ?::uuid)")
			.params(Arrays.asList(event.transactionId(), seq,
					event instanceof TransactionReversed r ? r.originalId() : null,
					event instanceof RefundPosted r ? r.originalId() : null))
			.update();
		for (Posting p : event.postings()) {
			db.sql("""
					INSERT INTO entries (transaction_id, account_id, currency, direction, amount)
					VALUES (?, ?, ?, ?, ?)""")
				.params(event.transactionId(), p.accountId(), event.currency(), p.direction().name(), p.amount())
				.update();
		}
	}

	/** A null caller means the system itself. A null effective time means now. */
	long append(Client caller, LedgerEvent event, Instant effectiveAt) {
		try {
			return db.sql("""
					INSERT INTO events (type, payload, actor_id, effective_at)
					VALUES (?, ?::jsonb, ?::uuid, coalesce(?::timestamptz, now())) RETURNING seq""")
				.params(Arrays.asList(event.getClass().getSimpleName(), json.writeValueAsString(event),
						caller == null ? null : caller.id(),
						effectiveAt == null ? null : effectiveAt.atOffset(ZoneOffset.UTC)))
				.query(Long.class)
				.single();
		}
		catch (DataAccessException e) {
			// Raised by the check_effective_time trigger.
			String state = e.getMostSpecificCause() instanceof SQLException sql ? sql.getSQLState() : null;
			if ("LG001".equals(state)) {
				throw rejected("Effective time is in the future");
			}
			if ("LG002".equals(state)) {
				throw rejected("Accounting period is closed");
			}
			throw e;
		}
	}

	Account find(UUID id) {
		return db.sql(ACCOUNT + "WHERE a.id = ?")
			.param(id)
			.query(Account.class)
			.optional()
			.orElseThrow(() -> notFound("Account"));
	}

	Account customerAccount(UUID id) {
		Account a = find(id);
		if (!a.kind().isCustomer()) {
			throw notFound("Account");
		}
		return a;
	}

	UUID systemAccount(AccountKind kind, String currency) {
		return db.sql("SELECT id FROM accounts WHERE kind = ? AND currency = ? AND owner_id IS NULL")
			.params(kind.name(), currency)
			.query(UUID.class)
			.single();
	}

	/** Also used for other people's data, so a caller cannot find out which IDs exist. */
	static ResponseStatusException notFound(String what) {
		return new ResponseStatusException(NOT_FOUND, what + " not found");
	}

	static ResponseStatusException rejected(String reason) {
		return new ResponseStatusException(UNPROCESSABLE_CONTENT, reason);
	}
}
