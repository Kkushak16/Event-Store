package dev.eventstore.ledger.store;

import java.util.UUID;

import dev.eventstore.ledger.domain.LedgerEvent.RiskChecked;
import dev.eventstore.ledger.domain.RiskFeatures;
import dev.eventstore.ledger.domain.RiskScorer;
import dev.eventstore.ledger.domain.RiskScorer.Decision;
import dev.eventstore.ledger.domain.RulesScorer;
import dev.eventstore.ledger.store.Journal.Account;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Scores money leaving a customer and records the decision. The scorer only advises: an allowed payment
 * still goes through all of the ledger's own checks, and can still be refused.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY, noRollbackFor = RiskBlocked.class)
class RiskCheck {
	// Only what was recorded before this transaction started counts, so the features never see the future.
	// shortcut: reads all of one account's entries for the receiver and median checks; fine for small
	// histories, add a summary table when accounts get thousands of payments.
	private static final String FEATURES = """
			SELECT r.attempts10m, r.attempt_total10m, r.attempts24h, r.attempt_total24h,
			    NOT EXISTS (SELECT FROM entries d JOIN entries c ON c.transaction_id = d.transaction_id
			                WHERE d.account_id = :payer AND d.direction = 'DEBIT'
			                  AND c.account_id = :receiver AND c.direction = 'CREDIT') AS new_receiver,
			    coalesce((SELECT percentile_disc(0.5) WITHIN GROUP (ORDER BY d.amount)
			              FROM entries d
			              JOIN transactions t ON t.id = d.transaction_id
			              JOIN events e ON e.seq = t.event_seq
			              WHERE d.account_id = :payer AND d.direction = 'DEBIT'
			                AND e.type IN ('TransferPosted', 'HoldCaptured')
			                AND e.recorded_at > now() - interval '30 days'), 0) AS median30d,
			    (SELECT floor(extract(epoch FROM now() - recorded_at) / 60)::bigint FROM events
			     WHERE type = 'AccountOpened' AND payload ->> 'accountId' = :payer::text) AS payer_age,
			    (SELECT floor(extract(epoch FROM now() - recorded_at) / 60)::bigint FROM events
			     WHERE type = 'AccountOpened' AND payload ->> 'accountId' = :receiver::text) AS receiver_age
			FROM (SELECT count(*) FILTER (WHERE checked_at > now() - interval '10 minutes') AS attempts10m,
			             coalesce(sum(amount) FILTER (WHERE checked_at > now() - interval '10 minutes'), 0)
			                 AS attempt_total10m,
			             count(*) AS attempts24h,
			             coalesce(sum(amount), 0) AS attempt_total24h
			      FROM risk_checks
			      WHERE payer_account_id = :payer AND checked_at > now() - interval '24 hours') r""";

	private final JdbcClient db;
	private final Journal journal;
	private final boolean enabled;
	private final RiskScorer scorer = new RulesScorer();

	RiskCheck(JdbcClient db, Journal journal, @Value("${ledger.risk.enabled}") boolean enabled) {
		this.db = db;
		this.journal = journal;
		this.enabled = enabled;
	}

	/**
	 * Call before taking any account lock: a slow scorer must never hold up other payments to the same
	 * merchant. Records the decision in this transaction. A block is committed, then thrown.
	 *
	 * @return the recorded decision, or null when the check is switched off
	 */
	RiskChecked check(Client caller, RiskChecked.Subject subject, UUID subjectId, UUID payerId, Account receiver,
			long amount) {
		if (!enabled) {
			return null;
		}
		// Read without a lock, so it can be a moment old. The ledger checks the real balance under the lock.
		Account payer = journal.find(payerId);
		RiskFeatures features = features(payer, receiver, amount);
		long started = System.nanoTime();
		var assessment = scorer.assess(features);
		long micros = (System.nanoTime() - started) / 1000;
		boolean blocked = assessment.decision() == Decision.BLOCK;
		var event = new RiskChecked(UUID.randomUUID(), subject, blocked ? null : subjectId, payer.id(), receiver.id(),
				payer.currency(), amount, assessment.decision(), assessment.score(), scorer.version(),
				assessment.reasons(), features, false, micros);
		long seq = journal.append(caller, event, null);
		db.sql("""
				INSERT INTO risk_checks (id, event_seq, payer_account_id, receiver_account_id, amount, decision, score,
				                         scorer_version, subject, subject_id)
				VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")
			.params(event.checkId(), seq, payer.id(), receiver.id(), amount, event.decision().name(), event.score(),
					event.scorerVersion(), event.subject().name(), event.subjectId())
			.update();
		if (blocked) {
			throw new RiskBlocked(new RiskBlocked.Block(event.checkId(), event.score(), event.reasons()));
		}
		return event;
	}

	private RiskFeatures features(Account payer, Account receiver, long amount) {
		return db.sql(FEATURES)
			.param("payer", payer.id())
			.param("receiver", receiver.id())
			.query((rs, n) -> new RiskFeatures(amount, payer.balance() - payer.held(), rs.getLong("payer_age"),
					rs.getLong("receiver_age"), rs.getLong("attempts10m"), rs.getLong("attempt_total10m"),
					rs.getLong("attempts24h"), rs.getLong("attempt_total24h"), rs.getBoolean("new_receiver"),
					rs.getLong("median30d")))
			.single();
	}
}
