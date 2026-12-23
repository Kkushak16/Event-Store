package dev.eventstore.ledger.domain;

/**
 * What the ledger knew about a payment at the moment it was scored. Stored in the RiskChecked event, so a
 * scorer can be replayed on exactly the same input. Field names are the stored format.
 *
 * @param amount this payment, in minor units
 * @param available the payer's balance minus holds, before this payment
 * @param payerAgeMinutes minutes since the payer's account was opened
 * @param receiverAgeMinutes minutes since the receiver's account was opened
 * @param attempts10m scored payments from this payer in the last 10 minutes, blocked ones included
 * @param attemptTotal10m their total amount
 * @param attempts24h the same over 24 hours
 * @param attemptTotal24h their total amount
 * @param newReceiver true when the payer has never paid this receiver
 * @param median30d the payer's median payment over 30 days, 0 when there is none
 */
public record RiskFeatures(long amount, long available, long payerAgeMinutes, long receiverAgeMinutes,
		long attempts10m, long attemptTotal10m, long attempts24h, long attemptTotal24h, boolean newReceiver,
		long median30d) {
}
