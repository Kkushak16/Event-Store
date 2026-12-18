package dev.eventstore.ledger.domain;

import static dev.eventstore.ledger.domain.Direction.CREDIT;
import static dev.eventstore.ledger.domain.Direction.DEBIT;

import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * An immutable fact. Live writes and replay both get postings from here, so they cannot disagree.
 * Record names and fields are the stored format: changing one needs a new event version.
 */
public sealed interface LedgerEvent {

	record AccountOpened(UUID accountId, AccountKind kind, String currency, UUID ownerId, Long minBalance)
			implements LedgerEvent {
	}

	sealed interface MoneyMoved extends LedgerEvent {
		UUID transactionId();

		String currency();

		List<Posting> postings();
	}

	record FundsDeposited(UUID transactionId, UUID cashAccountId, UUID accountId, String currency, long amount)
			implements MoneyMoved {
		@Override
		public List<Posting> postings() {
			return List.of(new Posting(cashAccountId, DEBIT, amount), new Posting(accountId, CREDIT, amount));
		}
	}

	/** The receiver pays the fee. The rate is stored so that replay does not depend on current settings. */
	record TransferPosted(UUID transactionId, UUID fromAccountId, UUID toAccountId, UUID feeAccountId,
			String currency, long amount, int feeBps) implements MoneyMoved {

		/** Rounded down, in the receiver's favour. */
		public long fee() {
			return Math.multiplyExact(amount, (long) feeBps) / 10_000;
		}

		@Override
		public List<Posting> postings() {
			return Stream.of(new Posting(fromAccountId, DEBIT, amount),
					new Posting(toAccountId, CREDIT, amount - fee()),
					new Posting(feeAccountId, CREDIT, fee()))
				.filter(p -> p.amount() > 0)
				.toList();
		}
	}
}
