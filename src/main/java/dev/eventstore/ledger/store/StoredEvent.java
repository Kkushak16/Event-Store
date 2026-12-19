package dev.eventstore.ledger.store;

import java.util.Arrays;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import dev.eventstore.ledger.domain.LedgerEvent;
import tools.jackson.databind.json.JsonMapper;

/** An event as saved in the database. */
record StoredEvent(long seq, String type, String payload) {

	/** Every event record, by name. Found through the sealed interfaces, so a new one cannot be forgotten. */
	static final Map<String, Class<?>> TYPES = records(LedgerEvent.class).distinct()
		.collect(Collectors.toMap(Class::getSimpleName, Function.identity()));

	private static Stream<Class<?>> records(Class<?> type) {
		return type.isRecord() ? Stream.of(type)
				: Arrays.stream(type.getPermittedSubclasses()).flatMap(StoredEvent::records);
	}

	LedgerEvent parse(JsonMapper json) {
		Class<?> target = TYPES.get(type);
		if (target == null) {
			throw new IllegalStateException("Event " + seq + " has unknown type " + type);
		}
		return (LedgerEvent) json.readValue(payload, target);
	}
}
