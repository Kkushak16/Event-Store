package dev.eventstore.ledger.store;

import static org.springframework.http.HttpStatus.BAD_REQUEST;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * Stops clients from using webhooks to reach servers in our own network. Checked when a webhook is created
 * and again before each message, because a name can point somewhere else later. Java remembers the looked-up
 * address for 30 seconds, so the connection right after the check uses the same one.
 */
@Component
public class WebhookAddress {
	private final boolean allowPrivate;

	WebhookAddress(@Value("${ledger.webhooks-allow-private}") boolean allowPrivate) {
		this.allowPrivate = allowPrivate;
	}

	public void check(String url) {
		URI uri;
		try {
			uri = URI.create(url);
		}
		catch (IllegalArgumentException e) {
			throw invalid("url is not valid");
		}
		boolean http = "http".equalsIgnoreCase(uri.getScheme());
		if (uri.getHost() == null || uri.getUserInfo() != null || uri.getFragment() != null
				|| !("https".equalsIgnoreCase(uri.getScheme()) || http && allowPrivate)) {
			throw invalid("url must start with https:// and have no user name or fragment");
		}
		if (allowPrivate) {
			return;
		}
		if (uri.getPort() != -1 && uri.getPort() != 443) {
			throw invalid("url must use port 443");
		}
		try {
			for (InetAddress address : InetAddress.getAllByName(uri.getHost())) {
				if (!isPublic(address)) {
					throw invalid("url must point to a public address");
				}
			}
		}
		catch (UnknownHostException e) {
			throw invalid("url has an unknown host");
		}
	}

	static boolean isPublic(InetAddress address) {
		if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
				|| address.isSiteLocalAddress() || address.isMulticastAddress()) {
			return false;
		}
		byte[] b = address.getAddress();
		int first = b[0] & 0xff;
		int second = b[1] & 0xff;
		if (b.length == 16) {
			// Global addresses only, and no 6to4 or Teredo, which can wrap a private IPv4 address.
			return (first & 0xe0) == 0x20 && !(first == 0x20 && second == 0x02)
					&& !(first == 0x20 && second == 0x01 && b[2] == 0 && b[3] == 0);
		}
		return !(first == 0 || first >= 240 || first == 100 && (second & 0xc0) == 64 // shared address space
				|| first == 192 && second == 0 && b[2] == 0 || first == 198 && (second & 0xfe) == 18);
	}

	private static ResponseStatusException invalid(String reason) {
		return new ResponseStatusException(BAD_REQUEST, reason);
	}
}
