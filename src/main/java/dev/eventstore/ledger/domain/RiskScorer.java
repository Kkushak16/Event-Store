package dev.eventstore.ledger.domain;

import java.util.List;

/**
 * Advises on a payment. It never moves money: the ledger's own checks still decide. The same version and
 * features must always give the same assessment, so that a fork can replay old decisions.
 */
public interface RiskScorer {

	enum Decision {
		ALLOW, REVIEW, BLOCK
	}

	/** @param score 0 (no risk) to 1000 */
	record Assessment(Decision decision, int score, List<String> reasons) {
	}

	/** Changes whenever the scoring changes, including a threshold. */
	String version();

	Assessment assess(RiskFeatures features);
}
