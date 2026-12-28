package io.github.temporalrift.systemtest;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.header.Headers;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Passively observes real facts published on {@code timeline.events} -- specifically
 * {@code AdjustedBandsPublished} (timeline-service's resolution-replay band correction; the retired
 * {@code timeline.events} republication of game-service's {@code BandedProbabilityPublished} preview under that
 * same name was removed outright in {@code timeline-event} 3.0.0), which read-service's notification module
 * only ever pushes over WebSocket and never persists to a REST-queryable projection (confirmed by inspecting the
 * projection and notification modules directly -- no REST surface exists for it). Kafka is a declared
 * service-to-service boundary for this black-box system-integration test (unlike a browser/client E2E, which
 * would be scoped to REST/WebSocket only), so reading the real publication here observes the canonical
 * public-band fact the running system actually produced, rather than fabricating one.
 *
 * <p>Each probe reads from the beginning with its own group, including publications that predate
 * construction. Reuse it for every {@link #awaitBandPublication} call, then {@link #close()} it. Never
 * publishes anything -- see {@link KafkaFaultInjector} for the separate, narrowly-scoped synthetic producer used
 * only by the replay/delayed-delivery fault-injection scenarios.
 */
final class KafkaEventProbe implements AutoCloseable {

    private static final String TIMELINE_EVENTS_TOPIC = "timeline.events";

    private final KafkaConsumer<String, byte[]> consumer;
    private final ObjectMapper objectMapper = new ObjectMapper();

    KafkaEventProbe() {
        var properties = E2eKafka.credentials("e2e", "observer");
        properties.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, E2eKafka.BOOTSTRAP_SERVERS);
        properties.put(ConsumerConfig.GROUP_ID_CONFIG, "e2e-band-probe-" + UUID.randomUUID());
        properties.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        properties.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        properties.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
        consumer = new KafkaConsumer<>(properties);
        consumer.subscribe(List.of(TIMELINE_EVENTS_TOPIC));

        // Block until the group's partitions are actually assigned, not just subscribed, so the caller can rely
        // on "constructed" meaning "will not miss a publication from this point on" regardless of offset policy.
        var deadline = Instant.now().plus(Duration.ofSeconds(30));
        while (consumer.assignment().isEmpty() && Instant.now().isBefore(deadline)) {
            consumer.poll(Duration.ofMillis(200));
        }
        if (consumer.assignment().isEmpty()) {
            consumer.close();
            throw new IllegalStateException(
                    "KafkaEventProbe never received a partition assignment for " + TIMELINE_EVENTS_TOPIC);
        }
        // The poll that assigns partitions may also return the settlements we need to replay.
        consumer.seekToBeginning(consumer.assignment());
    }

    /**
     * Polls this probe's already-assigned consumer for the real {@code AdjustedBandsPublished} publication
     * of one game/era, returned whole (every event's every outcome) so the caller can compare every covered
     * event/outcome, not just one. The topic is shared across every scenario in the same e2e run, so matching
     * on {@code gameId}/{@code eraNumber} (not just {@code eventType}) is what scopes this to the caller's own
     * fact and rejects any unrelated event.
     */
    Optional<JsonNode> awaitBandPublication(UUID gameId, int eraNumber, Duration timeout) {
        return Optional.ofNullable(awaitRecords(gameId, eraNumber, Set.of("AdjustedBandsPublished"), timeout)
                        .get("AdjustedBandsPublished"))
                .map(delivery -> objectMapper.readTree(delivery.value()));
    }

    ConsumerRecord<String, byte[]> awaitSettlement(UUID gameId, int eraNumber) {
        return requiredRecords(gameId, eraNumber, Set.of("EraResolutionCompleted"))
                .getFirst();
    }

    List<ConsumerRecord<String, byte[]>> reversedEvidence(UUID gameId) {
        var facts = requiredRecords(gameId, 1, Set.of("RoundResolutionSettled", "EraResolutionCompleted"));
        if (facts.getFirst().partition() != facts.getLast().partition()) {
            throw new AssertionError("Expected one partition for the game");
        }
        return facts.reversed();
    }

    private List<ConsumerRecord<String, byte[]>> requiredRecords(UUID gameId, int eraNumber, Set<String> types) {
        var facts = awaitRecords(gameId, eraNumber, types, Duration.ofSeconds(30));
        if (!facts.keySet().equals(types)) {
            throw new AssertionError("Missing Timeline evidence for era " + eraNumber + ", found " + facts.keySet());
        }
        return List.copyOf(facts.values());
    }

    private Map<String, ConsumerRecord<String, byte[]>> awaitRecords(
            UUID gameId, int eraNumber, Set<String> types, Duration timeout) {
        var facts = new java.util.LinkedHashMap<String, ConsumerRecord<String, byte[]>>();
        var deadline = Instant.now().plus(timeout);
        while (Instant.now().isBefore(deadline)) {
            for (var consumerRecord : consumer.poll(Duration.ofMillis(500))) {
                var type = header(consumerRecord.headers(), "eventType");
                if (type == null
                        || !types.contains(type)
                        || !gameId.toString().equals(header(consumerRecord.headers(), "gameId"))) {
                    continue;
                }
                var payload = objectMapper.readTree(consumerRecord.value());
                if (payload.path("eraNumber").asInt() == eraNumber) {
                    facts.putIfAbsent(type, consumerRecord);
                    if (facts.size() == types.size()) {
                        return facts;
                    }
                }
            }
        }
        return facts;
    }

    /**
     * Reads every real {@code OutcomeApplied} fact one game published, so a scenario
     * can compare what timeline decided (winner and {@code consequentialErasures}) with what game-service scored.
     * Use a probe dedicated to this call: it keeps polling until no matching record arrives for {@code quiet}, and
     * every other record it polls past is discarded. The caller must only call it once the game's eras have resolved.
     */
    List<JsonNode> drainOutcomesApplied(UUID gameId, Duration quiet, Duration timeout) {
        return drainFacts(gameId, Set.of("OutcomeApplied"), quiet, timeout).getOrDefault("OutcomeApplied", List.of());
    }

    /**
     * Reads every real fact of the given {@code eventTypes} one game published, grouped by event type in publication
     * order. Same contract as {@link #drainOutcomesApplied}: a dedicated probe, called once the facts are published.
     */
    Map<String, List<JsonNode>> drainFacts(UUID gameId, Set<String> eventTypes, Duration quiet, Duration timeout) {
        var facts = new HashMap<String, List<JsonNode>>();
        var deadline = Instant.now().plus(timeout);
        var lastActivity = Instant.now();
        while (Instant.now().isBefore(deadline) && Instant.now().isBefore(lastActivity.plus(quiet))) {
            var polled = consumer.poll(Duration.ofMillis(500));
            if (!polled.isEmpty()) {
                // Any record counts as activity: the shared topic can hold a long backlog of other scenarios'
                // facts that has to be read past before this game's own records arrive.
                lastActivity = Instant.now();
            }
            for (var consumerRecord : polled) {
                var eventType = header(consumerRecord.headers(), "eventType");
                if (eventType != null
                        && eventTypes.contains(eventType)
                        && gameId.toString().equals(header(consumerRecord.headers(), "gameId"))) {
                    facts.computeIfAbsent(eventType, _ -> new ArrayList<>())
                            .add(objectMapper.readTree(consumerRecord.value()));
                }
            }
        }
        return facts;
    }

    /** Extracts one (event, outcome)'s band from a publication returned by {@link #awaitBandPublication}. */
    static Optional<String> bandFor(JsonNode publication, UUID eventId, UUID outcomeId) {
        for (JsonNode eventState : publication.path("eventStates")) {
            if (!eventId.toString().equals(eventState.path("eventId").asText())) {
                continue;
            }
            for (JsonNode outcome : eventState.path("outcomes")) {
                if (outcomeId.toString().equals(outcome.path("outcomeId").asText())) {
                    return Optional.of(outcome.path("band").asText());
                }
            }
        }
        return Optional.empty();
    }

    private static String header(Headers headers, String key) {
        var header = headers.lastHeader(key);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }

    @Override
    public void close() {
        consumer.close();
    }
}
