package dev.eventstore.ledger.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

class RateLimiterTest {
	static final long SECOND = 1_000_000_000L;
	final RateLimiter limiter = new RateLimiter();

	private long allowed(String caller, int requests, long time) {
		return IntStream.range(0, requests).filter(i -> limiter.take(caller, 10, 40, time)).count();
	}

	@Test
	void allowsABurstAndThenTheSteadyRate() {
		assertThat(allowed("a", 100, 0)).isEqualTo(40);
		assertThat(allowed("b", 100, 0)).as("callers do not share a limit").isEqualTo(40);
		assertThat(allowed("a", 100, SECOND)).isEqualTo(10);
		assertThat(allowed("a", 100, 1000 * SECOND)).as("never more than one burst").isEqualTo(40);
	}

	@Test
	void holdsWhenManyThreadsAskAtOnce() {
		assertThat(IntStream.range(0, 10_000).parallel().filter(i -> limiter.take("c", 10, 40, 0)).count()).isEqualTo(40);
	}
}
