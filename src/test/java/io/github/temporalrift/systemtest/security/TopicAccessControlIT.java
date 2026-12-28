package io.github.temporalrift.systemtest.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ExecutionException;

import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.Config;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.config.ConfigResource;
import org.apache.kafka.common.errors.TopicAuthorizationException;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;

/**
 * Proves the topology {@code compose.secure.yml} provisions for infrastructure#38: an authenticated,
 * least-privilege-authorized broker outside local development profiles. Runs against the standalone
 * {@code temporal-rift-secure} Compose project started by the {@code security-e2e} Maven profile — never
 * the local dev {@code compose.yml} or the {@code system-e2e} stack.
 */
class TopicAccessControlIT {

    @Test
    void retentionMatchesDocumentedClassPerTopic() throws Exception {
        var expectedRetentionMs = Map.of(
                "game.events", "604800000",
                "game.round-resolution", "604800000",
                "game.round-resolution.dlq", "2592000000",
                "game.actor-round-plans", "604800000",
                "game.actor-round-plans.dlq", "2592000000",
                "timeline.events", "604800000",
                "game.commands", "86400000",
                "game.events.dlq", "2592000000",
                "timeline.events.dlq", "2592000000",
                "game.commands.dlq", "2592000000");

        try (var admin = AdminClient.create(SecureKafka.adminProperties())) {
            var resources = expectedRetentionMs.keySet().stream()
                    .map(topic -> new ConfigResource(ConfigResource.Type.TOPIC, topic))
                    .toList();
            Map<ConfigResource, Config> configs =
                    admin.describeConfigs(resources).all().get();

            for (var entry : expectedRetentionMs.entrySet()) {
                var resource = new ConfigResource(ConfigResource.Type.TOPIC, entry.getKey());
                var retentionMs = configs.get(resource).get("retention.ms").value();
                assertThat(retentionMs)
                        .as("retention.ms for %s", entry.getKey())
                        .isEqualTo(entry.getValue());
            }
        }
    }

    @Test
    void gameAndReadReceiveWritingTransitionsInOrder() throws Exception {
        var gameId = UUID.randomUUID().toString();
        var writing = """
                {"gameId":"%s","eraNumber":1,"playerId":"%s","eventId":"%s","outcomeId":"%s","state":"%%s"}
                """.formatted(gameId, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        var transitions = List.of(writing.formatted("ACTIVE"), writing.formatted("VOIDED"));
        try (var producer = producerFor(SecureKafka.timelineServiceProperties())) {
            for (var transition : transitions) {
                producer.send(new ProducerRecord<>("timeline.events", gameId, transition))
                        .get();
            }
        }
        assertWritingOrder(SecureKafka.gameServiceProperties(), "game-service.", gameId, transitions);
        assertWritingOrder(SecureKafka.readServiceProperties(), "read-service.", gameId, transitions);
    }

    private static void assertWritingOrder(
            Properties properties, String groupPrefix, String gameId, List<String> transitions) {
        properties.put(ConsumerConfig.GROUP_ID_CONFIG, groupPrefix + "writing-it-" + UUID.randomUUID());
        properties.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        try (var consumer = consumerFor(properties)) {
            consumer.subscribe(List.of("timeline.events"));
            // Compare positions only so a failure cannot print private coordinates.
            var positions = new ArrayList<Integer>();
            await().atMost(Duration.ofSeconds(20)).until(() -> {
                for (var event : consumer.poll(Duration.ofMillis(500))) {
                    if (gameId.equals(event.key())) {
                        positions.add(transitions.indexOf(event.value()));
                    }
                }
                return positions.size() >= transitions.size();
            });
            assertThat(positions).containsExactly(0, 1);
        }
    }

    @Test
    void authorizedProduceAndConsumeSucceed() {
        var message = UUID.randomUUID().toString();

        try (var producer = producerFor(SecureKafka.gameServiceProperties())) {
            producer.send(new ProducerRecord<>("game.events", "key", message));
            producer.flush();
        }

        var consumerProperties = SecureKafka.readServiceProperties();
        consumerProperties.put(ConsumerConfig.GROUP_ID_CONFIG, "read-service.topic-access-control-it");
        consumerProperties.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        try (var consumer = consumerFor(consumerProperties)) {
            consumer.subscribe(List.of("game.events"));
            var seen = new ArrayList<String>();
            await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
                consumer.poll(Duration.ofMillis(500)).forEach(polled -> seen.add(polled.value()));
                assertThat(seen).contains(message);
            });
        }
    }

    @Test
    void roundResolutionIsRestrictedToGameProducerAndTimelineConsumer() throws Exception {
        var topic = "game.round-resolution";
        var message = UUID.randomUUID().toString();
        try (var producer = producerFor(SecureKafka.gameServiceProperties())) {
            producer.send(new ProducerRecord<>(topic, "game-id", message)).get();
        }

        var settlementProperties = SecureKafka.timelineServiceProperties();
        settlementProperties.put(ConsumerConfig.GROUP_ID_CONFIG, "timeline-service.round-resolution-it");
        settlementProperties.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        try (var consumer = consumerFor(settlementProperties)) {
            consumer.subscribe(List.of(topic));
            var seen = new ArrayList<String>();
            await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
                consumer.poll(Duration.ofMillis(500)).forEach(received -> seen.add(received.value()));
                assertThat(seen).contains(message);
            });
        }

        var projectionProperties = SecureKafka.readServiceProperties();
        projectionProperties.put(ConsumerConfig.GROUP_ID_CONFIG, "read-service.round-resolution-it");
        try (var consumer = consumerFor(projectionProperties)) {
            consumer.subscribe(List.of(topic));
            var pollTimeout = Duration.ofSeconds(10);
            assertThatThrownBy(() -> consumer.poll(pollTimeout)).isInstanceOf(TopicAuthorizationException.class);
        }
    }

    @Test
    void actorReceiptsAreRestrictedToGameProducerAndReadConsumer() throws Exception {
        var topic = "game.actor-round-plans";
        var message = UUID.randomUUID().toString();
        try (var producer = producerFor(SecureKafka.gameServiceProperties())) {
            producer.send(new ProducerRecord<>(topic, "game-id", message)).get();
        }
        var readProperties = SecureKafka.readServiceProperties();
        readProperties.put(ConsumerConfig.GROUP_ID_CONFIG, "read-service.actor-round-plans-it");
        readProperties.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        try (var consumer = consumerFor(readProperties)) {
            consumer.subscribe(List.of(topic));
            var seen = new ArrayList<String>();
            await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
                consumer.poll(Duration.ofMillis(500)).forEach(received -> seen.add(received.value()));
                assertThat(seen).contains(message);
            });
        }
        assertReceiptReadsDenied(SecureKafka.timelineServiceProperties(), "timeline-service.actor-round-plans-it");
    }

    @Test
    void observerCanReadPublicEventsButNeitherReceiptTopic() throws Exception {
        var observer = SecureKafka.clientProperties("observer");
        var message = UUID.randomUUID().toString();
        try (var producer = producerFor(SecureKafka.gameServiceProperties())) {
            producer.send(new ProducerRecord<>("game.events", "game-id", message))
                    .get();
        }
        observer.put(ConsumerConfig.GROUP_ID_CONFIG, "sim-lane-observer.public-it");
        observer.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        try (var consumer = consumerFor(observer)) {
            consumer.subscribe(List.of("game.events"));
            var seen = new ArrayList<String>();
            await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
                consumer.poll(Duration.ofMillis(500)).forEach(received -> seen.add(received.value()));
                assertThat(seen).contains(message);
            });
        }
        assertReceiptReadsDenied(observer, "sim-lane-observer.actor-round-plans-it");
    }

    private static void assertReceiptReadsDenied(Properties properties, String group) {
        properties.put(ConsumerConfig.GROUP_ID_CONFIG, group);
        var pollTimeout = Duration.ofSeconds(10);
        for (var restricted : List.of("game.actor-round-plans", "game.actor-round-plans.dlq")) {
            try (var consumer = consumerFor(properties)) {
                consumer.subscribe(List.of(restricted));
                assertThatThrownBy(() -> consumer.poll(pollTimeout)).isInstanceOf(TopicAuthorizationException.class);
            }
        }
    }

    @Test
    void serviceDeadLetterWriteGrantsMatchTheTopicsItOwns() throws Exception {
        assertCanProduce(SecureKafka.timelineServiceProperties(), "game.events.dlq");
        assertCanProduce(SecureKafka.timelineServiceProperties(), "game.round-resolution.dlq");
        assertCanProduce(SecureKafka.readServiceProperties(), "game.actor-round-plans.dlq");
        assertCanProduce(SecureKafka.readServiceProperties(), "game.events.dlq");
        assertCanProduce(SecureKafka.readServiceProperties(), "timeline.events.dlq");
        assertCanProduce(SecureKafka.gameServiceProperties(), "timeline.events.dlq");
        assertCanProduce(SecureKafka.gameServiceProperties(), "game.commands.dlq");
    }

    @Test
    void readCannotConsumeDeadLettersOrParkFrozenRounds() {
        var read = SecureKafka.readServiceProperties();
        read.put(ConsumerConfig.GROUP_ID_CONFIG, "read-service.dlq-it");
        var timeout = Duration.ofSeconds(10);
        for (var topic : List.of("game.events.dlq", "timeline.events.dlq")) {
            try (var consumer = consumerFor(read)) {
                consumer.subscribe(List.of(topic));
                assertThatThrownBy(() -> consumer.poll(timeout)).isInstanceOf(TopicAuthorizationException.class);
            }
        }
        try (var producer = producerFor(SecureKafka.readServiceProperties())) {
            var future = producer.send(new ProducerRecord<>("game.round-resolution.dlq", "key", "denied"));
            assertThatThrownBy(future::get)
                    .isInstanceOf(ExecutionException.class)
                    .cause()
                    .isInstanceOf(TopicAuthorizationException.class);
        }
    }

    @Test
    void producingOutsideGrantedTopicSetIsDeniedAndLogged() {
        try (var producer = producerFor(SecureKafka.readServiceProperties())) {
            var future = producer.send(new ProducerRecord<>("game.events", "key", "should-be-denied"));
            assertThatThrownBy(future::get)
                    .isInstanceOf(ExecutionException.class)
                    .cause()
                    .isInstanceOf(TopicAuthorizationException.class);
        }

        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            var authorizerLog = KafkaAuthorizerLog.read();
            assertThat(authorizerLog)
                    .contains("Principal = User:read-service")
                    .contains("Denied")
                    .contains("Topic:LITERAL:game.events");
        });
    }

    @Test
    void timelinePublisherCannotReadWritingDataWithItsOwnGroup() {
        var properties = SecureKafka.timelineServiceProperties();
        properties.put(ConsumerConfig.GROUP_ID_CONFIG, "timeline-service.writing-denied-it");
        properties.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        try (var consumer = consumerFor(properties)) {
            consumer.subscribe(List.of("timeline.events"));
            var timeout = Duration.ofSeconds(10);
            assertThatThrownBy(() -> consumer.poll(timeout)).isInstanceOf(TopicAuthorizationException.class);
        }
    }

    @Test
    void consumingOutsideGrantedTopicSetIsDenied() {
        // timeline-service has no grant on
        // game.commands, which only game-service's PlayerReconnectKafkaConsumer is authorized to read.
        var consumerProperties = SecureKafka.timelineServiceProperties();
        consumerProperties.put(ConsumerConfig.GROUP_ID_CONFIG, "timeline-service.topic-access-control-it");
        consumerProperties.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        try (var consumer = consumerFor(consumerProperties)) {
            consumer.subscribe(List.of("game.commands"));
            var pollTimeout = Duration.ofSeconds(10);
            assertThatThrownBy(() -> consumer.poll(pollTimeout)).isInstanceOf(TopicAuthorizationException.class);
        }
    }

    private static KafkaProducer<String, String> producerFor(Properties properties) {
        properties.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        properties.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        // Idempotence requires cluster-wide IDEMPOTENT_WRITE, which would otherwise surface a
        // ClusterAuthorizationException before the topic-level ACL check this test targets ever runs.
        properties.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, false);
        return new KafkaProducer<>(properties);
    }

    private static KafkaConsumer<String, String> consumerFor(Properties properties) {
        properties.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        properties.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        return new KafkaConsumer<>(properties);
    }

    private static void assertCanProduce(Properties properties, String topic) throws Exception {
        try (var producer = producerFor(properties)) {
            var result = producer.send(new ProducerRecord<>(
                            topic, 1, "key", UUID.randomUUID().toString()))
                    .get();
            assertThat(result.partition()).isOne();
        }
    }
}
