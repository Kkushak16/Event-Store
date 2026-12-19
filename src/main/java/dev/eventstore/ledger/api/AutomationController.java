package dev.eventstore.ledger.api;

import static dev.eventstore.ledger.api.LedgerController.AMOUNT;
import static dev.eventstore.ledger.api.LedgerController.KEY;
import static dev.eventstore.ledger.api.LedgerController.require;
import static dev.eventstore.ledger.store.Client.Role.CLIENT;
import static org.springframework.http.HttpStatus.ACCEPTED;
import static org.springframework.http.HttpStatus.CREATED;
import static org.springframework.http.HttpStatus.NO_CONTENT;
import static org.springframework.http.MediaType.APPLICATION_JSON_VALUE;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import dev.eventstore.ledger.store.Client;
import dev.eventstore.ledger.store.StandingOrders;
import dev.eventstore.ledger.store.Webhooks;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Things that the ledger does later for a client: repeated payments and webhook messages. */
@RestController
@RequestMapping("/v1")
class AutomationController {
	private final StandingOrders orders;
	private final Webhooks webhooks;

	AutomationController(StandingOrders orders, Webhooks webhooks) {
		this.orders = orders;
		this.webhooks = webhooks;
	}

	/** Without firstRunAt, the first payment is made now. Without maxRuns, it repeats until cancelled. */
	record StandingOrderRequest(@NotNull UUID fromAccountId, @NotNull UUID toAccountId,
			@NotNull @Pattern(regexp = AMOUNT) String amount, @NotNull StandingOrders.Every every, Instant firstRunAt,
			@Min(1) @Max(1000) Integer maxRuns) {
	}

	record WebhookRequest(@NotBlank @Size(max = 2000) String url) {
	}

	@PostMapping(path = "/standing-orders", produces = APPLICATION_JSON_VALUE)
	@ResponseStatus(CREATED)
	String createOrder(@RequestAttribute Client caller, @RequestHeader(KEY) @NotBlank @Size(max = 255) String key,
			@Valid @RequestBody StandingOrderRequest body) {
		require(caller, CLIENT);
		return orders.create(caller, key, body.fromAccountId(), body.toAccountId(), Long.parseLong(body.amount()),
				body.every(), body.firstRunAt(), body.maxRuns());
	}

	@GetMapping("/standing-orders")
	List<StandingOrders.OrderView> orders(@RequestAttribute Client caller) {
		return orders.list(caller);
	}

	@DeleteMapping("/standing-orders/{id}")
	StandingOrders.OrderView cancelOrder(@RequestAttribute Client caller, @PathVariable UUID id) {
		return orders.cancel(caller, id);
	}

	@PostMapping(path = "/webhooks", produces = APPLICATION_JSON_VALUE)
	@ResponseStatus(CREATED)
	String createWebhook(@RequestAttribute Client caller, @RequestHeader(KEY) @NotBlank @Size(max = 255) String key,
			@Valid @RequestBody WebhookRequest body) {
		require(caller, CLIENT);
		return webhooks.create(caller, key, body.url());
	}

	@GetMapping("/webhooks")
	List<Webhooks.WebhookView> webhooks(@RequestAttribute Client caller) {
		return webhooks.list(caller);
	}

	@DeleteMapping("/webhooks/{id}")
	@ResponseStatus(NO_CONTENT)
	void deleteWebhook(@RequestAttribute Client caller, @PathVariable UUID id) {
		webhooks.delete(caller, id);
	}

	/** The 50 newest messages and how their delivery went. */
	@GetMapping("/webhooks/{id}/deliveries")
	List<Webhooks.DeliveryView> deliveries(@RequestAttribute Client caller, @PathVariable UUID id) {
		return webhooks.deliveries(caller, id);
	}

	@PostMapping("/webhooks/{id}/deliveries/{deliveryId}/retry")
	@ResponseStatus(ACCEPTED)
	void retry(@RequestAttribute Client caller, @PathVariable UUID id, @PathVariable UUID deliveryId) {
		webhooks.redeliver(caller, id, deliveryId);
	}
}
