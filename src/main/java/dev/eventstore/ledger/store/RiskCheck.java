package dev.eventstore.ledger.store;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import dev.eventstore.ledger.domain.LedgerEvent.RiskChecked;
import dev.eventstore.ledger.domain.RiskFeatures;
import dev.eventstore.ledger.domain.RiskScorer;
import dev.eventstore.ledger.domain.RiskScorer.Assessment;
import dev.eventstore.ledger.domain.RiskScorer.Decision;
import dev.eventstore.ledger.domain.RulesScorer;
import dev.eventstore.ledger.store.Journal.Account;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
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

	// In memory with no input or output, so it cannot be slow: no payment ever goes unchecked.
	private static final RiskScorer FALLBACK = new RulesScorer();
	private static final Logger log = LoggerFactory.getLogger(RiskCheck.class);

	private final JdbcClient db;
	private final Journal journal;
	private final boolean enabled;
	private final RiskScorer scorer;
	private final Duration timeout;
	private final MeterRegistry meters;
	private final Timer scoring;
	private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();

	RiskCheck(JdbcClient db, Journal journal, @Value("${ledger.risk.enabled}") boolean enabled,
			@Value("${ledger.risk.timeout-ms}") long timeoutMs, @Value("${ledger.risk.scorer}") String version,
			ObjectProvider<RiskScorer> scorer, MeterRegistry meters) {
		this.db = db;
		this.journal = journal;
		this.enabled = enabled;
		// A scorer bean, as tests plug in, wins over the setting.
		this.scorer = scorer.getIfAvailable(() -> RiskScorers.get(version));
		this.timeout = Duration.ofMillis(timeoutMs);
		this.meters = meters;
		this.scoring = Timer.builder("ledger.risk.scoring")
			.description("Time to score one payment, waiting for a slow scorer included")
			.publishPercentileHistogram()
			.register(meters);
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
		RiskScorer used = scorer;
		Assessment assessment;
		// The scorer runs on its own thread, so a slow one can be abandoned at the deadline.
		Future<Assessment> running = threads.submit(() -> scorer.assess(features));
		try {
			assessment = running.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
		}
		catch (TimeoutException | ExecutionException | InterruptedException e) {
			running.cancel(true);
			if (e instanceof InterruptedException) {
				Thread.currentThread().interrupt();
			}
			log.warn("Scorer {} failed or took over {}, used {}: {}", scorer.version(), timeout, FALLBACK.version(),
					e.toString());
			used = FALLBACK;
			assessment = FALLBACK.assess(features);
		}
		long nanos = System.nanoTime() - started;
		boolean fallback = used != scorer;
		scoring.record(nanos, TimeUnit.NANOSECONDS);
		meters.counter("ledger.risk.decisions", "decision", assessment.decision().name(), "scorer", used.version(),
				"fallback", Boolean.toString(fallback)).increment();
		boolean blocked = assessment.decision() == Decision.BLOCK;
		var event = new RiskChecked(UUID.randomUUID(), subject, blocked ? null : subjectId, payer.id(), receiver.id(),
				payer.currency(), amount, assessment.decision(), assessment.score(), used.version(),
				assessment.reasons(), features, fallback, nanos / 1000);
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
