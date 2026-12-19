package dev.eventstore.ledger.store;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import dev.eventstore.ledger.domain.Direction;
import dev.eventstore.ledger.domain.LedgerEvent.MoneyMoved;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** Shows why a balance is what it is, one step per entry. */
@Service
public class Explanations {
	private static final int PAGE_SIZE = 50;

	private final JdbcClient db;
	private final JsonMapper json;
	private final Ledger ledger;

	Explanations(JdbcClient db, JsonMapper json, Ledger ledger) {
		this.db = db;
		this.json = json;
		this.ledger = ledger;
	}

	/**
	 * Newest recorded step first. The balance is the sum of all steps, and balanceAfter of the first one.
	 * Open holds are shown for the current balance only. Pass nextBefore as ?before= to get the next page.
	 */
	public record Explanation(UUID accountId, String currency, String balance, Instant asOf, Instant knownAt,
			List<Step> steps, Long nextBefore, List<OpenHold> openHolds) {
	}

	/**
	 * Amount and fee are those of the whole transaction. Corrects is the transaction that this one reverses
	 * or refunds. RecordedLate means that the ledger learned about it on a later day than it happened.
	 */
	public record Step(long entryId, long eventSeq, UUID transactionId, String type, String change, String balanceAfter,
			String amount, String fee, UUID corrects, OffsetDateTime effectiveAt, OffsetDateTime recordedAt,
			boolean recordedLate) {
	}

	public record OpenHold(UUID holdId, UUID toAccountId, String amount, OffsetDateTime expiresAt) {
	}

	private record Row(long id, long seq, UUID transactionId, String type, String payload, long change,
			long balanceAfter, UUID corrects, OffsetDateTime effectiveAt, OffsetDateTime recordedAt,
			boolean recordedLate) {
	}

	// shortcut: adds up every entry of the account, see Ledger.balanceAt.
	@Transactional(isolation = Isolation.REPEATABLE_READ, readOnly = true)
	public Explanation explain(Client caller, UUID id, Instant asOf, Instant knownAt, long before) {
		var account = ledger.readable(caller, id);
		var all = db.sql("""
				WITH steps AS (
				    SELECT e.id, ev.seq, t.id AS transaction_id, ev.type, ev.payload::text AS payload, e.change,
				           (sum(e.change) OVER (ORDER BY e.id))::bigint AS balance_after,
				           coalesce(t.reverses_id, t.refunds_id) AS corrects, ev.effective_at, ev.recorded_at,
				           (ev.effective_at AT TIME ZONE 'UTC')::date < (ev.recorded_at AT TIME ZONE 'UTC')::date
				               AS recorded_late
				    FROM (SELECT *, CASE direction WHEN 'DEBIT' THEN :debit ELSE -:debit END * amount AS change
				          FROM entries WHERE account_id = :id) e
				    JOIN transactions t ON t.id = e.transaction_id
				    JOIN events ev ON ev.seq = t.event_seq
				    WHERE (:asOf::timestamptz IS NULL OR ev.effective_at <= :asOf::timestamptz)
				      AND (:knownAt::timestamptz IS NULL OR ev.recorded_at <= :knownAt::timestamptz)
				)
				(SELECT * FROM steps ORDER BY id DESC LIMIT 1)
				UNION ALL
				(SELECT * FROM steps WHERE id < :before ORDER BY id DESC LIMIT :size)""")
			.param("id", id)
			.param("debit", account.kind().change(Direction.DEBIT, 1))
			.param("asOf", asOf == null ? null : asOf.atOffset(ZoneOffset.UTC))
			.param("knownAt", knownAt == null ? null : knownAt.atOffset(ZoneOffset.UTC))
			.param("before", before)
			.param("size", PAGE_SIZE)
			.query(Row.class)
			.list();
		// The first row is always the newest step, whatever the page, because it has the final balance.
		long balance = all.isEmpty() ? 0 : all.getFirst().balanceAfter();
		var steps = all.stream().skip(1).map(this::step).toList();
		var holds = asOf != null || knownAt != null ? null : db.sql("""
				SELECT id AS hold_id, to_account_id, amount::text AS amount, expires_at FROM holds
				WHERE from_account_id = ? AND status = 'PLACED' ORDER BY expires_at""").param(id).query(OpenHold.class).list();
		return new Explanation(id, account.currency(), Long.toString(balance), asOf, knownAt, steps,
				steps.size() < PAGE_SIZE ? null : steps.getLast().entryId(), holds);
	}

	private Step step(Row r) {
		var event = (MoneyMoved) new StoredEvent(r.seq(), r.type(), r.payload()).parse(json);
		return new Step(r.id(), r.seq(), r.transactionId(), r.type(), Long.toString(r.change()),
				Long.toString(r.balanceAfter()), Long.toString(event.amount()), Long.toString(event.fee()), r.corrects(),
				r.effectiveAt(), r.recordedAt(), r.recordedLate());
	}
}
