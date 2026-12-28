package io.github.temporalrift.systemtest.kafka;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AlterConfigsResult;
import org.apache.kafka.clients.admin.CreateAclsResult;
import org.apache.kafka.clients.admin.CreateTopicsResult;
import org.apache.kafka.clients.admin.DescribeAclsResult;
import org.apache.kafka.clients.admin.ListTopicsResult;
import org.apache.kafka.common.KafkaFuture;
import org.apache.kafka.common.acl.AccessControlEntry;
import org.apache.kafka.common.acl.AclBinding;
import org.apache.kafka.common.acl.AclBindingFilter;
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
    void createsMissingResourcesAndReappliesRetentionOnRestart() throws Exception {
        var policy = BrokerPolicy.load(topics, Map.of("KAFKA_AUDIENCE", "e2e"));
        var admin = mock(Admin.class);
        var initial = mock(DescribeAclsResult.class);
        var complete = mock(DescribeAclsResult.class);
        when(initial.values()).thenReturn(KafkaFuture.completedFuture(Set.of()));
        when(complete.values()).thenReturn(KafkaFuture.completedFuture(policy.grants()));
        when(admin.describeAcls(AclBindingFilter.ANY)).thenReturn(initial, complete);
        var existing = mock(ListTopicsResult.class);
        when(existing.names())
                .thenReturn(
                        KafkaFuture.completedFuture(Set.of()),
                        KafkaFuture.completedFuture(policy.retention().keySet()));
        when(admin.listTopics()).thenReturn(existing);
        var created = mock(CreateTopicsResult.class);
        when(admin.createTopics(anyCollection())).thenReturn(created);
        when(created.all()).thenReturn(KafkaFuture.completedFuture(null));
        var updated = mock(AlterConfigsResult.class);
        when(admin.incrementalAlterConfigs(anyMap())).thenReturn(updated);
        when(updated.all()).thenReturn(KafkaFuture.completedFuture(null));
        var granted = mock(CreateAclsResult.class);
        when(admin.createAcls(policy.grants())).thenReturn(granted);
        when(granted.all()).thenReturn(KafkaFuture.completedFuture(null));

        ProvisionBroker.provision(admin, policy);
        ProvisionBroker.provision(admin, policy);

        verify(admin).createTopics(anyCollection());
        verify(admin).createAcls(policy.grants());
        verify(admin, times(2)).incrementalAlterConfigs(anyMap());
    }

    @Test
    void unexpectedGrantsStopProvisioningBeforeAnyChanges() {
        var policy = BrokerPolicy.load(topics, Map.of());
        var fixture = BrokerPolicy.load(topics, Map.of("KAFKA_AUDIENCE", "security"));
        var admin = mock(Admin.class);
        var acls = mock(DescribeAclsResult.class);
        when(acls.values()).thenReturn(KafkaFuture.completedFuture(fixture.grants()));
        when(admin.describeAcls(AclBindingFilter.ANY)).thenReturn(acls);
        assertThatIllegalStateException().isThrownBy(() -> ProvisionBroker.provision(admin, policy));
        verify(admin, never()).listTopics();
        verify(admin, never()).createAcls(anyCollection());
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
    void readCanOnlyWriteDeadLettersForItsThreeSubscriptions() {
        var policy = BrokerPolicy.load(topics, Map.of());
        assertThat(policy.grants())
                .filteredOn(acl -> "User:read-service".equals(acl.entry().principal())
                        && acl.entry().operation() == AclOperation.WRITE)
                .extracting(acl -> acl.pattern().name())
                .containsExactlyInAnyOrder("game.events.dlq", "timeline.events.dlq", "game.actor-round-plans.dlq");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "1 timeline-service -",
                "1 game-service,read-service -",
                "1 timeline-service,read-service read-service"
            })
    void rejectsDeadLetterPolicyDrift(String row) {
        topics.setProperty("game.events.dlq", row);
        assertThatIllegalArgumentException().isThrownBy(() -> BrokerPolicy.load(topics, Map.of()));
    }

    @Test
    void grantOrderDoesNotChangeThePolicy() {
        var expected = BrokerPolicy.load(topics, Map.of());
        topics.setProperty("timeline.events", "604800000 timeline-service read-service,game-service observed");
        topics.setProperty("game.events.dlq", "2592000000 read-service,timeline-service -");
        assertThat(BrokerPolicy.load(topics, Map.of())).isEqualTo(expected);
    }

    @Test
    void rejectsDeadLettersWithoutASource() {
        topics.setProperty("unknown.dlq", "1 read-service -");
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
