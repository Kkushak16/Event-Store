package dev.eventstore.ledger.domain;

import static dev.eventstore.ledger.domain.AccountKind.FEE_REVENUE;
import static dev.eventstore.ledger.domain.AccountKind.MERCHANT;
import static dev.eventstore.ledger.domain.AccountKind.PLATFORM_CASH;
import static dev.eventstore.ledger.domain.AccountKind.WALLET;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.UUID;

import dev.eventstore.ledger.domain.LedgerEvent.AccountOpened;
import dev.eventstore.ledger.domain.LedgerEvent.AccountStatusChanged;
import dev.eventstore.ledger.domain.LedgerEvent.FundsDeposited;
import dev.eventstore.ledger.domain.LedgerEvent.HoldCaptured;
import dev.eventstore.ledger.domain.LedgerEvent.HoldPlaced;
import dev.eventstore.ledger.domain.LedgerEvent.HoldVoided;
import dev.eventstore.ledger.domain.LedgerEvent.RefundPosted;
import dev.eventstore.ledger.domain.LedgerEvent.TransactionReversed;
import dev.eventstore.ledger.domain.LedgerEvent.TransferPosted;
import org.junit.jupiter.api.Test;

class ForkTest {
	static final Instant JANUARY = Instant.parse("2026-01-15T00:00:00Z");
	static final Instant MARCH = Instant.parse("2026-03-15T00:00:00Z");

	final UUID alice = UUID.randomUUID();
	final UUID shop = UUID.randomUUID();
	final UUID cash = UUID.randomUUID();
	final UUID fees = UUID.randomUUID();

	/** The real fee is 2%. The fork charges the given fee from 1 February. */
	private Fork fork(Integer feeBps) {
		var fork = new Fork(Instant.parse("2026-02-01T00:00:00Z"), feeBps);
		fork.replay(new AccountOpened(alice, WALLET, "INR", UUID.randomUUID(), 0L), JANUARY);
		fork.replay(new AccountOpened(shop, MERCHANT, "INR", UUID.randomUUID(), 0L), JANUARY);
		fork.replay(new AccountOpened(cash, PLATFORM_CASH, "INR", null, null), JANUARY);
		fork.replay(new AccountOpened(fees, FEE_REVENUE, "INR", null, null), JANUARY);
		fork.replay(new FundsDeposited(UUID.randomUUID(), cash, alice, "INR", 100_000), JANUARY);
		return fork;
	}

	private TransferPosted pay(long amount) {
		return new TransferPosted(UUID.randomUUID(), alice, shop, fees, "INR", amount, 200);
	}

	private TransferPosted payBack(long amount) {
		return new TransferPosted(UUID.randomUUID(), shop, alice, fees, "INR", amount, 0);
	}

	private static void assertBalance(Fork fork, UUID account, long balance, long held) {
		assertThat(fork.balances().get(account)).isEqualTo(new BalanceChange(balance, held));
	}

	@Test
	void newFeeAppliesToMerchantPaymentsFromTheChosenDate() {
		var fork = fork(100);
		fork.replay(pay(10_000), JANUARY); // before the change: 200
		fork.replay(pay(10_000), MARCH); // after: 100
		fork.replay(payBack(1_000), MARCH); // to a wallet: free
		assertBalance(fork, fees, 300, 0);
		assertBalance(fork, shop, 18_700, 0);
		assertBalance(fork, alice, 81_000, 0);
	}

	@Test
	void capturedHoldsUseTheNewFeeAndReversalsReturnIt() {
		var fork = fork(100);
		var hold = new HoldPlaced(UUID.randomUUID(), alice, shop, "INR", 10_000, MARCH);
		var capture = new HoldCaptured(UUID.randomUUID(), hold.holdId(), alice, shop, fees, "INR", 10_000, 10_000, 200);
		fork.replay(hold, MARCH);
		assertBalance(fork, alice, 100_000, 10_000);
		fork.replay(capture, MARCH);
		assertBalance(fork, shop, 9_900, 0);
		fork.replay(TransactionReversed.of(capture), MARCH);
		assertBalance(fork, shop, 0, 0);
		assertBalance(fork, fees, 0, 0);
		assertBalance(fork, alice, 100_000, 0);
	}

	@Test
	void paymentTheMerchantCouldNotAffordIsLeftOutWithEverythingThatDependsOnIt() {
		var fork = fork(1_000);
		assertThat(fork.replay(pay(10_000), MARCH)).isTrue(); // shop gets 9,000 and not 9,800
		var tooMuch = payBack(9_500);
		assertThat(fork.replay(tooMuch, MARCH)).isFalse();
		assertThat(fork.replay(TransactionReversed.of(tooMuch), MARCH)).isFalse();
		assertThat(fork.replay(new RefundPosted(UUID.randomUUID(), tooMuch.transactionId(), alice, shop, "INR", 1), MARCH))
			.isFalse();
		var hold = new HoldPlaced(UUID.randomUUID(), shop, alice, "INR", 9_500, MARCH);
		assertThat(fork.replay(hold, MARCH)).isFalse();
		assertThat(fork.replay(new HoldVoided(hold.holdId(), shop, 9_500), MARCH)).isFalse();
		assertBalance(fork, shop, 9_000, 0);
		assertBalance(fork, alice, 90_000, 0);
	}

	@Test
	void accountWithMoneyLeftInTheForkStaysOpen() {
		var fork = fork(100);
		fork.replay(pay(10_000), MARCH);
		fork.replay(payBack(9_800), MARCH); // emptied the account in reality
		assertThat(fork.replay(new AccountStatusChanged(shop, AccountStatus.CLOSED), MARCH)).isFalse();
		assertBalance(fork, shop, 100, 0);
	}
}
