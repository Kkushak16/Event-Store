package dev.eventstore.ledger.store;

import static dev.eventstore.ledger.store.Journal.notFound;
import static org.springframework.http.HttpStatus.CONFLICT;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import dev.eventstore.ledger.domain.MerkleTree;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** Makes changes to history visible, even changes made by someone who controls the database. */
@Service
@Transactional
public class Seals {
	private static final Logger log = LoggerFactory.getLogger(Seals.class);
	private static final HexFormat HEX = HexFormat.of();
	private static final int BATCH_SIZE = 1000;

	/**
	 * Events can commit out of order, so a late one may have a lower number than a sealed one. Looking
	 * back this far is enough: a transaction cannot stay open while 50,000 newer events are sealed.
	 */
	private static final int LOOK_BACK = 50_000;

	/**
	 * Everything that is protected, as one text. Built in this query and not in a database function,
	 * because whoever controls the database could change the function.
	 */
	private static final String EVENT_TEXT = """
			jsonb_build_object('seq', e.seq, 'type', e.type, 'version', e.version, 'payload', e.payload,
			    'actorId', e.actor_id,
			    'effectiveAt', to_char(e.effective_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'),
			    'recordedAt', to_char(e.recorded_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'))::text AS text
			""";

	private final JdbcClient db;
	private final SealKey key;
	private final AnchorFile anchors;

	Seals(JdbcClient db, SealKey key, AnchorFile anchors) {
		this.db = db;
		this.key = key;
		this.anchors = anchors;
	}

	/** Proof that one event is in a signed batch. Event is the exact text that was hashed. */
	public record Receipt(String event, int position, List<String> path, SealBatch batch) {
	}

	private record Unsealed(long seq, String text) {
	}

	private record Place(long eventSeq, Long batch, Integer position) {
	}

	private record Sealed(long batch, long eventSeq, byte[] hash, String text) {
	}

	/** Seals the oldest unsealed events. Returns true when there may be more. */
	public boolean seal() {
		lock();
		List<Unsealed> events = db.sql("SELECT e.seq, " + EVENT_TEXT + """
				FROM events e
				WHERE e.seq > (SELECT coalesce(max(event_seq), 0) FROM sealed_events) - ?
				  AND NOT EXISTS (SELECT FROM sealed_events s WHERE s.event_seq = e.seq)
				ORDER BY e.seq LIMIT ?""").params(LOOK_BACK, BATCH_SIZE).query(Unsealed.class).list();
		if (events.isEmpty()) {
			return false;
		}
		Optional<SealBatch> previous = batches("ORDER BY number DESC LIMIT ?", 1).stream().findFirst();
		long number = previous.map(SealBatch::number).orElse(0L) + 1;
		String previousRoot = previous.map(SealBatch::root).orElse(SealBatch.NO_PREVIOUS_ROOT);
		List<byte[]> hashes = events.stream().map(e -> MerkleTree.leaf(e.text())).toList();
		String root = HEX.formatHex(MerkleTree.root(hashes));
		Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS); // the precision PostgreSQL keeps
		String signature = key.sign(SealBatch.statement(number, previousRoot, root, events.size(), now.toString()));
		db.sql("""
				INSERT INTO seal_batches (number, previous_root, root, event_count, sealed_at, signature)
				VALUES (?, ?, ?, ?, ?, ?)""")
			.params(number, previousRoot, root, events.size(), now.atOffset(ZoneOffset.UTC), signature)
			.update();
		db.sql("""
				INSERT INTO sealed_events (event_seq, batch, position, hash)
				SELECT seq, ?, n - 1, hash FROM unnest(?::bigint[], ?::bytea[]) WITH ORDINALITY AS u (seq, hash, n)""")
			.params(number, events.stream().map(Unsealed::seq).toArray(Long[]::new), hashes.toArray(byte[][]::new))
			.update();
		return events.size() == BATCH_SIZE;
	}

	/** Runs after the seal has committed, so the file never has a batch that the database lost in a crash. */
	public void publish() {
		lock();
		SealBatch last = anchors.last().orElse(new SealBatch(0, "", SealBatch.NO_PREVIOUS_ROOT, 0, "", ""));
		var ready = new ArrayList<SealBatch>();
		String root = last.root();
		for (SealBatch b : batches("WHERE number > ? ORDER BY number LIMIT 1000", last.number())) {
			if (!b.previousRoot().equals(root) || !key.verify(b.statement(), b.signature())) {
				log.error("Seal batch {} does not continue the published seals. Run the integrity check.", b.number());
				break;
			}
			ready.add(b);
			root = b.root();
		}
		if (!ready.isEmpty()) {
			anchors.append(ready);
		}
	}

	@Transactional(readOnly = true)
	public Receipt receipt(Client caller, UUID transactionId) {
		Place place = db.sql("""
				SELECT t.event_seq, s.batch, s.position
				FROM transactions t LEFT JOIN sealed_events s ON s.event_seq = t.event_seq
				WHERE t.id = ? AND (? OR EXISTS (
				    SELECT FROM entries e JOIN accounts a ON a.id = e.account_id
				    WHERE e.transaction_id = t.id AND a.owner_id = ?))""")
			.params(transactionId, caller.role() != Client.Role.CLIENT, caller.id())
			.query(Place.class)
			.optional()
			.orElseThrow(() -> notFound("Transaction"));
		if (place.batch() == null) {
			throw new ResponseStatusException(CONFLICT, "Not sealed yet. Try again in a few seconds.");
		}
		String text = db.sql("SELECT " + EVENT_TEXT + "FROM events e WHERE e.seq = ?")
			.param(place.eventSeq())
			.query(String.class)
			.single();
		List<byte[]> hashes = db.sql("SELECT hash FROM sealed_events WHERE batch = ? ORDER BY position")
			.param(place.batch())
			.query((rs, n) -> rs.getBytes(1))
			.list();
		return new Receipt(text, place.position(),
				MerkleTree.path(hashes, place.position()).stream().map(HEX::formatHex).toList(),
				batches("WHERE number = ?", place.batch()).getFirst());
	}

	public String publicKey() {
		return key.publicPem();
	}

	/** From the file outside the database, for anyone who checks a receipt. Null means the newest one. */
	public SealBatch published(Long number) {
		return (number == null ? anchors.last() : anchors.find(number)).orElseThrow(() -> notFound("Published seal"));
	}

	/** Read this before the first query of a check. Every batch in it is then visible in the database. */
	List<SealBatch> published() {
		return anchors.read();
	}

	/** Recomputes every hash from the current events and compares it with what was signed and published. */
	void verify(List<SealBatch> published, List<String> problems) {
		List<SealBatch> batches = batches("ORDER BY number");
		try (var rows = db.sql("SELECT s.batch, s.event_seq, s.hash, CASE WHEN e.seq IS NOT NULL THEN t.text END AS text"
				+ " FROM sealed_events s LEFT JOIN events e ON e.seq = s.event_seq"
				+ " LEFT JOIN LATERAL (SELECT " + EVENT_TEXT + ") t ON true ORDER BY s.batch, s.position")
			.withFetchSize(1000)
			.query((rs, n) -> new Sealed(rs.getLong(1), rs.getLong(2), rs.getBytes(3), rs.getString(4)))
			.stream()) {
			var events = rows.iterator();
			Sealed event = events.hasNext() ? events.next() : null;
			long number = 0;
			String root = SealBatch.NO_PREVIOUS_ROOT;
			for (SealBatch b : batches) {
				var hashes = new ArrayList<byte[]>();
				while (event != null && event.batch() <= b.number()) {
					byte[] hash = event.text() == null ? new byte[0] : MerkleTree.leaf(event.text());
					if (!Arrays.equals(hash, event.hash())) {
						problems.add("Event %d was %s after it was sealed".formatted(event.eventSeq(),
								event.text() == null ? "deleted" : "changed"));
					}
					hashes.add(hash);
					event = events.hasNext() ? events.next() : null;
				}
				if (hashes.size() != b.eventCount() || !HEX.formatHex(MerkleTree.root(hashes)).equals(b.root())) {
					problems.add("Seal batch %d does not match its events".formatted(b.number()));
				}
				if (!key.verify(b.statement(), b.signature())) {
					problems.add("Seal batch %d has an invalid signature".formatted(b.number()));
				}
				if (b.number() != number + 1 || !b.previousRoot().equals(root)) {
					problems.add("Seal batch %d does not continue the one before it".formatted(b.number()));
				}
				number = b.number();
				root = b.root();
			}
		}
		var stored = new HashMap<Long, SealBatch>();
		batches.forEach(b -> stored.put(b.number(), b));
		for (SealBatch b : published) {
			if (!b.equals(stored.get(b.number()))) {
				problems.add("Seal batch %d is not the one that was published".formatted(b.number()));
			}
		}
		db.sql("""
				SELECT seq FROM events e
				WHERE seq <= (SELECT max(event_seq) FROM sealed_events) - ?
				  AND NOT EXISTS (SELECT FROM sealed_events s WHERE s.event_seq = e.seq)""")
			.param(LOOK_BACK)
			.query(Long.class)
			.list()
			.forEach(seq -> problems.add("Event %d was added behind sealed events".formatted(seq)));
	}

	/** One server at a time. Waits in line, so demo attacks, which also take this lock, cannot keep the sealer out. */
	private void lock() {
		db.sql("SELECT pg_advisory_xact_lock(2)").query(rs -> {
		});
	}

	private List<SealBatch> batches(String rest, Object... params) {
		return db.sql("SELECT * FROM seal_batches " + rest).params(params).query(Seals::batch).list();
	}

	private static SealBatch batch(ResultSet rs, int n) throws SQLException {
		return new SealBatch(rs.getLong("number"), rs.getString("previous_root"), rs.getString("root"),
				rs.getInt("event_count"), rs.getObject("sealed_at", OffsetDateTime.class).toInstant().toString(),
				rs.getString("signature"));
	}
}
