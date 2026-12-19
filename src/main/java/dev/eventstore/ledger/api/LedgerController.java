package dev.eventstore.ledger.api;

import static dev.eventstore.ledger.store.Client.Role.AUDITOR;
import static dev.eventstore.ledger.store.Client.Role.CLIENT;
import static dev.eventstore.ledger.store.Client.Role.OPERATOR;
import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.CREATED;
import static org.springframework.http.HttpStatus.FORBIDDEN;
import static org.springframework.http.MediaType.APPLICATION_JSON_VALUE;

import java.time.Instant;
import java.util.Arrays;
import java.util.UUID;

import dev.eventstore.ledger.domain.AccountKind;
import dev.eventstore.ledger.domain.AccountStatus;
import dev.eventstore.ledger.store.Client;
import dev.eventstore.ledger.store.Clients;
import dev.eventstore.ledger.store.Integrity;
import dev.eventstore.ledger.store.Ledger;
import dev.eventstore.ledger.store.Seals;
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
	private final Clients clients;
	private final Integrity integrity;
	private final Seals seals;

	LedgerController(Ledger ledger, Clients clients, Integrity integrity, Seals seals) {
		this.ledger = ledger;
		this.clients = clients;
		this.integrity = integrity;
		this.seals = seals;
	}

	record NewClientRequest(@NotBlank @Size(max = 100) String name, @NotNull Client.Role role) {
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

	/** No idempotency key here: saving the response would store the secret API key. */
	@PostMapping("/clients")
	@ResponseStatus(CREATED)
	Clients.NewClient createClient(@RequestAttribute Client caller, @Valid @RequestBody NewClientRequest body) {
		require(caller, OPERATOR);
		return clients.create(body.name(), body.role());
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

	@PostMapping(path = "/transfers", produces = APPLICATION_JSON_VALUE)
	@ResponseStatus(CREATED)
	String transfer(@RequestAttribute Client caller, @RequestHeader(KEY) @NotBlank @Size(max = 255) String key,
			@Valid @RequestBody TransferRequest body) {
		require(caller, CLIENT);
		return ledger.transfer(caller, key, body.fromAccountId(), body.toAccountId(), Long.parseLong(body.amount()));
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

	/** Can be checked without the ledger. See verify/verify.mjs. */
	@GetMapping("/transactions/{id}/receipt")
	Seals.Receipt receipt(@RequestAttribute Client caller, @PathVariable UUID id) {
		return seals.receipt(caller, id);
	}

	@GetMapping("/integrity")
	Integrity.Report integrity(@RequestAttribute Client caller) {
		require(caller, OPERATOR, AUDITOR);
		return integrity.check();
	}

	static void require(Client caller, Client.Role... allowed) {
		if (!Arrays.asList(allowed).contains(caller.role())) {
			throw new ResponseStatusException(FORBIDDEN, "Not allowed for role " + caller.role());
		}
	}
}
