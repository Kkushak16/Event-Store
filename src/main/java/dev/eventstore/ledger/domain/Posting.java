package dev.eventstore.ledger.domain;

import java.util.UUID;

/** One side of a transaction. The amount is in minor units and always positive. */
public record Posting(UUID accountId, Direction direction, long amount) {
}
