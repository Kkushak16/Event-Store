package dev.eventstore.ledger.domain;

import static dev.eventstore.ledger.domain.Direction.CREDIT;
import static dev.eventstore.ledger.domain.Direction.DEBIT;

/** Chart of accounts. The normal side is the direction that increases the balance. */
public enum AccountKind {
	/** Liability: money we owe a user. */
	WALLET(CREDIT),
	/** Liability: money we owe a merchant. */
	MERCHANT(CREDIT),
	/** Asset: money the platform holds. */
	PLATFORM_CASH(DEBIT),
	/** Revenue: fees we earned. */
	FEE_REVENUE(CREDIT),
	/** Expense: the cost of manual corrections. */
	ADJUSTMENTS(DEBIT);

	private final Direction normalSide;

	AccountKind(Direction normalSide) {
		this.normalSide = normalSide;
	}

	/** How a posting changes the balance of this kind of account. */
	public long change(Direction direction, long amount) {
		return direction == normalSide ? amount : -amount;
	}

	public boolean isCustomer() {
		return this == WALLET || this == MERCHANT;
	}
}
