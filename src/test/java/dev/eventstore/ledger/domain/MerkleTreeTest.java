package dev.eventstore.ledger.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

class MerkleTreeTest {
	private static String hex(byte[] bytes) {
		return HexFormat.of().formatHex(bytes);
	}

	/** Expected roots are the test vectors of Google's Certificate Transparency code. */
	@Test
	void rootsMatchCertificateTransparency() {
		var leaves = List.of("", "\0", "\u0010", "\u0020\u0021", "\u0030\u0031", "\u0040\u0041\u0042\u0043",
				"\u0050\u0051\u0052\u0053\u0054\u0055\u0056\u0057",
				"\u0060\u0061\u0062\u0063\u0064\u0065\u0066\u0067\u0068\u0069\u006a\u006b\u006c\u006d\u006e\u006f")
			.stream()
			.map(MerkleTree::leaf)
			.toList();
		assertThat(IntStream.rangeClosed(1, 8).mapToObj(n -> hex(MerkleTree.root(leaves.subList(0, n))))).containsExactly(
				"6e340b9cffb37a989ca544e6bb780a2c78901d3fb33738768511a30617afa01d",
				"fac54203e7cc696cf0dfcb42c92a1d9dbaf70ad9e621f4bd8d98662f00e3c125",
				"aeb6bcfe274b70a14fb067a5e5578264db0fa9b51af5e0ba159158f329e06e77",
				"d37ee418976dd95753c1c73862b9398fa2a2cf9b4ff0fdfe8b30cd95209614b7",
				"4e3bbb1f7b478dcfe71fb631631519a3bca12c9aefca1612bfce4c13a86264d4",
				"76e67dadbcdf1e10e1b74ddc608abd2f98dfb16fbce75277b5232a127f2087ef",
				"ddb89be403809e325750d3d263cd78929c2942b7942a34b77e122c9594a74c8c",
				"5dc9da79a70659a9ad559cb701ded9a2ab9d823aad2f4960cfe370eff4604328");
	}

	@Test
	void everyPathLeadsToTheRoot() throws Exception {
		for (int size = 1; size <= 33; size++) {
			var leaves = IntStream.range(0, size).mapToObj(i -> MerkleTree.leaf("event " + i)).toList();
			for (int position = 0; position < size; position++) {
				var path = MerkleTree.path(leaves, position).iterator();
				byte[] hash = leaves.get(position);
				for (int i = position, n = size; n > 1; i /= 2, n = (n + 1) / 2) {
					if (i % 2 == 0 && i + 1 == n) {
						continue;
					}
					byte[] neighbour = path.next();
					var sha256 = MessageDigest.getInstance("SHA-256");
					sha256.update((byte) 1);
					sha256.update(i % 2 == 0 ? hash : neighbour);
					hash = sha256.digest(i % 2 == 0 ? neighbour : hash);
				}
				assertThat(path.hasNext()).isFalse();
				assertThat(hex(hash)).as("event %d of %d", position, size).isEqualTo(hex(MerkleTree.root(leaves)));
			}
		}
	}
}
