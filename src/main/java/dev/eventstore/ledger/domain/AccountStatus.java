package dev.eventstore.ledger.domain;

public enum AccountStatus {
	ACTIVE,
	/** The owner cannot send money or place holds. Money can still arrive, and existing holds stay valid. */
	FROZEN,
	/** Nothing can move. Final. */
	CLOSED
}
