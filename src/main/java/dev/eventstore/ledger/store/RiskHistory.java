package dev.eventstore.ledger.store;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import dev.eventstore.ledger.domain.LedgerEvent.RiskChecked;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** What the risk check decided, for operators. Reasons live only in the events, so each row reads its event. */
@Service
@Transactional(readOnly = true)
public class RiskHistory {
	private final JdbcClient db;
	private final JsonMapper json;

	RiskHistory(JdbcClient db, JsonMapper json) {
		this.db = db;
		this.json = json;
	}

	private record Row(long seq, String type, String payload, OffsetDateTime at) {
		RiskChecked check(JsonMapper json) {
			return (RiskChecked) new StoredEvent(seq, type, payload).parse(json);
		}
	}

	public record ReviewView(long seq, UUID holdId, String subject, UUID fromAccountId, UUID toAccountId,
			String currency, String amount, int score, List<String> reasons, String scorerVersion,
			OffsetDateTime expiresAt) {
	}

	public record CheckView(long seq, UUID checkId, String subject, UUID subjectId, UUID receiverAccountId,
			String currency, String amount, String decision, int score, List<String> reasons, String scorerVersion,
			boolean fallback, OffsetDateTime checkedAt) {
	}

	/** Payments waiting for an operator, oldest first, 50 after the given event. Expired ones can no longer wait. */
	public List<ReviewView> waiting(long after) {
		return db.sql("""
				SELECT e.seq, e.type, e.payload::text AS payload, h.expires_at AS at
				FROM holds h
				JOIN risk_checks r ON r.subject_id = h.id AND r.decision = 'REVIEW'
				JOIN events e ON e.seq = r.event_seq
				LEFT JOIN risk_reviews v ON v.check_id = r.id
				WHERE h.status = 'PLACED' AND h.expires_at > clock_timestamp() AND v.check_id IS NULL AND r.event_seq > ?
				ORDER BY r.event_seq LIMIT 50""")
			.param(after)
			.query(Row.class)
			.list()
			.stream()
			.map(row -> {
				RiskChecked c = row.check(json);
				return new ReviewView(row.seq(), c.subjectId(), c.subject().name(), c.payerAccountId(),
						c.receiverAccountId(), c.currency(), Long.toString(c.amount()), c.score(), c.reasons(),
						c.scorerVersion(), row.at());
			})
			.toList();
	}

	/** Decisions on payments from an account, newest first, 50 before the given event. */
	public List<CheckView> forPayer(UUID account, long before) {
		return db.sql("""
				SELECT e.seq, e.type, e.payload::text AS payload, r.checked_at AS at
				FROM risk_checks r JOIN events e ON e.seq = r.event_seq
				WHERE r.payer_account_id = ? AND r.event_seq < ?
				ORDER BY r.event_seq DESC LIMIT 50""")
			.params(account, before)
			.query(Row.class)
			.list()
			.stream()
			.map(row -> {
				RiskChecked c = row.check(json);
				return new CheckView(row.seq(), c.checkId(), c.subject().name(), c.subjectId(), c.receiverAccountId(),
						c.currency(), Long.toString(c.amount()), c.decision().name(), c.score(), c.reasons(),
						c.scorerVersion(), c.fallback(), row.at());
			})
			.toList();
	}
}
