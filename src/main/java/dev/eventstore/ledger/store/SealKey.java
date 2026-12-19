package dev.eventstore.ledger.store;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.Assert;

/** Ed25519 key pair in PEM files. Kept out of the database, so database access is not enough to forge a seal. */
@Component
class SealKey {
	private final PrivateKey privateKey;
	private final PublicKey publicKey;
	private final String publicPem;

	SealKey(@Value("${ledger.signing-key-file}") Path privateFile, @Value("${ledger.public-key-file}") Path publicFile)
			throws GeneralSecurityException, IOException {
		var keys = KeyFactory.getInstance("Ed25519");
		privateKey = keys.generatePrivate(new PKCS8EncodedKeySpec(pem(privateFile)));
		publicPem = Files.readString(publicFile);
		publicKey = keys.generatePublic(new X509EncodedKeySpec(pem(publicFile)));
		Assert.isTrue(verify("test", sign("test")), "The signing key and the public key do not belong together");
	}

	private static byte[] pem(Path file) throws IOException {
		return Base64.getMimeDecoder().decode(Files.readString(file).replaceAll("-----[^-]+-----", ""));
	}

	String publicPem() {
		return publicPem;
	}

	String sign(String text) {
		try {
			var signature = Signature.getInstance("Ed25519");
			signature.initSign(privateKey);
			signature.update(text.getBytes(StandardCharsets.UTF_8));
			return Base64.getEncoder().encodeToString(signature.sign());
		}
		catch (GeneralSecurityException e) {
			throw new IllegalStateException(e);
		}
	}

	boolean verify(String text, String base64) {
		try {
			var signature = Signature.getInstance("Ed25519");
			signature.initVerify(publicKey);
			signature.update(text.getBytes(StandardCharsets.UTF_8));
			return signature.verify(Base64.getDecoder().decode(base64));
		}
		catch (GeneralSecurityException | IllegalArgumentException e) {
			return false; // malformed
		}
	}
}
