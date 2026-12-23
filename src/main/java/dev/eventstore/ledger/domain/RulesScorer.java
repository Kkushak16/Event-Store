package dev.eventstore.ledger.domain;

import java.util.ArrayList;

/**
 * Named rules that add up to a score. The thresholds are constants, not settings: a different threshold
 * is a different scorer, so it needs a new version, or replaying old decisions would give other answers.
 */
public class RulesScorer implements RiskScorer {
	static final int REVIEW_AT = 500;
	static final int BLOCK_AT = 800;

	@Override
	public String version() {
		return "rules-2";
	}

	@Override
	public Assessment assess(RiskFeatures f) {
		var reasons = new ArrayList<String>();
		int score = 0;
		// Card testing: many payments in a short time, usually small, to find out which details work.
		if (f.attempts10m() >= 10) {
			score += 800;
			reasons.add("MANY_PAYMENTS_10_MINUTES");
		}
		if (f.median30d() > 0 && f.amount() / 10 >= f.median30d()) {
			score += 300;
			reasons.add("AMOUNT_FAR_ABOVE_USUAL");
		}
		if (f.newReceiver()) {
			score += 100;
			reasons.add("NEW_RECEIVER");
		}
		// Mule accounts are opened shortly before they collect money.
		if (f.receiverAgeMinutes() < 60) {
			score += 200;
			reasons.add("NEW_RECEIVER_ACCOUNT");
		}
		if (f.payerAgeMinutes() < 60) {
			score += 100;
			reasons.add("NEW_PAYER_ACCOUNT");
		}
		// At least 90% of what is available. Divided, not multiplied, so huge amounts cannot overflow.
		if (f.amount() >= f.available() - f.available() / 10) {
			score += 200;
			reasons.add("DRAINS_BALANCE");
		}
		score = Math.min(score, 1000);
		Decision decision = score >= BLOCK_AT ? Decision.BLOCK : score >= REVIEW_AT ? Decision.REVIEW : Decision.ALLOW;
		return new Assessment(decision, score, reasons);
	}
}
