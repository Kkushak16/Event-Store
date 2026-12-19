package dev.eventstore.ledger.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetAddress;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class WebhookAddressTest {

	@ParameterizedTest
	@ValueSource(strings = { "127.0.0.1", "10.1.2.3", "172.16.0.1", "192.168.1.1", "169.254.169.254", "0.0.0.0",
			"100.64.0.1", "198.18.0.1", "224.0.0.1", "255.255.255.255", "::1", "fd00::1", "fe80::1", "::ffff:10.0.0.1",
			"64:ff9b::a00:1", "2002:a00:1::1" })
	void ownNetworkIsBlocked(String address) throws Exception {
		assertThat(WebhookAddress.isPublic(InetAddress.getByName(address))).isFalse();
		String host = address.contains(":") ? "[" + address + "]" : address;
		assertThatThrownBy(() -> new WebhookAddress(false).check("https://" + host + "/")).hasMessageContaining("400");
	}

	@ParameterizedTest
	@ValueSource(strings = { "8.8.8.8", "172.32.0.1", "100.128.0.1", "2606:4700::1111" })
	void publicAddressIsAllowed(String address) throws Exception {
		assertThat(WebhookAddress.isPublic(InetAddress.getByName(address))).isTrue();
	}

	@ParameterizedTest
	@ValueSource(strings = { "http://8.8.8.8/", "https://8.8.8.8:8080/", "https://localhost/", "https://2130706433/",
			"https://0x7f.1/" })
	void otherWaysInAreBlocked(String url) {
		assertThatThrownBy(() -> new WebhookAddress(false).check(url)).hasMessageContaining("400");
	}
}
