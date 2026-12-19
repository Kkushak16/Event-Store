package dev.eventstore.ledger.store;

import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.NOT_FOUND;
import static org.springframework.http.HttpStatus.UNPROCESSABLE_CONTENT;

import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import dev.eventstore.ledger.domain.AccountKind;
import dev.eventstore.ledger.domain.Direction;
import dev.eventstore.ledger.domain.LedgerEvent;
import dev.eventstore.ledger.domain.LedgerEvent.AccountOpened;
import dev.eventstore.ledger.domain.LedgerEvent.FundsDeposited;
import dev.eventstore.ledger.domain.LedgerEvent.MoneyMoved;
import dev.eventstore.ledger.domain.LedgerEvent.TransferPosted;
import dev.eventstore.ledger.domain.Posting;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/** Every write is one database transaction: a crash leaves all of it or none of it. */
@Service
public class Ledger {
	private static final int PAGE_SIZE = 50;
	private static final String ACCOUNT = """
			SELECT a.id, a.kind, a.currency, a.owner_id, b.balance, b.min_balance
			FROM accounts a JOIN account_balances b ON b.account_id = a.id
			""";

	private final JdbcClient db;
	private final JsonMapper json;
	private final int merchantFeeBps;

	Ledger(JdbcClient db, JsonMapper json, @Value("${ledger.merchant-fee-bps}") int merchantFeeBps) {
		this.db = db;
		this.json = json;
		this.merchantFeeBps = merchantFeeBps;
	}

	// Amounts leave the API as strings: JavaScript loses precision above 2^53.
	public record AccountView(UUID accountId, AccountKind kind, String currency, String balance) {
	}

	public record TransactionView(UUID transactionId, String type, String currency, String amount, String fee) {
	}

	public record EntryView(long id, UUID transactionId, String type, Direction direction, String amount,
			OffsetDateTime recordedAt) {
	}

	/** Pass nextBefore as ?before= to get the next page. Null means there is none. */
	public record Statement(List<EntryView> entries, Long nextBefore) {
	}

	private record Account(UUID id, AccountKind kind, String currency, UUID ownerId, long balance, Long minBalance) {
	}

	@Transactional
	public String openAccount(Client caller, String key, AccountKind kind, String currency) {
		return once(caller, key, List.of("openAccount", kind, currency), () -> {
			if (db.sql("SELECT code FROM currencies WHERE code = ?").param(currency).query(String.class).list().isEmpty()) {
				throw new ResponseStatusException(BAD_REQUEST, "Unsupported currency");
			}
			var event = new AccountOpened(UUID.randomUUID(), kind, currency, caller.id(), 0L);
			long seq = append(caller, event);
			db.sql("INSERT INTO accounts (id, kind, currency, owner_id) VALUES (?, ?, ?, ?)")
				.params(event.accountId(), kind.name(), currency, caller.id())
				.update();
			db.sql("INSERT INTO account_balances (account_id, min_balance, last_event_seq) VALUES (?, ?, ?)")
				.params(event.accountId(), event.minBalance(), seq)
				.update();
			return new AccountView(event.accountId(), kind, currency, "0");
		});
	}

	@Transactional
	public String deposit(Client caller, String key, UUID accountId, long amount) {
		return once(caller, key, List.of("deposit", accountId, amount), () -> {
			Account account = customerAccount(accountId);
			UUID cash = systemAccount(AccountKind.PLATFORM_CASH, account.currency());
			return post(caller, new FundsDeposited(UUID.randomUUID(), cash, accountId, account.currency(), amount));
		});
	}

	@Transactional
	public String transfer(Client caller, String key, UUID from, UUID to, long amount) {
		return once(caller, key, List.of("transfer", from, to, amount), () -> {
			if (from.equals(to)) {
				throw new ResponseStatusException(BAD_REQUEST, "Accounts must be different");
			}
			Account source = customerAccount(from);
			if (!caller.id().equals(source.ownerId())) {
				throw notFound();
			}
			Account target = customerAccount(to);
			if (!source.currency().equals(target.currency())) {
				throw new ResponseStatusException(UNPROCESSABLE_CONTENT, "Accounts have different currencies");
			}
			UUID fees = systemAccount(AccountKind.FEE_REVENUE, source.currency());
			int feeBps = target.kind() == AccountKind.MERCHANT ? merchantFeeBps : 0;
			return post(caller,
					new TransferPosted(UUID.randomUUID(), from, to, fees, source.currency(), amount, feeBps));
		});
	}

	public AccountView account(Client caller, UUID id) {
		Account a = readable(caller, id);
		return new AccountView(a.id(), a.kind(), a.currency(), Long.toString(a.balance()));
	}

	public Statement statement(Client caller, UUID id, long before) {
		readable(caller, id);
		var entries = db.sql("""
				SELECT e.id, e.transaction_id, ev.type, e.direction, e.amount::text AS amount, ev.recorded_at
				FROM entries e
				JOIN transactions t ON t.id = e.transaction_id
				JOIN events ev ON ev.seq = t.event_seq
				WHERE e.account_id = ? AND e.id < ?
				ORDER BY e.id DESC LIMIT ?""").params(id, before, PAGE_SIZE).query(EntryView.class).list();
		return new Statement(entries, entries.size() < PAGE_SIZE ? null : entries.getLast().id());
	}

	/**
	 * Runs the work at most once per key. A concurrent duplicate blocks on the primary key until the
	 * first request commits. A rejected request rolls the key back too, so a retry is checked again.
	 */
	private String once(Client caller, String key, List<?> request, Supplier<?> work) {
		byte[] hash = Hash.sha256(json.writeValueAsString(request));
		int inserted = db.sql("""
				INSERT INTO idempotency_keys (client_id, key, request_hash) VALUES (?, ?, ?)
				ON CONFLICT DO NOTHING""").params(caller.id(), key, hash).update();
		if (inserted == 0) {
			var saved = db.sql("SELECT request_hash, response FROM idempotency_keys WHERE client_id = ? AND key = ?")
				.params(caller.id(), key)
				.query((rs, n) -> Map.entry(rs.getBytes(1), rs.getString(2)))
				.single();
			if (!Arrays.equals(saved.getKey(), hash)) {
				throw new ResponseStatusException(UNPROCESSABLE_CONTENT,
						"Idempotency-Key was already used for a different request");
			}
			return saved.getValue();
		}
		String response = json.writeValueAsString(work.get());
		db.sql("UPDATE idempotency_keys SET response = ? WHERE client_id = ? AND key = ?")
			.params(response, caller.id(), key)
			.update();
		return response;
	}

	private TransactionView post(Client caller, MoneyMoved event) {
		List<Posting> postings = event.postings();
		// Customer accounts are locked first, in account order, which prevents deadlocks. The event gets
		// its number while holding the locks, so event order matches balance order for these accounts.
		Map<UUID, Account> accounts = db
			.sql(ACCOUNT + "WHERE a.id IN (:ids) AND b.min_balance IS NOT NULL ORDER BY a.id FOR UPDATE OF b")
			.param("ids", postings.stream().map(Posting::accountId).toList())
			.query(Account.class)
			.list()
			.stream()
			.collect(Collectors.toMap(Account::id, Function.identity()));
		for (Posting p : postings) {
			Account a = accounts.computeIfAbsent(p.accountId(), this::find);
			if (a.minBalance() != null
					&& a.balance() + a.kind().change(p.direction(), p.amount()) < a.minBalance()) {
				throw new ResponseStatusException(UNPROCESSABLE_CONTENT, "Insufficient funds");
			}
		}
		long seq = append(caller, event);
		db.sql("INSERT INTO transactions (id, event_seq) VALUES (?, ?)").params(event.transactionId(), seq).update();
		for (Posting p : postings) {
			db.sql("""
					INSERT INTO entries (transaction_id, account_id, currency, direction, amount)
					VALUES (?, ?, ?, ?, ?)""")
				.params(event.transactionId(), p.accountId(), event.currency(), p.direction().name(), p.amount())
				.update();
		}
		// System accounts are shared by everyone and have no minimum to check, so they are updated last
		// to hold their lock briefly. Their events may apply out of order, hence greatest().
		postings.stream().sorted(Comparator.comparing(p -> !accounts.get(p.accountId()).kind().isCustomer())).forEach(p -> db
			.sql("""
					UPDATE account_balances SET balance = balance + ?, last_event_seq = greatest(last_event_seq, ?)
					WHERE account_id = ?""")
			.params(accounts.get(p.accountId()).kind().change(p.direction(), p.amount()), seq, p.accountId())
			.update());
		return switch (event) {
			case FundsDeposited d -> view(d, d.amount(), 0);
			case TransferPosted t -> view(t, t.amount(), t.fee());
		};
	}

	private static TransactionView view(MoneyMoved event, long amount, long fee) {
		return new TransactionView(event.transactionId(), event.getClass().getSimpleName(), event.currency(),
				Long.toString(amount), Long.toString(fee));
	}

	private long append(Client caller, LedgerEvent event) {
		return db.sql("INSERT INTO events (type, payload, actor_id) VALUES (?, ?::jsonb, ?) RETURNING seq")
			.params(event.getClass().getSimpleName(), json.writeValueAsString(event), caller.id())
			.query(Long.class)
			.single();
	}

	private Account readable(Client caller, UUID id) {
		Account a = find(id);
		if (caller.role() == Client.Role.CLIENT && !caller.id().equals(a.ownerId())) {
			throw notFound();
		}
		return a;
	}

	private Account customerAccount(UUID id) {
		Account a = find(id);
		if (!a.kind().isCustomer()) {
			throw notFound();
		}
		return a;
	}

	private Account find(UUID id) {
		return db.sql(ACCOUNT + "WHERE a.id = ?").param(id).query(Account.class).optional().orElseThrow(Ledger::notFound);
	}

	private UUID systemAccount(AccountKind kind, String currency) {
		return db.sql("SELECT id FROM accounts WHERE kind = ? AND currency = ?")
			.params(kind.name(), currency)
			.query(UUID.class)
			.single();
	}

	/** Also used for other people's accounts, so a caller cannot find out which IDs exist. */
	private static ResponseStatusException notFound() {
		return new ResponseStatusException(NOT_FOUND, "Account not found");
	}
}
