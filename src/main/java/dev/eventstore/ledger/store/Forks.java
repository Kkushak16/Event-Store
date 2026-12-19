package dev.eventstore.ledger.store;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

import dev.eventstore.ledger.domain.AccountKind;
import dev.eventstore.ledger.domain.BalanceChange;
import dev.eventstore.ledger.domain.Fork;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** Answers "what if" questions. Reads only, so real data cannot change. */
@Service
public class Forks {
	private static final int LISTED = 100;

	private final JdbcClient db;
	private final JsonMapper json;

	Forks(JdbcClient db, JsonMapper json) {
		this.db = db;
		this.json = json;
	}

	/**
	 * The lists hold at most 100 items: the largest differences, and the first refused events.
	 * The counts are always complete.
	 */
	public record ForkReport(Instant from, Integer merchantFeeBps, long eventsReplayed, long accountsChanged,
			List<Difference> differences, long eventsRefused, List<Refused> refused) {
	}

	public record Difference(UUID accountId, AccountKind kind, String currency, String realBalance, String forkBalance,
			String difference, String realHeld, String forkHeld) {
	}

	/** An event that could not have happened, for example because the merchant had less money. */
	public record Refused(long eventSeq, String type) {
	}

	private record TimedEvent(long seq, String type, String payload, OffsetDateTime effectiveAt) {
	}

	private record Stored(UUID accountId, AccountKind kind, String currency, long balance, long held) {
	}

	// shortcut: replays all events on every call, start from saved balances when this gets slow.
	@Transactional(isolation = Isolation.REPEATABLE_READ, readOnly = true)
	public ForkReport fork(Instant from, Integer merchantFeeBps) {
		var fork = new Fork(from, merchantFeeBps);
		var refused = new ArrayList<Refused>();
		long[] count = { 0, 0 }; // replayed, refused
		try (var events = db.sql("SELECT seq, type, payload::text AS payload, effective_at FROM events ORDER BY seq")
			.withFetchSize(1000)
			.query(TimedEvent.class)
			.stream()) {
			events.forEach(e -> {
				count[0]++;
				if (!fork.replay(new StoredEvent(e.seq(), e.type(), e.payload()).parse(json), e.effectiveAt().toInstant())
						&& ++count[1] <= LISTED) {
					refused.add(new Refused(e.seq(), e.type()));
				}
			});
		}
		// Compared with the stored balances and not with a second replay, so a replay bug would show.
		List<Stored> changed = db.sql("""
				SELECT a.id AS account_id, a.kind, a.currency, b.balance, b.held
				FROM accounts a JOIN account_balances b ON b.account_id = a.id""")
			.query(Stored.class)
			.list()
			.stream()
			.filter(a -> !fork.balances().get(a.accountId()).equals(new BalanceChange(a.balance(), a.held())))
			.sorted(Comparator.comparingLong((Stored a) -> -Math.abs(fork.balances().get(a.accountId()).balance() - a.balance())))
			.toList();
		var differences = changed.stream().limit(LISTED).map(a -> {
			BalanceChange f = fork.balances().get(a.accountId());
			return new Difference(a.accountId(), a.kind(), a.currency(), "" + a.balance(), "" + f.balance(),
					"" + (f.balance() - a.balance()), "" + a.held(), "" + f.held());
		}).toList();
		return new ForkReport(from, merchantFeeBps, count[0], changed.size(), differences, count[1], refused);
	}
}
