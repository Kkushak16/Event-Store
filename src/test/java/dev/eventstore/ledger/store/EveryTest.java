package dev.eventstore.ledger.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.stream.IntStream;

import dev.eventstore.ledger.store.StandingOrders.Every;
import org.junit.jupiter.api.Test;

class EveryTest {
	@Test
	void monthlyPaymentsStayAtTheEndOfTheMonth() {
		var first = LocalDate.parse("2028-01-31").atTime(LocalTime.NOON).atOffset(ZoneOffset.UTC);
		assertThat(IntStream.range(0, 4).mapToObj(n -> Every.MONTH.date(first, n).toLocalDate().toString()))
			.containsExactly("2028-01-31", "2028-02-29", "2028-03-31", "2028-04-30");
	}
}
