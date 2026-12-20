package dev.eventstore.ledger.worker;

import dev.eventstore.ledger.store.StandingOrders;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** Makes the payments of standing orders. Runs on every server. */
@Component
class Payer {
	private static final Logger log = LoggerFactory.getLogger(Payer.class);

	private final StandingOrders orders;

	Payer(StandingOrders orders) {
		this.orders = orders;
	}

	@Scheduled(fixedDelay = 1000)
	void run() {
		try {
			for (var due : orders.due()) {
				try {
					orders.pay(due);
				}
				catch (ResponseStatusException e) {
					orders.skip(due, e.getReason());
				}
				catch (RuntimeException e) {
					log.warn("Could not pay standing order {}, will try again: {}", due.id(), e.getMessage());
				}
			}
		}
		catch (RuntimeException e) {
			log.warn("Could not make standing payments, will try again: {}", e.getMessage());
		}
	}
}
