package dev.eventstore.ledger.store;

/** A signed group of events. Each batch names the root before it, so none can be removed or reordered. */
public record SealBatch(long number, String previousRoot, String root, int eventCount, String sealedAt,
		String signature) {

	static final String NO_PREVIOUS_ROOT = "0".repeat(64);

	/** The exact text that is signed. verify/verify.mjs builds the same text. */
	static String statement(long number, String previousRoot, String root, int eventCount, String sealedAt) {
		return String.join("\n", "event-store-seal-v1", "" + number, previousRoot, root, "" + eventCount, sealedAt);
	}

	String statement() {
		return statement(number, previousRoot, root, eventCount, sealedAt);
	}
}
