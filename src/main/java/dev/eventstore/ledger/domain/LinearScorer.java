package dev.eventstore.ledger.domain;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.IntStream;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * A logistic regression trained offline by scripts/risk/train.py on synthetic payments. Java only loads the
 * weights: there is no Python at run time. The inputs and the arithmetic must match train.py step by step,
 * which LinearScorerTest checks against scores the script wrote.
 */
public class LinearScorer implements RiskScorer {
	static final int REVIEW_AT = 500;
	static final int BLOCK_AT = 800;
	/** An input adds to the reasons when it raises the log-odds of fraud by at least this much. */
	private static final double REASON_AT = 0.5;
	private static final int REASONS = 3;

	/** The file train.py writes. Extra fields, such as the evaluation, are only for people. */
	@JsonIgnoreProperties(ignoreUnknown = true)
	public record Model(String version, List<String> names, double bias, double[] weights) {
	}

	private final Model model;

	public LinearScorer(Model model) {
		if (model.names().size() != 8 || model.weights().length != 8) {
			throw new IllegalArgumentException("Expected 8 inputs, got " + model.names() + " " + model.weights().length);
		}
		this.model = model;
	}

	@Override
	public String version() {
		return model.version();
	}

	/** Same as inputs() in train.py. */
	static double[] inputs(RiskFeatures f) {
		double vsUsual = f.median30d() > 0
				? Math.max(-5.0, Math.min(5.0, Math.log((double) f.amount() / f.median30d()))) : 0.0;
		return new double[] { Math.log1p(f.attempts10m()), Math.log1p(f.attempts24h()), f.newReceiver() ? 1.0 : 0.0,
				f.receiverAgeMinutes() < 60 ? 1.0 : 0.0, f.payerAgeMinutes() < 24 * 60 ? 1.0 : 0.0,
				Math.min((double) f.amount() / Math.max(f.available(), 1), 2.0), vsUsual,
				f.median30d() == 0 ? 1.0 : 0.0 };
	}

	@Override
	public Assessment assess(RiskFeatures f) {
		double[] x = inputs(f);
		double z = model.bias();
		for (int i = 0; i < x.length; i++) {
			z += model.weights()[i] * x[i];
		}
		int score = (int) Math.floor(1.0 / (1.0 + Math.exp(-z)) * 1000 + 0.5);
		List<String> reasons = new ArrayList<>(IntStream.range(0, x.length)
			.filter(i -> model.weights()[i] * x[i] >= REASON_AT)
			.boxed()
			.sorted(Comparator.comparingDouble(i -> -model.weights()[i] * x[i]))
			.limit(REASONS)
			.map(model.names()::get)
			.toList());
		Decision decision = score >= BLOCK_AT ? Decision.BLOCK : score >= REVIEW_AT ? Decision.REVIEW : Decision.ALLOW;
		return new Assessment(decision, score, reasons);
	}
}
