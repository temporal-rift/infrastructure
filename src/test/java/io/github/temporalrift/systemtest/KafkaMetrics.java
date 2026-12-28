package io.github.temporalrift.systemtest;

import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Set;

import org.apache.kafka.clients.producer.RecordMetadata;

/** Wait for committed offsets without granting the fixture access to service groups. */
final class KafkaMetrics {
    private static final Set<String> GROUPS = Set.of(
            "game-service.session.era-resolution-completed",
            "game-service.session.round-resolution-settled",
            "read-service.projection.timeline-events");
    private static final HttpRequest REQUEST = HttpRequest.newBuilder(URI.create("http://localhost:19308/metrics"))
            .timeout(Duration.ofSeconds(5))
            .GET()
            .build();

    private KafkaMetrics() {}

    static void awaitConsumption(RecordMetadata last) {
        await().alias("Game and Read commit past replay offset " + last.offset())
                .atMost(Duration.ofSeconds(45))
                .pollInterval(Duration.ofSeconds(1))
                .until(() -> {
                    var metrics = scrape();
                    return GROUPS.stream().allMatch(group -> committed(metrics, group, last));
                });
    }

    private static boolean committed(String metrics, String group, RecordMetadata last) {
        return metrics.lines()
                .filter(line -> line.startsWith("kafka_consumergroup_current_offset{"))
                .filter(line -> line.contains("consumergroup=\"" + group + "\""))
                .filter(line -> line.contains("topic=\"" + last.topic() + "\""))
                .filter(line -> line.contains("partition=\"" + last.partition() + "\""))
                .anyMatch(line ->
                        Double.parseDouble(line.substring(line.indexOf('}') + 1).strip()) > last.offset());
    }

    static String scrape() {
        try (var client = HttpClient.newHttpClient()) {
            var response = client.send(REQUEST, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new IllegalStateException("Kafka metrics HTTP status " + response.statusCode());
            }
            return response.body();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Kafka metrics interrupted", interrupted);
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot fetch Kafka metrics", failure);
        }
    }
}
