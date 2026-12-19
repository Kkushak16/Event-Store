package dev.eventstore.ledger.domain;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;

/**
 * One hash that depends on every event in a batch. A path of about log2(n) hashes proves that one event
 * is in it, without showing the others. Same construction as RFC 6962 (Certificate Transparency).
 */
public final class MerkleTree {

	// Different prefixes, so that an inner node cannot be passed off as an event.
	public static byte[] leaf(String event) {
		return hash((byte) 0, event.getBytes(StandardCharsets.UTF_8));
	}

	public static byte[] root(List<byte[]> leaves) {
		List<byte[]> level = leaves;
		while (level.size() > 1) {
			level = parents(level);
		}
		return level.getFirst();
	}

	/** The neighbours needed to recompute the root from one leaf, bottom first. */
	public static List<byte[]> path(List<byte[]> leaves, int position) {
		var path = new ArrayList<byte[]>();
		List<byte[]> level = leaves;
		for (int i = position; level.size() > 1; i /= 2) {
			int neighbour = i ^ 1;
			if (neighbour < level.size()) {
				path.add(level.get(neighbour));
			}
			level = parents(level);
		}
		return path;
	}

	/** A node without a neighbour moves up unchanged. */
	private static List<byte[]> parents(List<byte[]> level) {
		var parents = new ArrayList<byte[]>();
		for (int i = 0; i < level.size(); i += 2) {
			parents.add(i + 1 < level.size() ? hash((byte) 1, level.get(i), level.get(i + 1)) : level.get(i));
		}
		return parents;
	}

	private static byte[] hash(byte prefix, byte[]... parts) {
		try {
			var sha256 = MessageDigest.getInstance("SHA-256");
			sha256.update(prefix);
			for (byte[] part : parts) {
				sha256.update(part);
			}
			return sha256.digest();
		}
		catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	private MerkleTree() {
	}
}
