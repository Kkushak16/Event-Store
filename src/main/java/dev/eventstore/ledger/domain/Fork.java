package dev.eventstore.ledger.domain;

import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import dev.eventstore.ledger.domain.LedgerEvent.AccountStatusChanged;
import dev.eventstore.ledger.domain.LedgerEvent.HoldCaptured;
import dev.eventstore.ledger.domain.LedgerEvent.HoldChanged;
import dev.eventstore.ledger.domain.LedgerEvent.HoldPlaced;
import dev.eventstore.ledger.domain.LedgerEvent.MoneyMoved;
import dev.eventstore.ledger.domain.LedgerEvent.Payment;
import dev.eventstore.ledger.domain.LedgerEvent.RefundPosted;
import dev.eventstore.ledger.domain.LedgerEvent.TransactionReversed;
import dev.eventstore.ledger.domain.LedgerEvent.TransferPosted;

/**
 * Replays real history as if merchants had paid a different fee from some moment on. An event that the
 * ledger would have refused in that history is left out, together with the events that depend on it.
 */
public class Fork {
	private final Instant from;
	private final Integer merchantFeeBps;
	private final Replay replay = new Replay();
	private final Map<UUID, Payment> changedPayments = new HashMap<>();
	/** Transactions and holds that never happened in this history. */
	private final Set<UUID> refused = new HashSet<>();

	/** A null fee keeps the real one, which must give exactly the real balances. */
	public Fork(Instant from, Integer merchantFeeBps) {
		this.from = from;
		this.merchantFeeBps = merchantFeeBps;
	}

	/** Returns false when the event could not have happened under the new rules. */
	public boolean replay(LedgerEvent real, Instant effectiveAt) {
		LedgerEvent event = underNewRules(real, effectiveAt);
		if (dependsOnRefused(event) || !allowed(event)) {
			if (event instanceof MoneyMoved m) {
				refused.add(m.transactionId());
			}
			if (event instanceof HoldPlaced h) {
				refused.add(h.holdId());
			}
			return false;
		}
		replay.apply(event);
		return true;
	}

	public Map<UUID, BalanceChange> balances() {
		return replay.balances();
	}

	private LedgerEvent underNewRules(LedgerEvent event, Instant effectiveAt) {
		if (event instanceof TransactionReversed r && changedPayments.get(r.originalId()) instanceof Payment original) {
			return new TransactionReversed(r.transactionId(), r.originalId(), r.currency(),
					TransactionReversed.of(original).postings());
		}
		if (!(event instanceof Payment real) || merchantFeeBps == null || effectiveAt.isBefore(from)
				|| replay.accounts().get(real.toAccountId()).kind() != AccountKind.MERCHANT) {
			return event;
		}
		Payment payment = switch (real) {
			case TransferPosted t -> new TransferPosted(t.transactionId(), t.fromAccountId(), t.toAccountId(),
					t.feeAccountId(), t.currency(), t.amount(), merchantFeeBps);
			case HoldCaptured c -> new HoldCaptured(c.transactionId(), c.holdId(), c.fromAccountId(), c.toAccountId(),
					c.feeAccountId(), c.currency(), c.heldAmount(), c.amount(), merchantFeeBps);
		};
		changedPayments.put(payment.transactionId(), payment);
		return payment;
	}

	private boolean dependsOnRefused(LedgerEvent event) {
		return event instanceof TransactionReversed r && refused.contains(r.originalId())
				|| event instanceof RefundPosted p && refused.contains(p.originalId())
				|| event instanceof HoldChanged h && refused.contains(h.holdId());
	}

	/** The same conditions as for a live request: enough money, and only empty accounts can be closed. */
	private boolean allowed(LedgerEvent event) {
		if (event instanceof AccountStatusChanged s && s.status() == AccountStatus.CLOSED) {
			return replay.balances().get(s.accountId()).equals(BalanceChange.NONE);
		}
		return replay.changes(event)
			.entrySet()
			.stream()
			.allMatch(c -> replay.balances()
				.get(c.getKey())
				.plus(c.getValue())
				.covers(replay.accounts().get(c.getKey()).minBalance()));
	}
}
