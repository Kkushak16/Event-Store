package dev.eventstore.ledger.store;

import static org.springframework.http.HttpStatus.BAD_REQUEST;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.eventstore.ledger.domain.AccountKind;
import dev.eventstore.ledger.domain.BalanceChange;
import dev.eventstore.ledger.domain.Fork;
import dev.eventstore.ledger.domain.LedgerEvent.RiskChecked;
import dev.eventstore.ledger.domain.RiskScorer;
import dev.eventstore.ledger.domain.RiskScorer.Decision;
import dev.eventstore.ledger.domain.RulesScorer;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/** Answers "what if" questions. Reads only, so real data cannot change. */
@Service
public class Forks {
	private static final int LISTED = 100;
	/** Scorers a fork can replay with. Each version always gives the same answers. */
	private static final Map<String, RiskScorer> SCORERS = Map.of("rules-1", RulesScorer.RULES_1, "rules-2",
			new RulesScorer());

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
			List<Difference> differences, long eventsRefused, List<Refused> refused,
			@JsonInclude(JsonInclude.Include.NON_NULL) ScorerReplay scorer) {
	}

	/**
	 * Every risk decision from the fork's start, scored again from its stored features by another scorer.
	 * Limit: a blocked payment never happened, so nothing shows whether it was really fraud. A payment that
	 * was later reversed or refunded is only a rough sign of fraud.
	 */
	public record ScorerReplay(String scorer, long checksReplayed, long decisionsChanged,
			long sameScorerMismatches, List<Transition> transitions, long newlyBlocked, long newlyBlockedLaterUndone,
			List<Change> changes) {
	}

	/** How many decisions moved from one value to another, and the money in those payments. */
	public record Transition(Decision real, Decision fork, long count, String amount) {
	}

	public record Change(UUID checkId, long eventSeq, String scorerVersion, Decision realDecision,
			Decision forkDecision, int realScore, int forkScore, String amount) {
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
	public ForkReport fork(Instant from, Integer merchantFeeBps, String scorer) {
		RiskScorer replayScorer = null;
		if (scorer != null) {
			replayScorer = SCORERS.get(scorer);
			if (replayScorer == null) {
				throw new ResponseStatusException(BAD_REQUEST, "Unknown scorer, known: " + new TreeSet<>(SCORERS.keySet()));
			}
		}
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
		return new ForkReport(from, merchantFeeBps, count[0], changed.size(), differences, count[1], refused,
				replayScorer == null ? null : replay(from, replayScorer));
	}

	private ScorerReplay replay(Instant from, RiskScorer scorer) {
		// Payments later reversed or refunded, by the id a risk check names: a transfer, or a captured hold.
		Set<String> undone = new HashSet<>(db.sql("""
				SELECT coalesce(e.payload ->> 'holdId', t.id::text)
				FROM transactions u
				JOIN transactions t ON t.id = coalesce(u.reverses_id, u.refunds_id)
				JOIN events e ON e.seq = t.event_seq""").query(String.class).list());
		var transitions = new TreeMap<String, long[]>(); // count, amount
		var changes = new ArrayList<Change>();
		long[] count = { 0, 0, 0, 0, 0 }; // replayed, changed, same scorer, newly blocked, of those undone
		try (var events = db.sql("""
				SELECT seq, type, payload::text AS payload, effective_at FROM events
				WHERE type = 'RiskChecked' AND effective_at >= ? ORDER BY seq""")
			.param(from.atOffset(ZoneOffset.UTC))
			.withFetchSize(1000)
			.query(TimedEvent.class)
			.stream()) {
			events.forEach(e -> {
				var real = (RiskChecked) new StoredEvent(e.seq(), e.type(), e.payload()).parse(json);
				var again = scorer.assess(real.features());
				count[0]++;
				if (again.decision() == real.decision()) {
					return;
				}
				count[1]++;
				if (real.scorerVersion().equals(scorer.version())) {
					count[2]++;
				}
				long[] t = transitions.computeIfAbsent(real.decision() + " " + again.decision(), k -> new long[2]);
				t[0]++;
				t[1] += real.amount();
				if (again.decision() == Decision.BLOCK) {
					count[3]++;
					if (real.subjectId() != null && undone.contains(real.subjectId().toString())) {
						count[4]++;
					}
				}
				if (changes.size() < LISTED) {
					changes.add(new Change(real.checkId(), e.seq(), real.scorerVersion(), real.decision(),
							again.decision(), real.score(), again.score(), "" + real.amount()));
				}
			});
		}
		var list = transitions.entrySet().stream().map(t -> {
			String[] decisions = t.getKey().split(" ");
			return new Transition(Decision.valueOf(decisions[0]), Decision.valueOf(decisions[1]), t.getValue()[0],
					"" + t.getValue()[1]);
		}).toList();
		return new ScorerReplay(scorer.version(), count[0], count[1], count[2], list, count[3], count[4], changes);
	}
}
