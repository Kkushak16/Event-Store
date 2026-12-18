package dev.eventstore.ledger.store;

import java.util.UUID;

/** An authenticated API caller. */
public record Client(UUID id, Role role) {
	public enum Role {
		CLIENT, OPERATOR, AUDITOR
	}
}
