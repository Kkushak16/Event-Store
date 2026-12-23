package dev.eventstore.ledger.domain;

import static org.assertj.core.api.Assertions.assertThat;

import dev.eventstore.ledger.domain.RiskScorer.Decision;
import org.junit.jupiter.api.Test;

class RulesScorerTest {
	private final RulesScorer scorer = new RulesScorer();

	/** A payment that fires no rule: old accounts, a known receiver, an ordinary amount. */
	private static RiskFeatures quiet(long amount, long available, long median, long attempts10m) {
		return new RiskFeatures(amount, available, 10_000, 10_000, attempts10m, attempts10m * amount, attempts10m,
				attempts10m * amount, false, median);
	}

	@Test
	void anOrdinaryPaymentScoresZero() {
		var a = scorer.assess(quiet(100, 10_000, 100, 0));
		assertThat(a.decision()).isEqualTo(Decision.ALLOW);
		assertThat(a.score()).isZero();
		assertThat(a.reasons()).isEmpty();
	}

	@Test
	void tenPaymentsInTenMinutesAreBlockedAsCardTesting() {
		assertThat(scorer.assess(quiet(100, 10_000, 100, 9)).decision()).isEqualTo(Decision.ALLOW);
		var a = scorer.assess(quiet(100, 10_000, 100, 10));
		assertThat(a.decision()).isEqualTo(Decision.BLOCK);
		assertThat(a.reasons()).containsExactly("MANY_PAYMENTS_10_MINUTES");
	}

	@Test
	void tenTimesTheUsualAmountFiresAndJustBelowDoesNot() {
		assertThat(scorer.assess(quiet(1_000, 100_000, 100, 0)).reasons()).containsExactly("AMOUNT_FAR_ABOVE_USUAL");
		assertThat(scorer.assess(quiet(999, 100_000, 100, 0)).reasons()).isEmpty();
		// No history yet: nothing to compare with.
		assertThat(scorer.assess(quiet(1_000_000, 100_000_000, 0, 0)).reasons()).isEmpty();
	}

	@Test
	void ninetyPercentOfTheAvailableMoneyDrainsTheBalance() {
		assertThat(scorer.assess(quiet(900, 1_000, 900, 0)).reasons()).containsExactly("DRAINS_BALANCE");
		assertThat(scorer.assess(quiet(899, 1_000, 899, 0)).reasons()).isEmpty();
	}

	@Test
	void middleScoresGoToReview() {
		// New receiver opened minutes ago, almost everything sent: 100 + 200 + 200.
		var review = scorer.assess(new RiskFeatures(950, 1_000, 10_000, 5, 0, 0, 0, 0, true, 0));
		assertThat(review.score()).isEqualTo(500);
		assertThat(review.decision()).isEqualTo(Decision.REVIEW);
		var allow = scorer.assess(new RiskFeatures(100, 1_000, 10_000, 5, 0, 0, 0, 0, true, 0));
		assertThat(allow.score()).isEqualTo(300);
		assertThat(allow.decision()).isEqualTo(Decision.ALLOW);
	}

	@Test
	void rulesOneHadNoReviewBand() {
		var f = new RiskFeatures(950, 1_000, 10_000, 5, 0, 0, 0, 0, true, 0);
		assertThat(RulesScorer.RULES_1.version()).isEqualTo("rules-1");
		assertThat(RulesScorer.RULES_1.assess(f).decision()).isEqualTo(Decision.ALLOW);
		assertThat(RulesScorer.RULES_1.assess(f).score()).isEqualTo(scorer.assess(f).score());
	}

	@Test
	void accountTakeoverPatternIsBlocked() {
		// New receiver opened minutes ago, almost everything sent, far above the usual payment.
		var a = scorer.assess(new RiskFeatures(9_900, 9_900, 10_000, 5, 1, 100, 1, 100, true, 100));
		assertThat(a.decision()).isEqualTo(Decision.BLOCK);
		assertThat(a.score()).isEqualTo(800);
		assertThat(a.reasons()).containsExactly("AMOUNT_FAR_ABOVE_USUAL", "NEW_RECEIVER", "NEW_RECEIVER_ACCOUNT",
				"DRAINS_BALANCE");
	}

	@Test
	void scoreNeverPassesOneThousandAndHugeAmountsDoNotOverflow() {
		var a = scorer.assess(new RiskFeatures(Long.MAX_VALUE, Long.MAX_VALUE, 0, 0, 50, Long.MAX_VALUE, 50,
				Long.MAX_VALUE, true, 1));
		assertThat(a.score()).isEqualTo(1000);
		assertThat(a.decision()).isEqualTo(Decision.BLOCK);
	}

	@Test
	void sameFeaturesGiveTheSameAssessment() {
		var f = new RiskFeatures(5_000, 6_000, 30, 30, 3, 300, 7, 700, true, 400);
		assertThat(scorer.assess(f)).isEqualTo(new RulesScorer().assess(f));
	}
}
