package dev.eventstore.ledger.store;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Map;
import java.util.TreeSet;

import dev.eventstore.ledger.domain.LinearScorer;
import dev.eventstore.ledger.domain.RiskScorer;
import dev.eventstore.ledger.domain.RulesScorer;
import tools.jackson.databind.json.JsonMapper;

/** Every scorer by version. A version always gives the same answers, so old decisions can be replayed. */
final class RiskScorers {
	static final Map<String, RiskScorer> ALL = Map.of("rules-1", RulesScorer.RULES_1, "rules-2", new RulesScorer(),
			"linear-1", linear("/risk/linear-1.json"));

	private RiskScorers() {
	}

	/** Throws when the version is unknown, so a typo in the settings stops the application from starting. */
	static RiskScorer get(String version) {
		RiskScorer scorer = ALL.get(version);
		if (scorer == null) {
			throw new IllegalArgumentException("Unknown scorer " + version + ", known: " + new TreeSet<>(ALL.keySet()));
		}
		return scorer;
	}

	private static RiskScorer linear(String resource) {
		try (InputStream in = RiskScorers.class.getResourceAsStream(resource)) {
			if (in == null) {
				throw new IllegalStateException("Missing " + resource + ": run scripts/risk/train.py");
			}
			return new LinearScorer(JsonMapper.builder().build().readValue(in, LinearScorer.Model.class));
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}
}
