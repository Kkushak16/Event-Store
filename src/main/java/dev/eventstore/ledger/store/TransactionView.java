package dev.eventstore.ledger.store;

import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.eventstore.ledger.domain.LedgerEvent.RiskChecked;

// Amounts leave the API as strings: JavaScript loses precision above 2^53.
public record TransactionView(UUID transactionId, String type, String currency, String amount, String fee,
		@JsonInclude(JsonInclude.Include.NON_NULL) RiskView risk) {

	TransactionView(UUID transactionId, String type, String currency, String amount, String fee) {
		this(transactionId, type, currency, amount, fee, null);
	}

	TransactionView withRisk(RiskChecked check) {
		return new TransactionView(transactionId, type, currency, amount, fee, RiskView.of(check));
	}

	/** The risk decision about a payment. Null when the check is switched off. */
	public record RiskView(UUID checkId, String decision, int score, List<String> reasons, String scorerVersion) {

		static RiskView of(RiskChecked check) {
			return check == null ? null
					: new RiskView(check.checkId(), check.decision().name(), check.score(), check.reasons(),
							check.scorerVersion());
		}
	}
}
