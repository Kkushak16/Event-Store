package dev.eventstore.ledger.domain;

import static dev.eventstore.ledger.domain.Direction.CREDIT;
import static dev.eventstore.ledger.domain.Direction.DEBIT;

import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * An immutable fact. Live writes and replay both get balance changes from here, so they cannot disagree.
 * Record names and fields are the stored format: changing one needs a new event version.
 */
public sealed interface LedgerEvent {

	record AccountOpened(UUID accountId, AccountKind kind, String currency, UUID ownerId, Long minBalance)
			implements LedgerEvent {
	}

	record AccountStatusChanged(UUID accountId, AccountStatus status) implements LedgerEvent {
	}

	/** No event may take effect on or before this UTC day any more. */
	record PeriodClosed(LocalDate closedThrough) implements LedgerEvent {
	}

	record AdjustmentRequested(UUID adjustmentId, UUID accountId, Direction direction, long amount, String reason,
			Instant effectiveAt) implements LedgerEvent {
	}

	record AdjustmentRejected(UUID adjustmentId) implements LedgerEvent {
	}

	/**
	 * A risk decision about a payment, recorded before the payment itself. It moves no money. A blocked
	 * payment has no subject ID, because it never happened.
	 */
	record RiskChecked(UUID checkId, Subject subject, UUID subjectId, UUID payerAccountId, UUID receiverAccountId,
			String currency, long amount, RiskScorer.Decision decision, int score, String scorerVersion,
			List<String> reasons, RiskFeatures features, boolean fallback, long scoredMicros) implements LedgerEvent {

		public enum Subject {
			TRANSFER, HOLD
		}
	}

	/**
	 * An operator's decision on a payment the risk check held for review. Approving a held transfer is
	 * followed by its capture, rejecting by a void: those events move the money, this one only records why.
	 */
	record RiskReviewed(UUID checkId, UUID holdId, boolean approved) implements LedgerEvent {
	}

	/** What this event does to each account it touches. */
	default Map<UUID, BalanceChange> changes(Function<UUID, AccountKind> kindOf) {
		var changes = new LinkedHashMap<UUID, BalanceChange>();
		if (this instanceof MoneyMoved m) {
			for (Posting p : m.postings()) {
				long change = kindOf.apply(p.accountId()).change(p.direction(), p.amount());
				changes.merge(p.accountId(), new BalanceChange(change, 0), BalanceChange::plus);
			}
		}
		if (this instanceof HoldChanged h) {
			changes.merge(h.fromAccountId(), new BalanceChange(0, h.heldChange()), BalanceChange::plus);
		}
		return changes;
	}

	sealed interface MoneyMoved extends LedgerEvent {
		UUID transactionId();

		String currency();

		long amount();

		default long fee() {
			return 0;
		}

		List<Posting> postings();
	}

	/** A payment from one customer to another. Only these can be refunded. */
	sealed interface Payment extends MoneyMoved {
		UUID fromAccountId();

		UUID toAccountId();

		UUID feeAccountId();

		/** Stored, so that replay does not depend on current settings. */
		int feeBps();

		/** Paid by the receiver. Rounded down, in the receiver's favour. */
		@Override
		default long fee() {
			return Math.multiplyExact(amount(), (long) feeBps()) / 10_000;
		}

		@Override
		default List<Posting> postings() {
			return Stream.of(new Posting(fromAccountId(), DEBIT, amount()),
					new Posting(toAccountId(), CREDIT, amount() - fee()),
					new Posting(feeAccountId(), CREDIT, fee()))
				.filter(p -> p.amount() > 0)
				.toList();
		}
	}

	sealed interface HoldChanged extends LedgerEvent {
		UUID holdId();

		UUID fromAccountId();

		long heldChange();
	}

	record FundsDeposited(UUID transactionId, UUID cashAccountId, UUID accountId, String currency, long amount)
			implements MoneyMoved {
		@Override
		public List<Posting> postings() {
			return List.of(new Posting(cashAccountId, DEBIT, amount), new Posting(accountId, CREDIT, amount));
		}
	}

	record TransferPosted(UUID transactionId, UUID fromAccountId, UUID toAccountId, UUID feeAccountId,
			String currency, long amount, int feeBps) implements Payment {
	}

	record HoldPlaced(UUID holdId, UUID fromAccountId, UUID toAccountId, String currency, long amount,
			Instant expiresAt) implements HoldChanged {
		@Override
		public long heldChange() {
			return amount;
		}
	}

	/** Takes up to the held amount and releases the rest. */
	record HoldCaptured(UUID transactionId, UUID holdId, UUID fromAccountId, UUID toAccountId, UUID feeAccountId,
			String currency, long heldAmount, long amount, int feeBps) implements Payment, HoldChanged {
		@Override
		public long heldChange() {
			return -heldAmount;
		}
	}

	record HoldVoided(UUID holdId, UUID fromAccountId, long heldAmount) implements HoldChanged {
		@Override
		public long heldChange() {
			return -heldAmount;
		}
	}

	record HoldExpired(UUID holdId, UUID fromAccountId, long heldAmount) implements HoldChanged {
		@Override
		public long heldChange() {
			return -heldAmount;
		}
	}

	/** Undoes a whole transaction, including the fee. */
	record TransactionReversed(UUID transactionId, UUID originalId, String currency, List<Posting> postings)
			implements MoneyMoved {

		public static TransactionReversed of(MoneyMoved original) {
			return new TransactionReversed(UUID.randomUUID(), original.transactionId(), original.currency(),
					original.postings()
						.stream()
						.map(p -> new Posting(p.accountId(), p.direction().opposite(), p.amount()))
						.toList());
		}

		@Override
		public long amount() {
			return postings.stream().filter(p -> p.direction() == DEBIT).mapToLong(Posting::amount).sum();
		}
	}

	/** The receiver gives back all or part of a payment. The platform keeps its fee. */
	record RefundPosted(UUID transactionId, UUID originalId, UUID fromAccountId, UUID toAccountId, String currency,
			long amount) implements MoneyMoved {
		@Override
		public List<Posting> postings() {
			return List.of(new Posting(fromAccountId, DEBIT, amount), new Posting(toAccountId, CREDIT, amount));
		}
	}

	/** A manual correction that a second operator approved. Direction is for the customer's account. */
	record AdjustmentPosted(UUID transactionId, UUID adjustmentId, UUID accountId, UUID adjustmentsAccountId,
			String currency, Direction direction, long amount) implements MoneyMoved {
		@Override
		public List<Posting> postings() {
			return List.of(new Posting(accountId, direction, amount),
					new Posting(adjustmentsAccountId, direction.opposite(), amount));
		}
	}
}
