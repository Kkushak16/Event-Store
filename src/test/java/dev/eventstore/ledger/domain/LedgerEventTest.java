package dev.eventstore.ledger.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Random;
import java.util.UUID;

import dev.eventstore.ledger.domain.LedgerEvent.TransferPosted;
import org.junit.jupiter.api.Test;

class LedgerEventTest {

	private static TransferPosted transfer(long amount, int feeBps) {
		return new TransferPosted(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "INR",
				amount, feeBps);
	}

	@Test
	void receiverPaysTheFee() {
		assertThat(transfer(10_000, 200).postings()).extracting(Posting::amount).containsExactly(10_000L, 9_800L, 200L);
	}

	@Test
	void feeRoundsDownAndZeroFeeHasNoPosting() {
		assertThat(transfer(149, 200).fee()).isEqualTo(2);
		assertThat(transfer(49, 200).postings()).hasSize(2);
	}

	@Test
	void everyTransferBalances() {
		long seed = System.nanoTime();
		var random = new Random(seed);
		for (int i = 0; i < 100_000; i++) {
			var t = transfer(random.nextLong(1, 100_000_000_000_000L), random.nextInt(0, 10_001));
			long sum = t.postings().stream()
				.mapToLong(p -> p.direction() == Direction.DEBIT ? p.amount() : -p.amount())
				.sum();
			assertThat(sum).as("seed %d: %s", seed, t).isZero();
			assertThat(t.postings()).as("seed %d: %s", seed, t).allMatch(p -> p.amount() > 0);
		}
	}
}
