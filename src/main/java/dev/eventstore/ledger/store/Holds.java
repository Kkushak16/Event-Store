package dev.eventstore.ledger.store;

import static dev.eventstore.ledger.store.Journal.notFound;
import static dev.eventstore.ledger.store.Journal.rejected;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.eventstore.ledger.domain.AccountStatus;
import dev.eventstore.ledger.domain.LedgerEvent.HoldCaptured;
import dev.eventstore.ledger.domain.LedgerEvent.HoldExpired;
import dev.eventstore.ledger.domain.LedgerEvent.HoldPlaced;
import dev.eventstore.ledger.domain.LedgerEvent.HoldVoided;
import dev.eventstore.ledger.domain.LedgerEvent.RiskChecked;
import dev.eventstore.ledger.store.Client.Role;
import dev.eventstore.ledger.store.TransactionView.RiskView;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Reserves money now and moves it later, like a card payment. The payer's account lock also protects
 * the payer's holds: every status change takes it first.
 */
@Service
@Transactional
public class Holds {
	private static final String HOLD = """
			SELECT id, from_account_id, to_account_id, currency, amount, status, expires_at,
			       expires_at <= clock_timestamp() AS overdue
			FROM holds
			""";

	private final JdbcClient db;
	private final Journal journal;
	private final Ledger ledger;
	private final RiskCheck risk;

	Holds(JdbcClient db, Journal journal, Ledger ledger, RiskCheck risk) {
		this.db = db;
		this.journal = journal;
		this.ledger = ledger;
		this.risk = risk;
	}

	public record HoldView(UUID holdId, String status, UUID fromAccountId, UUID toAccountId, String currency,
			String amount, OffsetDateTime expiresAt, @JsonInclude(JsonInclude.Include.NON_NULL) RiskView risk) {
	}

	private record Hold(UUID id, UUID fromAccountId, UUID toAccountId, String currency, long amount, String status,
			OffsetDateTime expiresAt, boolean overdue) {

		HoldView view() {
			return view(null);
		}

		HoldView view(RiskChecked risk) {
			return new HoldView(id, status, fromAccountId, toAccountId, currency, Long.toString(amount), expiresAt,
					RiskView.of(risk));
		}

		void requirePlaced() {
			if (!status.equals("PLACED")) {
				throw rejected("Hold is already " + status.toLowerCase());
			}
		}
	}

	@Transactional(noRollbackFor = RiskBlocked.class)
	public String place(Client caller, String key, UUID from, UUID to, long amount, Duration lifetime) {
		return journal.once(caller, key, List.of("placeHold", from, to, amount, lifetime), () -> {
			var receiver = ledger.receiverFor(caller, from, to);
			UUID holdId = UUID.randomUUID();
			RiskChecked check = risk.check(caller, RiskChecked.Subject.HOLD, holdId, from, receiver, amount);
			var accounts = journal.lock(from, to);
			accounts.get(from).requireActive();
			if (accounts.get(to).status() == AccountStatus.CLOSED) {
				throw rejected("Account is closed");
			}
			// PostgreSQL keeps microseconds, so the event and the table must not differ in nanoseconds.
			Instant expiresAt = Instant.now().plus(lifetime).truncatedTo(ChronoUnit.MICROS);
			var event = new HoldPlaced(holdId, from, to, receiver.currency(), amount, expiresAt);
			journal.record(caller, event, accounts, null);
			db.sql("""
					INSERT INTO holds (id, from_account_id, to_account_id, currency, amount, expires_at)
					VALUES (?, ?, ?, ?, ?, ?)""")
				.params(event.holdId(), from, to, receiver.currency(), amount, expiresAt.atOffset(ZoneOffset.UTC))
				.update();
			return find(event.holdId()).view(check);
		});
	}

	/** Only the receiver can capture. A null amount means all of it; the rest is released. */
	public String capture(Client caller, String key, UUID id, Long requested) {
		return journal.once(caller, key, Arrays.asList("captureHold", id, requested), () -> {
			Hold hold = find(id);
			var receiver = journal.find(hold.toAccountId());
			if (!caller.id().equals(receiver.ownerId())) {
				throw notFound("Hold");
			}
			var accounts = journal.lock(hold.fromAccountId(), hold.toAccountId());
			hold = find(id);
			hold.requirePlaced();
			if (hold.overdue()) {
				throw rejected("Hold has expired");
			}
			long amount = requested == null ? hold.amount() : requested;
			if (amount > hold.amount()) {
				throw rejected("Amount is more than the hold");
			}
			var result = journal.post(caller,
					new HoldCaptured(UUID.randomUUID(), id, hold.fromAccountId(), hold.toAccountId(),
							ledger.feeAccount(receiver), hold.currency(), hold.amount(), amount, ledger.feeBps(receiver)),
					accounts, null);
			setStatus(id, "CAPTURED");
			return result;
		});
	}

	/** The receiver or an operator can release the money. The payer cannot, or the hold would mean nothing. */
	public String cancel(Client caller, String key, UUID id) {
		return journal.once(caller, key, List.of("voidHold", id), () -> {
			Hold hold = find(id);
			if (caller.role() != Role.OPERATOR && !caller.id().equals(journal.find(hold.toAccountId()).ownerId())) {
				throw notFound("Hold");
			}
			var accounts = journal.lock(hold.fromAccountId());
			find(id).requirePlaced();
			journal.record(caller, new HoldVoided(id, hold.fromAccountId(), hold.amount()), accounts, null);
			setStatus(id, "VOIDED");
			return find(id).view();
		});
	}

	/** Two servers may try the same hold. The second one waits for the lock and then finds nothing to do. */
	public void expire(UUID id) {
		Hold hold = find(id);
		var accounts = journal.lock(hold.fromAccountId());
		if (find(id).status().equals("PLACED")) {
			journal.record(null, new HoldExpired(id, hold.fromAccountId(), hold.amount()), accounts, null);
			setStatus(id, "EXPIRED");
		}
	}

	@Transactional(readOnly = true)
	public List<UUID> overdue() {
		return db.sql("SELECT id FROM holds WHERE status = 'PLACED' AND expires_at <= now() ORDER BY expires_at LIMIT 100")
			.query(UUID.class)
			.list();
	}

	@Transactional(readOnly = true)
	public HoldView hold(Client caller, UUID id) {
		Hold hold = find(id);
		if (caller.role() == Role.CLIENT && !caller.id().equals(journal.find(hold.fromAccountId()).ownerId())
				&& !caller.id().equals(journal.find(hold.toAccountId()).ownerId())) {
			throw notFound("Hold");
		}
		return hold.view();
	}

	/** Open holds first, then the others. */
	@Transactional(readOnly = true)
	public List<HoldView> forAccount(Client caller, UUID account) {
		ledger.readable(caller, account);
		return db.sql(HOLD + "WHERE ? IN (from_account_id, to_account_id) ORDER BY status = 'PLACED' DESC, expires_at DESC LIMIT 50")
			.param(account)
			.query(Hold.class)
			.list()
			.stream()
			.map(Hold::view)
			.toList();
	}

	private Hold find(UUID id) {
		return db.sql(HOLD + "WHERE id = ?").param(id).query(Hold.class).optional().orElseThrow(() -> notFound("Hold"));
	}

	private void setStatus(UUID id, String status) {
		db.sql("UPDATE holds SET status = ? WHERE id = ?").params(status, id).update();
	}
}
