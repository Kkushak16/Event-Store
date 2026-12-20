package dev.eventstore.ledger.api;

import static dev.eventstore.ledger.api.LedgerController.require;
import static dev.eventstore.ledger.store.Client.Role.OPERATOR;
import static org.springframework.http.HttpStatus.CREATED;

import java.util.List;
import java.util.UUID;

import dev.eventstore.ledger.store.Client;
import dev.eventstore.ledger.store.Clients;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** API clients and their keys. No idempotency keys here: saving the response would store a secret API key. */
@RestController
@RequestMapping("/v1")
class ClientController {
	private final Clients clients;

	ClientController(Clients clients) {
		this.clients = clients;
	}

	record NewClientRequest(@NotBlank @Size(max = 100) String name, @NotNull Client.Role role) {
	}

	@PostMapping("/clients")
	@ResponseStatus(CREATED)
	Clients.NewClient create(@RequestAttribute Client caller, @Valid @RequestBody NewClientRequest body) {
		require(caller, OPERATOR);
		return clients.create(body.name(), body.role());
	}

	/** The 100 newest. */
	@GetMapping("/clients")
	List<Clients.ClientView> list(@RequestAttribute Client caller) {
		require(caller, OPERATOR);
		return clients.newest();
	}

	@PostMapping("/clients/{id}/revoke")
	Clients.ClientView revoke(@RequestAttribute Client caller, @PathVariable UUID id) {
		require(caller, OPERATOR);
		return clients.revoke(caller, id);
	}

	/** A new key for a client that lost the old one. */
	@PostMapping("/clients/{id}/reset-key")
	Clients.NewClient resetKey(@RequestAttribute Client caller, @PathVariable UUID id) {
		require(caller, OPERATOR);
		return clients.resetKey(id);
	}

	@GetMapping("/me")
	Clients.ClientView me(@RequestAttribute Client caller) {
		return clients.view(caller.id());
	}

	@PostMapping("/me/rotate-key")
	Clients.NewClient rotateKey(@RequestAttribute Client caller, @RequestAttribute String apiKey) {
		return clients.rotateKey(caller, apiKey);
	}
}
