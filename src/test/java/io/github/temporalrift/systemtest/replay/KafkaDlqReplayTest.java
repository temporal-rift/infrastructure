package io.github.temporalrift.systemtest.replay;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.Node;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.record.TimestampType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Dead-letter replay argument parsing and record filtering, checked without any broker. */
class KafkaDlqReplayTest {

    @TempDir
    private Path temp;

    @Test
    void mainWithCompleteArgumentsReplaysNothingWhenTheDeadLetterTopicIsEmpty() throws Exception {
        replayEmptyDeadLetterTopic("game.events");
    }

    @Test
    void restrictedDeadLettersCannotBePromotedToSourceEvents() {
        var properties = new Properties();
        for (var source : List.of("game.round-resolution", "game.actor-round-plans")) {
            assertThatThrownBy(() -> KafkaDlqReplay.replay(properties, source, "game-1"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Unsupported source topic");
        }
    }

    @Test
    void replayLetsKafkaTimestampAnOldRecordAndPreservesItsEventTime() throws Exception {
        var source = "game.events";
        var deadLetter = new TopicPartition(source + ".dlq", 1);
        var key = "game-1".getBytes(StandardCharsets.UTF_8);
        var value = "{}".getBytes(StandardCharsets.UTF_8);
        var occurredAt = "2020-01-01T00:00:00Z".getBytes(StandardCharsets.UTF_8);
        var headers = new RecordHeaders().add("occurredAt", occurredAt).add("kafka_dlt-exception-fqcn", new byte[0]);
        var parked = new ConsumerRecord<>(
                deadLetter.topic(),
                deadLetter.partition(),
                0L,
                1_577_836_800_000L,
                TimestampType.CREATE_TIME,
                key.length,
                value.length,
                key,
                value,
                headers,
                Optional.empty());
        var partition = new PartitionInfo(deadLetter.topic(), deadLetter.partition(), null, new Node[0], new Node[0]);
        var partitions = List.of(partition);

        try (var consumers = mockConstruction(KafkaConsumer.class, (mock, context) -> {
                    when(mock.partitionsFor(deadLetter.topic())).thenReturn(partitions);
                    when(mock.endOffsets(any())).thenReturn(Map.of(deadLetter, 1L));
                    when(mock.position(deadLetter)).thenReturn(0L, 1L);
                    when(mock.poll(any(Duration.class)))
                            .thenReturn(new ConsumerRecords<>(Map.of(deadLetter, List.of(parked)), Map.of()));
                });
                var producers = mockConstruction(
                        KafkaProducer.class,
                        (mock, context) -> when(mock.send(any())).thenAnswer(invocation -> {
                            ProducerRecord<byte[], byte[]> published = invocation.getArgument(0);
                            assertThat(published.timestamp()).isNull();
                            assertThat(published.topic()).isEqualTo(source);
                            assertThat(published.partition()).isEqualTo(deadLetter.partition());
                            assertThat(published.key()).isEqualTo(key);
                            assertThat(published.value()).isEqualTo(value);
                            assertThat(published
                                            .headers()
                                            .lastHeader("occurredAt")
                                            .value())
                                    .isEqualTo(occurredAt);
                            assertThat(published.headers().headers("kafka_dlt-exception-fqcn"))
                                    .isEmpty();
                            return CompletableFuture.completedFuture(null);
                        }))) {
            assertThat(KafkaDlqReplay.replay(new Properties(), source, "game-1"))
                    .isEqualTo(1);
            verify(consumers.constructed().get(0)).assign(List.of(deadLetter));
            verify(producers.constructed().get(0)).send(any());
        }
    }

    private void replayEmptyDeadLetterTopic(String source) throws Exception {
        var config = temp.resolve("command.properties");
        Files.writeString(config, "security.protocol=PLAINTEXT\n");
        var deadLetterTopic = source + ".dlq";
        var deadLetter = new TopicPartition(deadLetterTopic, 0);
        var partitions = List.of(new PartitionInfo(deadLetterTopic, 0, null, new Node[0], new Node[0]));

        try (var consumers = mockConstruction(KafkaConsumer.class, (mock, context) -> {
                    when(mock.partitionsFor(deadLetterTopic)).thenReturn(partitions);
                    when(mock.endOffsets(any())).thenReturn(Map.of(deadLetter, 0L));
                    when(mock.position(deadLetter)).thenReturn(0L);
                });
                var producers = mockConstruction(KafkaProducer.class)) {
            KafkaDlqReplay.main(new String[] {
                "--bootstrap-server",
                "broker:9092",
                "--source-topic",
                source,
                "--game-id",
                "game-1",
                "--command-config",
                config.toString()
            });

            var consumer = consumers.constructed().get(0);
            verify(consumer).assign(List.of(deadLetter));
            verify(producers.constructed().get(0)).flush();
        }
    }

    @Test
    void mainRejectsMissingRequiredOptions() {
        assertThatThrownBy(() -> KafkaDlqReplay.main(new String[] {"--bootstrap-server", "broker:9092"}))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("--source-topic");
    }

    @Test
    void mainRejectsAnIncompletePair() {
        assertThatThrownBy(() -> KafkaDlqReplay.main(new String[] {"--bootstrap-server"}))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void mainRejectsDuplicateAndUnknownOptions() {
        assertThatThrownBy(() -> KafkaDlqReplay.main(new String[] {
                    "--bootstrap-server", "a",
                    "--bootstrap-server", "b",
                    "--source-topic", "game.events",
                    "--game-id", "g"
                }))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("--bootstrap-server");
        assertThatThrownBy(() -> KafkaDlqReplay.main(new String[] {
                    "--bootstrap-server", "a",
                    "--source-topic", "game.events",
                    "--game-id", "g",
                    "--nope", "x"
                }))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("--nope");
    }

    @Test
    void mainRejectsUnsupportedSourceTopics() {
        assertThatThrownBy(() -> KafkaDlqReplay.main(
                        new String[] {"--bootstrap-server", "a", "--source-topic", "other.topic", "--game-id", "g"}))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("other.topic");
    }

    @Test
    void belongsToGameMatchesKeysAndGameIdHeaders() {
        var byKey = new ConsumerRecord<>("game.events", 0, 0L, "game-1".getBytes(StandardCharsets.UTF_8), new byte[0]);
        var byHeader = new ConsumerRecord<byte[], byte[]>("game.events", 0, 0L, null, new byte[0]);
        byHeader.headers().add("gameId", "game-2".getBytes(StandardCharsets.UTF_8));
        var unrelated = new ConsumerRecord<byte[], byte[]>("game.events", 0, 0L, null, new byte[0]);

        assertThat(KafkaDlqReplay.belongsToGame(byKey, "game-1")).isTrue();
        assertThat(KafkaDlqReplay.belongsToGame(byHeader, "game-2")).isTrue();
        assertThat(KafkaDlqReplay.belongsToGame(unrelated, "game-1")).isFalse();
        assertThat(KafkaDlqReplay.belongsToGame(byKey, "other")).isFalse();
    }

    @Test
    void applicationHeadersDropDeadLetterDiagnosticsAndKeepApplicationHeaders() {
        var headers = new RecordHeaders()
                .add("gameId", "game-1".getBytes(StandardCharsets.UTF_8))
                .add("kafka_dlt-exception-fqcn", "boom".getBytes(StandardCharsets.UTF_8));

        var retained = KafkaDlqReplay.applicationHeaders(headers);

        assertThat(retained.headers("gameId")).hasSize(1);
        assertThat(retained.headers("kafka_dlt-exception-fqcn")).isEmpty();
    }
}
