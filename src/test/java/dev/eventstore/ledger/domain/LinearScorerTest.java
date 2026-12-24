package dev.eventstore.ledger.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;

import dev.eventstore.ledger.domain.RiskScorer.Decision;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** Java must give exactly the scores scripts/risk/train.py gave, or the trained model is not the one running. */
class LinearScorerTest {

	record Reference(RiskFeatures features, int score, Decision decision) {
	}

	private static final JsonMapper json = JsonMapper.builder().build();

	private static <T> T read(String resource, Class<T> type) throws IOException {
		try (InputStream in = LinearScorerTest.class.getResourceAsStream(resource)) {
			return json.readValue(in, type);
		}
	}

	@Test
	void javaGivesTheSameScoresAsTheTrainingScript() throws IOException {
		var scorer = new LinearScorer(read("/risk/linear-1.json", LinearScorer.Model.class));
		List<Reference> references = List.of(read("/risk/linear-1-reference.json", Reference[].class));

		assertThat(references).hasSizeGreaterThan(50);
		assertThat(references).extracting(Reference::decision).contains(Decision.ALLOW, Decision.BLOCK);
		for (Reference r : references) {
			var a = scorer.assess(r.features());
			assertThat(a.score()).as("%s", r.features()).isEqualTo(r.score());
			assertThat(a.decision()).as("%s", r.features()).isEqualTo(r.decision());
		}
	}

	@Test
	void reasonsNameTheInputsThatRaisedTheScoreMost() throws IOException {
		var scorer = new LinearScorer(read("/risk/linear-1.json", LinearScorer.Model.class));
		// Card testing: 30 payments in 10 minutes.
		var a = scorer.assess(new RiskFeatures(500, 1_000_000, 500_000, 500_000, 30, 15_000, 30, 15_000, false, 50_000));

		assertThat(a.decision()).isEqualTo(Decision.BLOCK);
		assertThat(a.reasons()).first().isEqualTo("ATTEMPTS_10_MINUTES");
		assertThat(a.reasons()).hasSizeLessThanOrEqualTo(3);
	}
}
