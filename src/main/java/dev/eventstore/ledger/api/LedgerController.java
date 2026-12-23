package dev.eventstore.ledger.api;

import static dev.eventstore.ledger.store.Client.Role.AUDITOR;
import static dev.eventstore.ledger.store.Client.Role.CLIENT;
import static dev.eventstore.ledger.store.Client.Role.OPERATOR;
import static org.springframework.http.HttpStatus.ACCEPTED;
import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.CREATED;
import static org.springframework.http.HttpStatus.FORBIDDEN;
import static org.springframework.http.MediaType.APPLICATION_JSON_VALUE;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import dev.eventstore.ledger.domain.AccountKind;
import dev.eventstore.ledger.domain.AccountStatus;
import dev.eventstore.ledger.store.Client;
import dev.eventstore.ledger.store.Integrity;
import dev.eventstore.ledger.store.Ledger;
import dev.eventstore.ledger.store.Reports;
import dev.eventstore.ledger.store.Seals;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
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
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/v1")
class LedgerController {
	static final String KEY = "Idempotency-Key";
	/** Whole minor units. 14 digits keeps the fee calculation inside a long. */
	static final String AMOUNT = "[1-9][0-9]{0,13}";

	private final Ledger ledger;
	private final Integrity integrity;
	private final Seals seals;
	private final Reports reports;
	private final HeavyWork heavy;

	LedgerController(Ledger ledger, Integrity integrity, Seals seals, Reports reports, HeavyWork heavy) {
		this.ledger = ledger;
		this.integrity = integrity;
		this.seals = seals;
		this.reports = reports;
		this.heavy = heavy;
	}

	record OpenAccountRequest(@NotNull AccountKind kind, @NotNull String currency) {
	}

	record DepositRequest(@NotNull UUID accountId, @NotNull @Pattern(regexp = AMOUNT) String amount,
			Instant effectiveAt) {
	}

	record StatusRequest(@NotNull AccountStatus status) {
	}

	record TransferRequest(@NotNull UUID fromAccountId, @NotNull UUID toAccountId,
			@NotNull @Pattern(regexp = AMOUNT) String amount) {
	}

	/** The caller's accounts. Staff get the 100 accounts that changed last. */
	@GetMapping("/accounts")
	List<Ledger.AccountView> accounts(@RequestAttribute Client caller) {
		return ledger.accounts(caller);
	}

	@PostMapping(path = "/accounts", produces = APPLICATION_JSON_VALUE)
	@ResponseStatus(CREATED)
	String openAccount(@RequestAttribute Client caller, @RequestHeader(KEY) @NotBlank @Size(max = 255) String key,
			@Valid @RequestBody OpenAccountRequest body) {
		require(caller, CLIENT);
		if (!body.kind().isCustomer()) {
			throw new ResponseStatusException(BAD_REQUEST, "kind must be WALLET or MERCHANT");
		}
		return ledger.openAccount(caller, key, body.kind(), body.currency());
	}

	@PostMapping(path = "/accounts/{id}/status", produces = APPLICATION_JSON_VALUE)
	@ResponseStatus(CREATED)
	String changeStatus(@RequestAttribute Client caller, @RequestHeader(KEY) @NotBlank @Size(max = 255) String key,
			@PathVariable UUID id, @Valid @RequestBody StatusRequest body) {
		require(caller, OPERATOR);
		return ledger.changeStatus(caller, key, id, body.status());
	}

	@PostMapping(path = "/deposits", produces = APPLICATION_JSON_VALUE)
	@ResponseStatus(CREATED)
	String deposit(@RequestAttribute Client caller, @RequestHeader(KEY) @NotBlank @Size(max = 255) String key,
			@Valid @RequestBody DepositRequest body) {
		require(caller, OPERATOR);
		return ledger.deposit(caller, key, body.accountId(), Long.parseLong(body.amount()), body.effectiveAt());
	}

	/** 201 when the money moved, 202 when the risk check held it for review. */
	@PostMapping(path = "/transfers", produces = APPLICATION_JSON_VALUE)
	ResponseEntity<String> transfer(@RequestAttribute Client caller,
			@RequestHeader(KEY) @NotBlank @Size(max = 255) String key, @Valid @RequestBody TransferRequest body) {
		require(caller, CLIENT);
		var reply = ledger.transfer(caller, key, body.fromAccountId(), body.toAccountId(), Long.parseLong(body.amount()));
		return ResponseEntity.status(reply.status() == ACCEPTED.value() ? ACCEPTED : CREATED).body(reply.body());
	}

	@GetMapping("/accounts/{id}/balance")
	Ledger.AccountView balance(@RequestAttribute Client caller, @PathVariable UUID id) {
		return ledger.account(caller, id);
	}

	/** as_of: when things happened. known_at: what had been recorded by then. Each defaults to now. */
	@GetMapping(path = "/accounts/{id}/balance", params = { "as_of" })
	Ledger.PastBalance balanceAsOf(@RequestAttribute Client caller, @PathVariable UUID id,
			@RequestParam("as_of") Instant asOf, @RequestParam(name = "known_at", required = false) Instant knownAt) {
		return ledger.balanceAt(caller, id, asOf, knownAt == null ? Instant.now() : knownAt);
	}

	@GetMapping(path = "/accounts/{id}/balance", params = { "known_at", "!as_of" })
	Ledger.PastBalance balanceKnownAt(@RequestAttribute Client caller, @PathVariable UUID id,
			@RequestParam("known_at") Instant knownAt) {
		return ledger.balanceAt(caller, id, Instant.now(), knownAt);
	}

	@GetMapping("/accounts/{id}/entries")
	Ledger.Statement entries(@RequestAttribute Client caller, @PathVariable UUID id,
			@RequestParam(defaultValue = "" + Long.MAX_VALUE) long before) {
		return ledger.statement(caller, id, before);
	}

	@GetMapping(path = "/accounts/{id}/statement.csv", produces = "text/csv")
	ResponseEntity<String> csv(@RequestAttribute Client caller, @PathVariable UUID id) {
		return ResponseEntity.ok()
			.header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"statement-" + id + ".csv\"")
			.body(ledger.csv(caller, id));
	}

	@GetMapping("/transactions/{id}")
	Ledger.TransactionDetails transaction(@RequestAttribute Client caller, @PathVariable UUID id) {
		return ledger.transaction(caller, id);
	}

	/** Can be checked without the ledger. See verify/verify.mjs. */
	@GetMapping("/transactions/{id}/receipt")
	Seals.Receipt receipt(@RequestAttribute Client caller, @PathVariable UUID id) {
		return seals.receipt(caller, id);
	}

	@GetMapping("/integrity")
	Integrity.Report integrity(@RequestAttribute Client caller) {
		require(caller, OPERATOR, AUDITOR);
		return heavy.run(integrity::check);
	}

	@GetMapping("/reports/trial-balance")
	List<Reports.TrialBalanceLine> trialBalance(@RequestAttribute Client caller) {
		require(caller, OPERATOR, AUDITOR);
		return heavy.run(reports::trialBalance);
	}

	static void require(Client caller, Client.Role... allowed) {
		if (!Arrays.asList(allowed).contains(caller.role())) {
			throw new ResponseStatusException(FORBIDDEN, "Not allowed for role " + caller.role());
		}
	}
}
