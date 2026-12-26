package io.github.temporalrift.systemtest.kafka;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

import org.apache.kafka.common.acl.AccessControlEntry;
import org.apache.kafka.common.acl.AclBinding;
import org.apache.kafka.common.acl.AclOperation;
import org.apache.kafka.common.acl.AclPermissionType;
import org.apache.kafka.common.resource.PatternType;
import org.apache.kafka.common.resource.ResourcePattern;
import org.apache.kafka.common.resource.ResourceType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class BrokerPolicyTest {
    private final Properties topics = new Properties();

    @BeforeEach
    void readPolicy() throws IOException {
        try (var input = Files.newInputStream(Path.of("kafka-topics.properties"))) {
            topics.load(input);
        }
    }

    @Test
    void repeatedProvisioningOnlyAddsMissingEntries() {
        var policy = BrokerPolicy.load(topics, Map.of());
        assertThat(ProvisionBroker.missingGrants(policy, policy.grants())).isEmpty();
        assertThat(ProvisionBroker.missingGrants(policy, Set.of())).isEqualTo(policy.grants());
        assertThat(policy.grants())
                .noneMatch(a -> a.entry().principal().contains("observer")
                        || a.entry().principal().contains("injector"));
        assertThat(policy.grants())
                .filteredOn(a -> "User:metrics".equals(a.entry().principal()))
                .isNotEmpty()
                .allMatch(a -> a.entry().operation() == AclOperation.DESCRIBE
                        && !"*".equals(a.pattern().name())
                        && !a.pattern().name().startsWith("game.actor-round-plans")
                        && !a.pattern().name().startsWith("game.round-resolution"));
    }

    @ParameterizedTest
    @CsvSource({
        "*,LITERAL,READ,ALLOW,metrics",
        "timeline.,PREFIXED,READ,ALLOW,metrics",
        "timeline.events,LITERAL,ALL,ALLOW,game-service",
        "timeline.events,LITERAL,READ,DENY,read-service",
        "timeline.events,LITERAL,READ,ALLOW,*"
    })
    void refusesUnexpectedPermissions(
            String name, PatternType type, AclOperation op, AclPermissionType permission, String role) {
        var policy = BrokerPolicy.load(topics, Map.of());
        var extra = new AclBinding(
                new ResourcePattern(ResourceType.TOPIC, name, type),
                new AccessControlEntry("User:" + role, "*", op, permission));
        var current = Set.of(extra);
        assertThatIllegalStateException().isThrownBy(() -> ProvisionBroker.missingGrants(policy, current));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "1 timeline-service game-service observed",
                "1 timeline-service game-service,read-service,timeline-service observed",
                "1 unknown game-service,read-service observed",
                "1 timeline-service game-service,read-service"
            })
    void rejectsInvalidTimelinePolicy(String row) {
        topics.setProperty("timeline.events", row);
        assertThatIllegalArgumentException().isThrownBy(() -> BrokerPolicy.load(topics, Map.of()));
    }

    @Test
    void laneCanOnlyInjectOnExplicitRequest() {
        var lane = Map.of("KAFKA_AUDIENCE", "simulation", "SIMULATION_LANE", "lane-a");
        var policy = BrokerPolicy.load(topics, lane);
        assertThat(policy.grants()).noneMatch(a -> a.entry().principal().contains("injector"));
        assertThat(policy.grants())
                .filteredOn(a -> "User:lane-a-observer".equals(a.entry().principal()))
                .extracting(a -> a.pattern().name())
                .containsExactlyInAnyOrder("game.events", "timeline.events", "lane-a-observer.", "read-service.");
        var redelivery = BrokerPolicy.load(
                topics,
                Map.of("KAFKA_AUDIENCE", "simulation", "SIMULATION_LANE", "lane-a", "KAFKA_REDELIVERY", "true"));
        assertThat(ProvisionBroker.missingGrants(redelivery, policy.grants()))
                .hasSize(2)
                .allMatch(a -> "User:lane-a-injector".equals(a.entry().principal())
                        && a.entry().operation() == AclOperation.WRITE);
    }

    @Test
    void refusesUnknownAudienceOrInvalidLane() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> BrokerPolicy.load(topics, Map.of("KAFKA_AUDIENCE", "unknown")));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> BrokerPolicy.load(
                        topics, Map.of("KAFKA_AUDIENCE", "simulation", "SIMULATION_LANE", "../lane")));
    }
}
