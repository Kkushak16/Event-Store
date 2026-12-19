package dev.eventstore.ledger.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.stream.LongStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class AnchorFileTest {
	private static SealBatch batch(long number) {
		return new SealBatch(number, "a".repeat(64), "b".repeat(64), 5, "2026-12-20T10:00:00Z", "c".repeat(88));
	}

	@Test
	void lineCutOffByACrashIsIgnoredAndReplaced(@TempDir Path folder) throws Exception {
		Path file = folder.resolve("anchors.log");
		var anchors = new AnchorFile(file, new JsonMapper());
		assertThat(anchors.last()).isEmpty();
		assertThat(anchors.read()).isEmpty();

		anchors.append(List.of(batch(1), batch(2)));
		Files.writeString(file, "{\"number\":3,\"prev", StandardOpenOption.APPEND);
		assertThat(anchors.last()).contains(batch(2));
		assertThat(anchors.read()).containsExactly(batch(1), batch(2));

		anchors.append(List.of(batch(3)));
		assertThat(anchors.read()).containsExactly(batch(1), batch(2), batch(3));
	}

	@Test
	void findsTheLastLineOfALongFile(@TempDir Path folder) {
		var anchors = new AnchorFile(folder.resolve("anchors.log"), new JsonMapper());
		anchors.append(LongStream.rangeClosed(1, 100).mapToObj(AnchorFileTest::batch).toList());
		assertThat(anchors.last()).contains(batch(100));
	}
}
