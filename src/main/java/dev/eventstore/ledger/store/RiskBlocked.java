package dev.eventstore.ledger.store;

import static org.springframework.http.HttpStatus.UNPROCESSABLE_CONTENT;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import org.springframework.web.server.ResponseStatusException;

/**
 * The risk check blocked a payment. Unlike other rejections, the transaction still commits: the decision is
 * recorded, and a retry with the same Idempotency-Key gets this same answer without being scored again.
 */
public class RiskBlocked extends ResponseStatusException {
	static final int STATUS = UNPROCESSABLE_CONTENT.value();

	/** Saved with the idempotency key, to rebuild the same response for a retry. */
	record Block(UUID checkId, int score, List<String> reasons) {
	}

	private final transient Block block;

	RiskBlocked(Block block) {
		super(UNPROCESSABLE_CONTENT, "Payment blocked by the risk check");
		this.block = block;
		getBody().setType(URI.create("urn:event-store:risk-blocked"));
		getBody().setProperty("checkId", block.checkId());
		getBody().setProperty("score", block.score());
		getBody().setProperty("reasons", block.reasons());
	}

	Block block() {
		return block;
	}
}
