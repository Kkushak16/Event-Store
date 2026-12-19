package dev.eventstore.ledger.domain;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import dev.eventstore.ledger.domain.LedgerEvent.AccountOpened;
import dev.eventstore.ledger.domain.LedgerEvent.AccountStatusChanged;

/** Rebuilds the state of all accounts in memory, from events in the order they were recorded. */
public class Replay {
	private final Map<UUID, AccountOpened> accounts = new HashMap<>();
	private final Map<UUID, BalanceChange> balances = new HashMap<>();
	private final Map<UUID, AccountStatus> statuses = new HashMap<>();

	public void apply(LedgerEvent event) {
		if (event instanceof AccountOpened a) {
			accounts.put(a.accountId(), a);
			balances.put(a.accountId(), BalanceChange.NONE);
			statuses.put(a.accountId(), AccountStatus.ACTIVE);
		}
		if (event instanceof AccountStatusChanged s) {
			statuses.put(s.accountId(), s.status());
		}
		changes(event).forEach((id, change) -> balances.merge(id, change, BalanceChange::plus));
	}

	Map<UUID, BalanceChange> changes(LedgerEvent event) {
		return event.changes(id -> accounts.get(id).kind());
	}

	public Map<UUID, AccountOpened> accounts() {
		return Collections.unmodifiableMap(accounts);
	}

	public Map<UUID, BalanceChange> balances() {
		return Collections.unmodifiableMap(balances);
	}

	public AccountStatus status(UUID account) {
		return statuses.get(account);
	}
}
