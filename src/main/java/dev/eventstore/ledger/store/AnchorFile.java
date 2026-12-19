package dev.eventstore.ledger.store;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * Seals published outside the database, one JSON object per line. A signature cannot show that the
 * newest batches were deleted. This file can. A line without a newline at the end was cut off by a crash.
 */
@Component
class AnchorFile {
	private static final int TAIL = 4096; // a line is about 350 bytes

	private final Path file;
	private final JsonMapper json;

	AnchorFile(@Value("${ledger.anchor-file}") Path file, JsonMapper json) {
		this.file = file;
		this.json = json;
	}

	// shortcut: reads the whole file, check from a saved position when it gets large.
	List<SealBatch> read() {
		try {
			return Files.exists(file) ? parse(Files.readString(file)) : List.of();
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	// shortcut: scans the file, use a separate file per day when it gets large.
	Optional<SealBatch> find(long number) {
		if (!Files.exists(file)) {
			return Optional.empty();
		}
		String start = "{\"number\":" + number + ",";
		try (var lines = Files.lines(file, StandardCharsets.US_ASCII)) {
			return lines.filter(l -> l.startsWith(start) && l.endsWith("}")).findFirst().map(l -> json.readValue(l, SealBatch.class));
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	Optional<SealBatch> last() {
		if (!Files.exists(file)) {
			return Optional.empty();
		}
		try (var f = new RandomAccessFile(file.toFile(), "r")) {
			String tail = tail(f);
			// The tail can start in the middle of a line.
			String lines = f.length() > TAIL ? tail.substring(tail.indexOf('\n') + 1) : tail;
			return parse(lines).reversed().stream().findFirst();
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	void append(List<SealBatch> batches) {
		try (var f = new RandomAccessFile(file.toFile(), "rw")) {
			String tail = tail(f);
			f.setLength(f.length() - (tail.length() - tail.lastIndexOf('\n') - 1));
			f.seek(f.length());
			var lines = new StringBuilder();
			batches.forEach(b -> lines.append(json.writeValueAsString(b)).append('\n'));
			f.write(lines.toString().getBytes(StandardCharsets.US_ASCII));
			f.getFD().sync();
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	private static String tail(RandomAccessFile f) throws IOException {
		byte[] bytes = new byte[(int) Math.min(TAIL, f.length())];
		f.seek(f.length() - bytes.length);
		f.readFully(bytes);
		return new String(bytes, StandardCharsets.US_ASCII);
	}

	private List<SealBatch> parse(String text) {
		return text.substring(0, text.lastIndexOf('\n') + 1)
			.lines()
			.map(line -> json.readValue(line, SealBatch.class))
			.toList();
	}
}
