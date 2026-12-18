package dev.eventstore.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import org.junit.jupiter.api.Test;

class ConcurrencyTest extends IntegrationTest {

	@Test
	void thousandSimultaneousPaymentsCannotOverspendAWallet() throws Exception {
		String alice = newClient("CLIENT");
		String wallet = fundedWallet(alice, 10_000);
		String other = openAccount(newClient("CLIENT"), "WALLET", "INR");

		var responses = simultaneously(1000, i -> post(i, alice, UUID.randomUUID().toString(), "/v1/transfers",
				transfer(wallet, other, "100")));

		assertThat(responses).filteredOn(r -> r.status() == 201).hasSize(100);
		assertThat(responses).filteredOn(r -> r.status() == 422).hasSize(900)
			.allMatch(r -> r.text("detail").equals("Insufficient funds"));
		assertThat(balance(alice, wallet)).isZero();
		assertThat(balance(OPERATOR, other)).isEqualTo(10_000);
	}

	@Test
	void thousandSimultaneousRetriesMoveMoneyOnce() throws Exception {
		String alice = newClient("CLIENT");
		String wallet = fundedWallet(alice, 10_000);
		String other = openAccount(newClient("CLIENT"), "WALLET", "INR");

		var responses = simultaneously(1000,
				i -> post(i, alice, "same-key", "/v1/transfers", transfer(wallet, other, "100")));

		assertThat(responses).allMatch(r -> r.status() == 201);
		assertThat(responses.stream().map(r -> r.text("transactionId")).distinct()).hasSize(1);
		assertThat(balance(alice, wallet)).isEqualTo(9_900);
	}

	@Test
	void oppositeTransfersDoNotDeadlock() throws Exception {
		String alice = newClient("CLIENT");
		String a = fundedWallet(alice, 1_000_000);
		String b = fundedWallet(alice, 1_000_000);

		// Dividing by two sends both directions to both instances.
		var responses = simultaneously(500, i -> post(i, alice, UUID.randomUUID().toString(), "/v1/transfers",
				i / 2 % 2 == 0 ? transfer(a, b, "7") : transfer(b, a, "7")));

		assertThat(responses).allMatch(r -> r.status() == 201);
		assertThat(balance(alice, a)).isEqualTo(1_000_000);
		assertThat(balance(alice, b)).isEqualTo(1_000_000);
	}
}
