package dev.eventstore.ledger.store;

import static dev.eventstore.ledger.store.Journal.notFound;
import static dev.eventstore.ledger.store.Journal.rejected;
import static org.springframework.http.HttpStatus.BAD_REQUEST;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import dev.eventstore.ledger.domain.AccountKind;
import dev.eventstore.ledger.domain.AccountStatus;
import dev.eventstore.ledger.domain.Direction;
import dev.eventstore.ledger.domain.RiskScorer;
import dev.eventstore.ledger.domain.LedgerEvent.AccountOpened;
import dev.eventstore.ledger.domain.LedgerEvent.AccountStatusChanged;
import dev.eventstore.ledger.domain.LedgerEvent.FundsDeposited;
import dev.eventstore.ledger.domain.LedgerEvent.RiskChecked;
import dev.eventstore.ledger.domain.LedgerEvent.TransferPosted;
import dev.eventstore.ledger.store.Journal.Account;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** Accounts, deposits, transfers and balances. */
@Service
@Transactional
public class Ledger {
	private static final int PAGE_SIZE = 50;

	private final JdbcClient db;
	private final Journal journal;
	private final RiskCheck risk;
	private final int merchantFeeBps;

	Ledger(JdbcClient db, Journal journal, RiskCheck risk, @Value("${ledger.merchant-fee-bps}") int merchantFeeBps) {
		this.db = db;
		this.journal = journal;
		this.risk = risk;
		this.merchantFeeBps = merchantFeeBps;
	}

	public record AccountView(UUID accountId, AccountKind kind, String currency, AccountStatus status, String balance,
			String held, String available) {

		static AccountView of(Account a) {
			return new AccountView(a.id(), a.kind(), a.currency(), a.status(), Long.toString(a.balance()),
					Long.toString(a.held()), Long.toString(a.balance() - a.held()));
		}
	}

	/** The balance at asOf, according to what had been recorded by knownAt. */
	public record PastBalance(UUID accountId, String currency, String balance, Instant asOf, Instant knownAt) {
	}

	public record EntryView(long id, UUID transactionId, String type, Direction direction, String amount,
			OffsetDateTime effectiveAt, OffsetDateTime recordedAt) {
	}

	/** Pass nextBefore as ?before= to get the next page. Null means there is none. */
	public record Statement(List<EntryView> entries, Long nextBefore) {
	}

	/** Corrects is the transaction that this one reverses or refunds. */
	public record TransactionDetails(UUID transactionId, String type, OffsetDateTime effectiveAt,
			OffsetDateTime recordedAt, UUID corrects, List<EntryLine> entries) {
	}

	public record EntryLine(UUID accountId, AccountKind kind, String currency, Direction direction, String amount) {
	}

	private record Head(String type, OffsetDateTime effectiveAt, OffsetDateTime recordedAt, UUID corrects) {
	}

	private record Total(Direction direction, long amount) {
	}

	public String openAccount(Client caller, String key, AccountKind kind, String currency) {
		return journal.once(caller, key, List.of("openAccount", kind, currency), () -> {
			if (db.sql("SELECT code FROM currencies WHERE code = ?").param(currency).query(String.class).list().isEmpty()) {
				throw new ResponseStatusException(BAD_REQUEST, "Unsupported currency");
			}
			var event = new AccountOpened(UUID.randomUUID(), kind, currency, caller.id(), 0L);
			long seq = journal.append(caller, event, null);
			db.sql("INSERT INTO accounts (id, kind, currency, owner_id) VALUES (?, ?, ?, ?)")
				.params(event.accountId(), kind.name(), currency, caller.id())
				.update();
			db.sql("INSERT INTO account_balances (account_id, min_balance, last_event_seq) VALUES (?, ?, ?)")
				.params(event.accountId(), event.minBalance(), seq)
				.update();
			return AccountView.of(journal.find(event.accountId()));
		});
	}

	public String changeStatus(Client caller, String key, UUID id, AccountStatus status) {
		return journal.once(caller, key, List.of("changeStatus", id, status), () -> {
			journal.customerAccount(id);
			Account account = journal.lock(id).get(id);
			if (account.status() == AccountStatus.CLOSED) {
				throw rejected("Account is closed");
			}
			if (status == AccountStatus.CLOSED) {
				// A new hold also locks the receiver, so none can appear after this check.
				boolean expectsMoney = db.sql("SELECT EXISTS (SELECT FROM holds WHERE to_account_id = ? AND status = 'PLACED')")
					.param(id)
					.query(Boolean.class)
					.single();
				if (account.balance() != 0 || account.held() != 0 || expectsMoney) {
					throw rejected("Account must be empty and have no open holds");
				}
			}
			long seq = journal.append(caller, new AccountStatusChanged(id, status), null);
			journal.tellOwners(seq, List.of(id), null);
			db.sql("UPDATE account_balances SET status = ? WHERE account_id = ?").params(status.name(), id).update();
			return AccountView.of(journal.find(id));
		});
	}

	/** A deposit can be backdated, for money that reached the bank earlier. */
	public String deposit(Client caller, String key, UUID accountId, long amount, Instant effectiveAt) {
		return journal.once(caller, key, Arrays.asList("deposit", accountId, amount, effectiveAt), () -> {
			Account account = journal.customerAccount(accountId);
			UUID cash = journal.systemAccount(AccountKind.PLATFORM_CASH, account.currency());
			return journal.post(caller,
					new FundsDeposited(UUID.randomUUID(), cash, accountId, account.currency(), amount),
					journal.lock(accountId), effectiveAt);
		});
	}

	/** How long an operator has to review a held payment before the money goes back to the payer. */
	static final Duration REVIEW_TIME = Duration.ofHours(24);

	/**
	 * A customer's own payment, scored by the risk check first. A payment sent to review becomes a hold, with
	 * the payment's id, until an operator decides: HTTP 202.
	 */
	@Transactional(noRollbackFor = RiskBlocked.class)
	public Journal.Reply transfer(Client caller, String key, UUID from, UUID to, long amount) {
		return transfer(caller, key, from, to, amount, true);
	}

	/** Without the risk check for a standing order: its owner authorised it in advance. */
	@Transactional(noRollbackFor = RiskBlocked.class)
	Journal.Reply transfer(Client caller, String key, UUID from, UUID to, long amount, boolean riskCheck) {
		return journal.reply(caller, key, List.of("transfer", from, to, amount), () -> {
			Account target = receiverFor(caller, from, to);
			UUID transactionId = UUID.randomUUID();
			RiskChecked risk = riskCheck
					? this.risk.check(caller, RiskChecked.Subject.TRANSFER, transactionId, from, target, amount) : null;
			var accounts = journal.lock(from, to);
			if (risk != null && risk.decision() == RiskScorer.Decision.REVIEW) {
				Instant expiresAt = journal.placeHold(caller, transactionId, accounts, from, to, amount, REVIEW_TIME);
				return new Journal.Accepted(new Holds.HoldView(transactionId, "PLACED", from, to, target.currency(),
						Long.toString(amount), expiresAt.atOffset(ZoneOffset.UTC), TransactionView.RiskView.of(risk)));
			}
			accounts.get(from).requireActive();
			return journal.post(caller, new TransferPosted(transactionId, from, to, feeAccount(target),
					target.currency(), amount, feeBps(target)), accounts, null).withRisk(risk);
		});
	}

	/** Checks that the caller may pay from one account to the other. These facts never change. */
	Account receiverFor(Client caller, UUID from, UUID to) {
		if (from.equals(to)) {
			throw new ResponseStatusException(BAD_REQUEST, "Accounts must be different");
		}
		Account source = journal.customerAccount(from);
		if (!caller.id().equals(source.ownerId())) {
			throw notFound("Account");
		}
		Account target = journal.customerAccount(to);
		if (!source.currency().equals(target.currency())) {
			throw rejected("Accounts have different currencies");
		}
		return target;
	}

	UUID feeAccount(Account receiver) {
		return journal.systemAccount(AccountKind.FEE_REVENUE, receiver.currency());
	}

	int feeBps(Account receiver) {
		return receiver.kind() == AccountKind.MERCHANT ? merchantFeeBps : 0;
	}

	@Transactional(readOnly = true)
	public AccountView account(Client caller, UUID id) {
		return AccountView.of(readable(caller, id));
	}

	// shortcut: sums every entry of the account, add daily snapshots when accounts get long histories.
	@Transactional(readOnly = true)
	public PastBalance balanceAt(Client caller, UUID id, Instant asOf, Instant knownAt) {
		Account a = readable(caller, id);
		long balance = db.sql("""
				SELECT e.direction, sum(e.amount)::bigint AS amount
				FROM entries e
				JOIN transactions t ON t.id = e.transaction_id
				JOIN events ev ON ev.seq = t.event_seq
				WHERE e.account_id = ? AND ev.effective_at <= ? AND ev.recorded_at <= ?
				GROUP BY e.direction""")
			.params(id, asOf.atOffset(ZoneOffset.UTC), knownAt.atOffset(ZoneOffset.UTC))
			.query(Total.class)
			.list()
			.stream()
			.mapToLong(t -> a.kind().change(t.direction(), t.amount()))
			.sum();
		return new PastBalance(id, a.currency(), Long.toString(balance), asOf, knownAt);
	}

	@Transactional(readOnly = true)
	public Statement statement(Client caller, UUID id, long before) {
		readable(caller, id);
		var entries = db.sql("""
				SELECT e.id, e.transaction_id, ev.type, e.direction, e.amount::text AS amount,
				       ev.effective_at, ev.recorded_at
				FROM entries e
				JOIN transactions t ON t.id = e.transaction_id
				JOIN events ev ON ev.seq = t.event_seq
				WHERE e.account_id = ? AND e.id < ?
				ORDER BY e.id DESC LIMIT ?""").params(id, before, PAGE_SIZE).query(EntryView.class).list();
		return new Statement(entries, entries.size() < PAGE_SIZE ? null : entries.getLast().id());
	}

	/** The caller's accounts. Staff get the 100 accounts that changed last, system accounts included. */
	@Transactional(readOnly = true)
	public List<AccountView> accounts(Client caller) {
		return db.sql("""
				SELECT a.id, a.kind, a.currency, b.status, a.owner_id, b.balance, b.held, b.min_balance
				FROM accounts a JOIN account_balances b ON b.account_id = a.id
				WHERE ? OR a.owner_id = ? ORDER BY b.last_event_seq DESC LIMIT 100""")
			.params(caller.role() != Client.Role.CLIENT, caller.id())
			.query(Account.class)
			.list()
			.stream()
			.map(AccountView::of)
			.toList();
	}

	@Transactional(readOnly = true)
	public TransactionDetails transaction(Client caller, UUID id) {
		Head head = db.sql("""
				SELECT ev.type, ev.effective_at, ev.recorded_at, coalesce(t.reverses_id, t.refunds_id) AS corrects
				FROM transactions t JOIN events ev ON ev.seq = t.event_seq
				WHERE t.id = ? AND (? OR EXISTS (
				    SELECT FROM entries e JOIN accounts a ON a.id = e.account_id
				    WHERE e.transaction_id = t.id AND a.owner_id = ?))""")
			.params(id, caller.role() != Client.Role.CLIENT, caller.id())
			.query(Head.class)
			.optional()
			.orElseThrow(() -> notFound("Transaction"));
		var lines = db.sql("""
				SELECT e.account_id, a.kind, e.currency, e.direction, e.amount::text AS amount
				FROM entries e JOIN accounts a ON a.id = e.account_id WHERE e.transaction_id = ? ORDER BY e.id""")
			.param(id)
			.query(EntryLine.class)
			.list();
		return new TransactionDetails(id, head.type(), head.effectiveAt(), head.recordedAt(), head.corrects(), lines);
	}

	/** The newest 10,000 entries for a spreadsheet, with amounts in whole units. */
	@Transactional(readOnly = true)
	public String csv(Client caller, UUID id) {
		Account a = readable(caller, id);
		int decimals = db.sql("SELECT exponent FROM currencies WHERE code = ?").param(a.currency()).query(Integer.class).single();
		return "effective_at,recorded_at,type,transaction_id,currency,change\n" + db.sql("""
				SELECT e.id, e.transaction_id, ev.type, e.direction, e.amount::text AS amount,
				       ev.effective_at, ev.recorded_at
				FROM entries e
				JOIN transactions t ON t.id = e.transaction_id
				JOIN events ev ON ev.seq = t.event_seq
				WHERE e.account_id = ? ORDER BY e.id DESC LIMIT 10000""")
			.param(id)
			.query(EntryView.class)
			.stream()
			.map(e -> String.join(",", e.effectiveAt().toString(), e.recordedAt().toString(), e.type(),
					e.transactionId().toString(), a.currency(),
					BigDecimal.valueOf(a.kind().change(e.direction(), Long.parseLong(e.amount())), decimals).toPlainString())
					+ "\n")
			.collect(Collectors.joining());
	}

	Account readable(Client caller, UUID id) {
		Account a = journal.find(id);
		if (caller.role() == Client.Role.CLIENT && !caller.id().equals(a.ownerId())) {
			throw notFound("Account");
		}
		return a;
	}
}
