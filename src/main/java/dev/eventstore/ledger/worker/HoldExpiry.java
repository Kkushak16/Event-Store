package dev.eventstore.ledger.worker;

import dev.eventstore.ledger.store.Holds;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Releases money from holds that nobody captured in time. Runs on every server. */
@Component
@EnableScheduling
class HoldExpiry {
	private static final Logger log = LoggerFactory.getLogger(HoldExpiry.class);

	private final Holds holds;

	HoldExpiry(Holds holds) {
		this.holds = holds;
	}

	@Scheduled(fixedDelay = 1000)
	void run() {
		try {
			for (var hold : holds.overdue()) {
				try {
					holds.expire(hold);
				}
				catch (RuntimeException e) {
					log.warn("Could not expire hold {}, will try again: {}", hold, e.getMessage());
				}
			}
		}
		catch (RuntimeException e) {
			log.warn("Could not expire holds, will try again: {}", e.getMessage());
		}
	}
}
