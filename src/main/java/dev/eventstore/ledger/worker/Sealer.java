package dev.eventstore.ledger.worker;

import dev.eventstore.ledger.store.Seals;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Seals new events every second. Runs on every server; a database lock lets one work at a time. */
@Component
class Sealer {
	private static final Logger log = LoggerFactory.getLogger(Sealer.class);

	private final Seals seals;

	Sealer(Seals seals) {
		this.seals = seals;
	}

	@Scheduled(fixedDelay = 1000)
	void run() {
		try {
			while (seals.seal()) {
				// full batch, so there may be more
			}
			seals.publish();
		}
		catch (RuntimeException e) {
			log.warn("Could not seal events, will try again: {}", e.getMessage());
		}
	}
}
