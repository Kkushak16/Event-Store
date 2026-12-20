package dev.eventstore.ledger.api;

import static dev.eventstore.ledger.api.LedgerController.require;
import static dev.eventstore.ledger.store.Client.Role.CLIENT;
import static org.springframework.http.HttpStatus.CREATED;

import java.util.UUID;

import dev.eventstore.ledger.store.Client;
import dev.eventstore.ledger.store.Demo;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Used by the website. Does not exist unless LEDGER_DEMO=true. */
@RestController
@ConditionalOnProperty("ledger.demo")
class DemoController {
	private static final int SESSIONS_PER_HOUR = 30;
	private static final int ATTACKS_PER_MINUTE = 12;

	private final Demo demo;
	private final HeavyWork heavy;
	private final RateLimiter limiter;
	private final boolean limited;

	DemoController(Demo demo, HeavyWork heavy, RateLimiter limiter,
			@Value("${ledger.rate-limit-per-second}") double perSecond) {
		this.demo = demo;
		this.heavy = heavy;
		this.limiter = limiter;
		limited = perSecond > 0;
	}

	record AttackRequest(@NotNull UUID transactionId, @NotNull Demo.Attack attack) {
	}

	/** Play money and API keys for one visitor. */
	@PostMapping("/demo/sessions")
	@ResponseStatus(CREATED)
	Demo.Session open(HttpServletRequest request) {
		limiter.take("demo " + request.getRemoteAddr(), limited ? SESSIONS_PER_HOUR / 3600.0 : 0, SESSIONS_PER_HOUR);
		return demo.open();
	}

	@PostMapping("/v1/demo/attacks")
	Demo.AttackReport attack(@RequestAttribute Client caller, @Valid @RequestBody AttackRequest body,
			HttpServletRequest request) {
		require(caller, CLIENT); // staff may see every payment, and an attack locks its two accounts for a moment
		limiter.take("attack " + request.getRemoteAddr(), limited ? ATTACKS_PER_MINUTE / 60.0 : 0, ATTACKS_PER_MINUTE);
		return heavy.run(() -> demo.attack(caller, body.transactionId(), body.attack()));
	}
}
