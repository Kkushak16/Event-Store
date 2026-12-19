package dev.eventstore.ledger.store;

import java.util.List;

import dev.eventstore.ledger.domain.AccountKind;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class Reports {
	private final JdbcClient db;

	Reports(JdbcClient db) {
		this.db = db;
	}

	public record TrialBalanceLine(String currency, AccountKind kind, long accounts, String debits, String credits) {
	}

	/** What every kind of account received and gave. Per currency, total debits equal total credits. */
	@Transactional(readOnly = true)
	public List<TrialBalanceLine> trialBalance() {
		return db.sql("""
				SELECT a.currency, a.kind, count(DISTINCT a.id) AS accounts,
				       coalesce(sum(e.amount) FILTER (WHERE e.direction = 'DEBIT'), 0)::text AS debits,
				       coalesce(sum(e.amount) FILTER (WHERE e.direction = 'CREDIT'), 0)::text AS credits
				FROM entries e JOIN accounts a ON a.id = e.account_id
				GROUP BY a.currency, a.kind ORDER BY a.currency, a.kind""").query(TrialBalanceLine.class).list();
	}
}
