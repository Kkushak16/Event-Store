package dev.eventstore.ledger.api;

import static dev.eventstore.ledger.api.LedgerController.require;
import static dev.eventstore.ledger.store.Client.Role.AUDITOR;
import static dev.eventstore.ledger.store.Client.Role.OPERATOR;

import java.time.Instant;
import java.util.UUID;

import dev.eventstore.ledger.store.Client;
import dev.eventstore.ledger.store.Explanations;
import dev.eventstore.ledger.store.Forks;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1")
class QuestionController {
	private final Forks forks;
	private final Explanations explanations;
	private final HeavyWork heavy;

	QuestionController(Forks forks, Explanations explanations, HeavyWork heavy) {
		this.heavy = heavy;
		this.forks = forks;
		this.explanations = explanations;
	}

	/** Without merchantFeeBps, replays the real rules. With scorer, also scores every risk check again. */
	record ForkRequest(@NotNull Instant from, @Min(0) @Max(10_000) Integer merchantFeeBps, String scorer) {
	}

	/** No idempotency key: nothing is saved. */
	@PostMapping("/forks")
	Forks.ForkReport fork(@RequestAttribute Client caller, @Valid @RequestBody ForkRequest body) {
		require(caller, OPERATOR, AUDITOR);
		return heavy.run(() -> forks.fork(body.from(), body.merchantFeeBps(), body.scorer()));
	}

	@GetMapping("/accounts/{id}/explain")
	Explanations.Explanation explain(@RequestAttribute Client caller, @PathVariable UUID id,
			@RequestParam(name = "as_of", required = false) Instant asOf,
			@RequestParam(name = "known_at", required = false) Instant knownAt,
			@RequestParam(defaultValue = "" + Long.MAX_VALUE) long before) {
		return explanations.explain(caller, id, asOf, knownAt, before);
	}
}
