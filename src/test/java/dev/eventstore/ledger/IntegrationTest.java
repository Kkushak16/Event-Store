package dev.eventstore.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.Key;
import java.security.KeyPairGenerator;
import java.time.LocalDate;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Runs two independent API instances against one real PostgreSQL. Checks the books after every test. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
abstract class IntegrationTest {
	static final String OPERATOR = "test-operator-key-0123456789";
	static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18");
	/**
	 * The races send far more requests than the limit allows. The risk check is off, because it would block
	 * them as card testing; RiskTest switches it on.
	 */
	static final Map<String, String> SWITCHES = Map.of("LEDGER_RATE_LIMIT", "0", "LEDGER_WEBHOOKS_ALLOW_PRIVATE", "true",
			"LEDGER_DEMO", "true", "LEDGER_DEMO_STAFF", "true", "LEDGER_RISK", "false");
	static final JdbcClient OWNER_DB;
	static final Path SEALS;
	static final Path PUBLIC_KEY;
	static final Path ANCHORS;
	private static ConfigurableApplicationContext secondInstance;

	static {
		try {
			SEALS = Files.createTempDirectory("seals");
			PUBLIC_KEY = SEALS.resolve("public.pem");
			ANCHORS = SEALS.resolve("anchors.log");
			var keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
			writePem(SEALS.resolve("private.pem"), "PRIVATE KEY", keys.getPrivate());
			writePem(PUBLIC_KEY, "PUBLIC KEY", keys.getPublic());
		}
		catch (Exception e) {
			throw new ExceptionInInitializerError(e);
		}
		POSTGRES.start();
		OWNER_DB = JdbcClient.create(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
				POSTGRES.getPassword()));
	}

	private static void writePem(Path file, String type, Key key) throws IOException {
		String body = Base64.getMimeEncoder().encodeToString(key.getEncoded());
		Files.writeString(file, "-----BEGIN %s-----\n%s\n-----END %1$s-----\n".formatted(type, body));
	}

	@DynamicPropertySource
	static void settings(DynamicPropertyRegistry registry) {
		registry.add("DB_URL", POSTGRES::getJdbcUrl);
		registry.add("DB_APP_PASSWORD", () -> "app-password");
		registry.add("DB_OWNER_USER", POSTGRES::getUsername);
		registry.add("DB_OWNER_PASSWORD", POSTGRES::getPassword);
		registry.add("LEDGER_OPERATOR_KEY", () -> OPERATOR);
		SWITCHES.forEach((name, value) -> registry.add(name, () -> value));
		registry.add("LEDGER_SIGNING_KEY_FILE", SEALS.resolve("private.pem")::toString);
		registry.add("LEDGER_PUBLIC_KEY_FILE", PUBLIC_KEY::toString);
		registry.add("LEDGER_ANCHOR_FILE", ANCHORS::toString);
	}

	@LocalServerPort
	int firstPort;

	/** Connected as the restricted ledger_app role, exactly like production code. */
	@Autowired
	JdbcClient appDb;

	private final HttpClient http = HttpClient.newHttpClient();
	private final JsonMapper json = new JsonMapper();

	record Response(int status, JsonNode body) {
		String text(String field) {
			return body.get(field).asString();
		}
	}

	@AfterEach
	void booksStillBalance() {
		Response report = get(OPERATOR, "/v1/integrity");
		assertThat(report.body().get("ok").asBoolean()).as(report.body().toString()).isTrue();
		// A fork with unchanged rules must give exactly the real balances, and the same scorer the same decisions.
		JsonNode fork = post(OPERATOR, "/v1/forks", "{\"from\":\"2000-01-01T00:00:00Z\",\"scorer\":\"rules-2\"}").body();
		assertThat(fork.get("accountsChanged").asLong()).as(fork.toString()).isZero();
		assertThat(fork.get("eventsRefused").asLong()).as(fork.toString()).isZero();
		assertThat(fork.get("scorer").get("sameScorerMismatches").asLong()).as(fork.toString()).isZero();
	}

	/** Even numbers go to the first instance, odd numbers to the second. */
	int port(int instance) {
		if (instance % 2 == 0) {
			return firstPort;
		}
		synchronized (IntegrationTest.class) {
			if (secondInstance == null) {
				secondInstance = new SpringApplicationBuilder(LedgerApplication.class).run("--server.port=0",
						"--management.server.port=0",
						"--DB_URL=" + POSTGRES.getJdbcUrl(), "--DB_APP_PASSWORD=app-password",
						"--DB_OWNER_USER=" + POSTGRES.getUsername(), "--DB_OWNER_PASSWORD=" + POSTGRES.getPassword(),
						"--LEDGER_OPERATOR_KEY=" + OPERATOR, "--LEDGER_SIGNING_KEY_FILE=" + SEALS.resolve("private.pem"),
						"--LEDGER_PUBLIC_KEY_FILE=" + PUBLIC_KEY, "--LEDGER_ANCHOR_FILE=" + ANCHORS,
						"--LEDGER_RATE_LIMIT=0", "--LEDGER_WEBHOOKS_ALLOW_PRIVATE=true", "--LEDGER_DEMO=true", "--LEDGER_DEMO_STAFF=true",
						"--LEDGER_RISK=false");
			}
			return Integer.parseInt(secondInstance.getEnvironment().getProperty("local.server.port"));
		}
	}

	private Response send(int instance, String apiKey, String path, HttpRequest.Builder request) {
		try {
			request.uri(URI.create("http://localhost:" + port(instance) + path));
			if (apiKey != null) {
				request.header("Authorization", "Bearer " + apiKey);
			}
			for (int attempt = 1;; attempt++) {
				try {
					var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
					return new Response(response.statusCode(), json.readTree(response.body()));
				}
				catch (ConnectException e) {
					// A burst can overflow the operating system's accept queue. Retry like a real client.
					if (attempt == 50) {
						throw e;
					}
					Thread.sleep(100);
				}
			}
		}
		catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	Response get(String apiKey, String path) {
		return send(0, apiKey, path, HttpRequest.newBuilder());
	}

	Response delete(String apiKey, String path) {
		return send(0, apiKey, path, HttpRequest.newBuilder().DELETE());
	}

	String getText(String apiKey, String path) throws Exception {
		var request = HttpRequest.newBuilder(URI.create("http://localhost:" + firstPort + path))
			.header("Authorization", "Bearer " + apiKey)
			.build();
		return http.send(request, HttpResponse.BodyHandlers.ofString()).body();
	}

	interface Condition {
		boolean holds() throws Exception;
	}

	static void waitUntil(Condition condition) throws Exception {
		for (int i = 0; i < 150 && !condition.holds(); i++) {
			Thread.sleep(100);
		}
		assertThat(condition.holds()).isTrue();
	}

	Response post(int instance, String apiKey, String idempotencyKey, String path, String body) {
		var request = HttpRequest.newBuilder()
			.header("Content-Type", "application/json")
			.POST(HttpRequest.BodyPublishers.ofString(body));
		if (idempotencyKey != null) {
			request.header("Idempotency-Key", idempotencyKey);
		}
		return send(instance, apiKey, path, request);
	}

	Response post(String apiKey, String path, String body) {
		return post(0, apiKey, UUID.randomUUID().toString(), path, body);
	}

	String newClient(String role) {
		return post(OPERATOR, "/v1/clients", "{\"name\":\"test\",\"role\":\"%s\"}".formatted(role)).text("apiKey");
	}

	String openAccount(String apiKey, String kind, String currency) {
		return post(apiKey, "/v1/accounts", "{\"kind\":\"%s\",\"currency\":\"%s\"}".formatted(kind, currency))
			.text("accountId");
	}

	String fundedWallet(String apiKey, long amount) {
		String id = openAccount(apiKey, "WALLET", "INR");
		assertThat(post(OPERATOR, "/v1/deposits", "{\"accountId\":\"%s\",\"amount\":\"%d\"}".formatted(id, amount)).status())
			.isEqualTo(201);
		return id;
	}

	static String transfer(String from, String to, String amount) {
		return "{\"fromAccountId\":\"%s\",\"toAccountId\":\"%s\",\"amount\":\"%s\"}".formatted(from, to, amount);
	}

	long balance(String apiKey, String accountId) {
		return Long.parseLong(get(apiKey, "/v1/accounts/" + accountId + "/balance").text("balance"));
	}

	Response setStatus(String accountId, String status) {
		return post(OPERATOR, "/v1/accounts/" + accountId + "/status", "{\"status\":\"" + status + "\"}");
	}

	Response closePeriod(LocalDate day) {
		return post(OPERATOR, "/v1/periods", "{\"closedThrough\":\"" + day + "\"}");
	}

	/** Tests share one database, so closed days start far in the past and only move forward. */
	LocalDate nextOpenDay() {
		return appDb.sql("SELECT coalesce(max(closed_through) + 1, '2000-01-01') FROM period_closes")
			.query(LocalDate.class)
			.single();
	}

	interface Call {
		Response run(int number);
	}

	/** Holds all callers at a gate, then releases them together. */
	List<Response> simultaneously(int count, Call call) throws Exception {
		port(1); // start the second instance before the race
		var gate = new CountDownLatch(1);
		try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
			var running = IntStream.range(0, count).mapToObj(i -> threads.submit((Callable<Response>) () -> {
				gate.await();
				return call.run(i);
			})).toList();
			gate.countDown();
			return running.stream().map(f -> {
				try {
					return f.get();
				}
				catch (Exception e) {
					throw new IllegalStateException(e);
				}
			}).toList();
		}
	}
}
