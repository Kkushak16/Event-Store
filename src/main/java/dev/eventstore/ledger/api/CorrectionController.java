package dev.eventstore.ledger.api;

import static dev.eventstore.ledger.api.LedgerController.AMOUNT;
import static dev.eventstore.ledger.api.LedgerController.KEY;
import static dev.eventstore.ledger.api.LedgerController.require;
import static dev.eventstore.ledger.store.Client.Role.AUDITOR;
import static dev.eventstore.ledger.store.Client.Role.CLIENT;
import static dev.eventstore.ledger.store.Client.Role.OPERATOR;
import static org.springframework.http.HttpStatus.CREATED;
import static org.springframework.http.MediaType.APPLICATION_JSON_VALUE;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import dev.eventstore.ledger.domain.Direction;
import dev.eventstore.ledger.store.Client;
import dev.eventstore.ledger.store.Corrections;
import jakarta.validation.Valid;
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
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(path = "/v1", produces = APPLICATION_JSON_VALUE)
class CorrectionController {
	private final Corrections corrections;

	CorrectionController(Corrections corrections) {
		this.corrections = corrections;
	}

	record RefundRequest(@NotNull @Pattern(regexp = AMOUNT) String amount) {
	}

	/** Direction is for the customer's account: CREDIT gives money, DEBIT takes it. */
	record AdjustmentRequest(@NotNull UUID accountId, @NotNull Direction direction,
			@NotNull @Pattern(regexp = AMOUNT) String amount, @NotBlank @Size(max = 500) String reason,
			Instant effectiveAt) {
	}

	record CloseRequest(@NotNull LocalDate closedThrough) {
	}

	@PostMapping("/transactions/{id}/reversal")
	@ResponseStatus(CREATED)
	String reverse(@RequestAttribute Client caller, @RequestHeader(KEY) @NotBlank @Size(max = 255) String key,
			@PathVariable UUID id) {
		require(caller, OPERATOR);
		return corrections.reverse(caller, key, id);
	}

	@PostMapping("/transactions/{id}/refunds")
	@ResponseStatus(CREATED)
	String refund(@RequestAttribute Client caller, @RequestHeader(KEY) @NotBlank @Size(max = 255) String key,
			@PathVariable UUID id, @Valid @RequestBody RefundRequest body) {
		require(caller, CLIENT, OPERATOR);
		return corrections.refund(caller, key, id, Long.parseLong(body.amount()));
	}

	@PostMapping("/adjustments")
	@ResponseStatus(CREATED)
	String requestAdjustment(@RequestAttribute Client caller,
			@RequestHeader(KEY) @NotBlank @Size(max = 255) String key, @Valid @RequestBody AdjustmentRequest body) {
		require(caller, OPERATOR);
		return corrections.requestAdjustment(caller, key, body.accountId(), body.direction(),
				Long.parseLong(body.amount()), body.reason(), body.effectiveAt());
	}

	@GetMapping("/adjustments")
	List<Corrections.AdjustmentView> pending(@RequestAttribute Client caller) {
		require(caller, OPERATOR, AUDITOR);
		return corrections.pendingAdjustments();
	}

	@PostMapping("/adjustments/{id}/approve")
	@ResponseStatus(CREATED)
	String approve(@RequestAttribute Client caller, @RequestHeader(KEY) @NotBlank @Size(max = 255) String key,
			@PathVariable UUID id) {
		require(caller, OPERATOR);
		return corrections.decideAdjustment(caller, key, id, true);
	}

	@PostMapping("/adjustments/{id}/reject")
	@ResponseStatus(CREATED)
	String reject(@RequestAttribute Client caller, @RequestHeader(KEY) @NotBlank @Size(max = 255) String key,
			@PathVariable UUID id) {
		require(caller, OPERATOR);
		return corrections.decideAdjustment(caller, key, id, false);
	}

	@PostMapping("/periods")
	@ResponseStatus(CREATED)
	String closePeriod(@RequestAttribute Client caller, @RequestHeader(KEY) @NotBlank @Size(max = 255) String key,
			@Valid @RequestBody CloseRequest body) {
		require(caller, OPERATOR);
		return corrections.closePeriod(caller, key, body.closedThrough());
	}
}
