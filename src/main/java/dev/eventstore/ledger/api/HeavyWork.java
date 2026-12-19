package dev.eventstore.ledger.api;

import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** Full replays read every event. Two at a time per server, so they cannot take all database connections. */
@Component
class HeavyWork {
	private final Semaphore places = new Semaphore(2);

	<T> T run(Supplier<T> work) {
		try {
			if (!places.tryAcquire(5, TimeUnit.SECONDS)) {
				throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Too many checks are running. Try again soon.");
			}
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Server is stopping");
		}
		try {
			return work.get();
		}
		finally {
			places.release();
		}
	}
}
