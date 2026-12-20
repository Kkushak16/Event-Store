package dev.eventstore.ledger.api;

import static org.springframework.http.MediaType.TEXT_PLAIN_VALUE;

import dev.eventstore.ledger.store.SealBatch;
import dev.eventstore.ledger.store.Seals;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** What anyone needs to check a receipt or a webhook message. No API key. */
@RestController
@RequestMapping("/public")
class PublicController {
	private final Seals seals;
	private final HeavyWork heavy;

	PublicController(Seals seals, HeavyWork heavy) {
		this.seals = seals;
		this.heavy = heavy;
	}

	@GetMapping(path = "/key", produces = TEXT_PLAIN_VALUE)
	String key() {
		return seals.publicKey();
	}

	@GetMapping("/seals/latest")
	SealBatch latestSeal() {
		return seals.published(null);
	}

	@GetMapping("/seals/{number}")
	SealBatch seal(@PathVariable long number) {
		return heavy.run(() -> seals.published(number));
	}
}
