package dev.eventstore.ledger.domain;

/** Effect on one account. Held money is part of the balance but cannot be spent. */
public record BalanceChange(long balance, long held) {
	public static final BalanceChange NONE = new BalanceChange(0, 0);

	public BalanceChange plus(BalanceChange other) {
		return new BalanceChange(Math.addExact(balance, other.balance), Math.addExact(held, other.held));
	}

	public long available() {
		return Math.subtractExact(balance, held);
	}
}
