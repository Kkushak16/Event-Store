package dev.eventstore.ledger.api;

import java.util.concurrent.ConcurrentHashMap;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** Token buckets: each caller can save up a burst, which refills at a steady rate. */
// shortcut: counts per server, so two servers allow twice the rate. Count in a shared store when exact limits matter.
@Component
class RateLimiter {
	private static final long HOUR = 3_600_000_000_000L;

	private record Bucket(double tokens, long time, boolean allowed) {
	}

	private final ConcurrentHashMap<String, Bucket> buckets = new ConcurrentHashMap<>();

	/** Throws 429 when the bucket is empty. A rate of 0 turns the limit off. */
	void take(String caller, double perSecond, int burst) {
		if (perSecond > 0 && !take(caller, perSecond, burst, System.nanoTime())) {
			throw new TooManyRequests(Math.max(1, (long) Math.ceil(1 / perSecond)));
		}
	}

	boolean take(String caller, double perSecond, int burst, long now) {
		return buckets.compute(caller, (k, b) -> {
			double tokens = b == null ? burst : Math.min(burst, b.tokens() + (now - b.time()) / 1e9 * perSecond);
			return tokens >= 1 ? new Bucket(tokens - 1, now, true) : new Bucket(tokens, now, false);
		}).allowed();
	}

	/** Throws 429 when nothing is left, without using anything. */
	void requireLeft(String caller, double perSecond) {
		Bucket b = buckets.get(caller);
		if (perSecond > 0 && b != null && b.tokens() + (System.nanoTime() - b.time()) / 1e9 * perSecond < 1) {
			throw new TooManyRequests(1);
		}
	}

	/** Every bucket is full again after an hour, so nobody gains anything from this. */
	@Scheduled(fixedDelay = 60_000)
	void forgetIdle() {
		long now = System.nanoTime();
		buckets.values().removeIf(b -> now - b.time() > HOUR);
	}

	static class TooManyRequests extends ResponseStatusException {
		private final long seconds;

		TooManyRequests(long seconds) {
			super(HttpStatus.TOO_MANY_REQUESTS, "Too many requests. Try again later.");
			this.seconds = seconds;
		}

		@Override
		public HttpHeaders getHeaders() {
			var headers = new HttpHeaders();
			headers.set(HttpHeaders.RETRY_AFTER, Long.toString(seconds));
			return headers;
		}
	}
}
