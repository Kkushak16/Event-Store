package dev.eventstore.ledger.store;

import java.util.UUID;

// Amounts leave the API as strings: JavaScript loses precision above 2^53.
public record TransactionView(UUID transactionId, String type, String currency, String amount, String fee) {
}
