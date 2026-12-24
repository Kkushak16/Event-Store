package dev.eventstore.ledger.api;

import static dev.eventstore.ledger.api.LedgerController.AMOUNT;
import static dev.eventstore.ledger.api.LedgerController.KEY;
import static dev.eventstore.ledger.api.LedgerController.require;
import static dev.eventstore.ledger.store.Client.Role.AUDITOR;
import static dev.eventstore.ledger.store.Client.Role.CLIENT;
import static dev.eventstore.ledger.store.Client.Role.OPERATOR;
import static org.springframework.http.HttpStatus.CREATED;
import static org.springframework.http.MediaType.APPLICATION_JSON_VALUE;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import dev.eventstore.ledger.store.Client;
import dev.eventstore.ledger.store.Holds;
import dev.eventstore.ledger.store.RiskHistory;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1")
class HoldController {
	private static final long WEEK = 7 * 24 * 3600;
	private static final long MONTH = 30 * 24 * 3600;

	private final Holds holds;
	private final RiskHistory history;

	HoldController(Holds holds, RiskHistory history) {
		this.holds = holds;
		this.history = history;
	}

	record HoldRequest(@NotNull UUID fromAccountId, @NotNull UUID toAccountId,
			@NotNull @Pattern(regexp = AMOUNT) String amount, @Min(1) @Max(MONTH) Long expiresInSeconds) {
	}

	record CaptureRequest(@Pattern(regexp = AMOUNT) String amount) {
	}

	@PostMapping(path = "/holds", produces = APPLICATION_JSON_VALUE)
	@ResponseStatus(CREATED)
	String place(@RequestAttribute Client caller, @RequestHeader(KEY) @NotBlank @Size(max = 255) String key,
			@Valid @RequestBody HoldRequest body) {
		require(caller, CLIENT);
		long seconds = body.expiresInSeconds() == null ? WEEK : body.expiresInSeconds();
		return holds.place(caller, key, body.fromAccountId(), body.toAccountId(), Long.parseLong(body.amount()),
				Duration.ofSeconds(seconds));
	}

	/** Without a body, captures the full amount. */
	@PostMapping(path = "/holds/{id}/capture", produces = APPLICATION_JSON_VALUE)
	@ResponseStatus(CREATED)
	String capture(@RequestAttribute Client caller, @RequestHeader(KEY) @NotBlank @Size(max = 255) String key,
			@PathVariable UUID id, @Valid @RequestBody(required = false) CaptureRequest body) {
		require(caller, CLIENT);
		return holds.capture(caller, key, id,
				body == null || body.amount() == null ? null : Long.valueOf(body.amount()));
	}

	/** An operator approves or rejects a payment the risk check held for review. */
	@PostMapping(path = "/risk/reviews/{id}/{decision:approve|reject}", produces = APPLICATION_JSON_VALUE)
	String review(@RequestAttribute Client caller, @RequestHeader(KEY) @NotBlank @Size(max = 255) String key,
			@PathVariable UUID id, @PathVariable String decision) {
		require(caller, OPERATOR);
		return holds.review(caller, key, id, decision.equals("approve"));
	}

	@GetMapping("/risk/reviews")
	List<RiskHistory.ReviewView> reviews(@RequestAttribute Client caller, @RequestParam(defaultValue = "0") long after) {
		require(caller, OPERATOR, AUDITOR);
		return history.waiting(after);
	}

	@GetMapping("/risk/checks")
	List<RiskHistory.CheckView> checks(@RequestAttribute Client caller, @RequestParam UUID account,
			@RequestParam(defaultValue = "" + Long.MAX_VALUE) long before) {
		require(caller, OPERATOR, AUDITOR);
		return history.forPayer(account, before);
	}

	@PostMapping(path = "/holds/{id}/void", produces = APPLICATION_JSON_VALUE)
	@ResponseStatus(CREATED)
	String cancel(@RequestAttribute Client caller, @RequestHeader(KEY) @NotBlank @Size(max = 255) String key,
			@PathVariable UUID id) {
		require(caller, CLIENT, OPERATOR);
		return holds.cancel(caller, key, id);
	}

	@GetMapping("/accounts/{id}/holds")
	List<Holds.HoldView> holds(@RequestAttribute Client caller, @PathVariable UUID id) {
		return holds.forAccount(caller, id);
	}

	@GetMapping("/holds/{id}")
	Holds.HoldView hold(@RequestAttribute Client caller, @PathVariable UUID id) {
		return holds.hold(caller, id);
	}
}
