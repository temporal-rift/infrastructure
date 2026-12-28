package io.github.temporalrift.systemtest.kafka;

import static org.apache.kafka.common.acl.AclOperation.DESCRIBE;
import static org.apache.kafka.common.acl.AclOperation.READ;
import static org.apache.kafka.common.acl.AclOperation.WRITE;
import static org.apache.kafka.common.resource.PatternType.LITERAL;
import static org.apache.kafka.common.resource.PatternType.PREFIXED;
import static org.apache.kafka.common.resource.ResourceType.GROUP;
import static org.apache.kafka.common.resource.ResourceType.TOPIC;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

import org.apache.kafka.common.acl.AccessControlEntry;
import org.apache.kafka.common.acl.AclBinding;
import org.apache.kafka.common.acl.AclOperation;
import org.apache.kafka.common.acl.AclPermissionType;
import org.apache.kafka.common.resource.ResourcePattern;

/** Exact grants for one dedicated Compose broker. Any additional grant blocks startup. */
record BrokerPolicy(Map<String, String> retention, Set<AclBinding> grants) {
    private static final Set<String> SERVICES = Set.of("game-service", "timeline-service", "read-service");
    private static final String TIMELINE_EVENTS = "timeline.events";
    private static final Set<String> OBSERVED = Set.of("game.events", TIMELINE_EVENTS);

    static BrokerPolicy load(Properties topics, Map<String, String> environment) {
        var grants = new HashSet<AclBinding>();
        var retention = new HashMap<String, String>();
        for (String name : topics.stringPropertyNames()) {
            String[] fields = topics.getProperty(name).strip().split("\\s+");
            if (!name.matches("[a-z][a-z.-]+")
                    || fields.length < 3
                    || fields.length > 4
                    || Long.parseLong(fields[0]) <= 0
                    || OBSERVED.contains(name) != (fields.length == 4)
                    || (fields.length == 4 && !"observed".equals(fields[3]))) {
                throw new IllegalArgumentException("Invalid Kafka topic policy");
            }
            if (TIMELINE_EVENTS.equals(name)
                    && !Set.of(fields[2].split(",", -1)).equals(Set.of("game-service", "read-service"))) {
                throw new IllegalArgumentException("Invalid timeline readers");
            }
            retention.put(name, fields[0]);
            addWriters(grants, topics, name, fields[1], fields[2]);
            for (String reader : fields[2].split(",", -1)) {
                serviceGrant(grants, name, reader, READ);
            }
            if (!name.startsWith("game.actor-round-plans") && !name.startsWith("game.round-resolution")) {
                grants.add(topic(name, "metrics", DESCRIBE));
            }
        }
        if (!retention.keySet().containsAll(OBSERVED)) {
            throw new IllegalArgumentException("Missing observed topics");
        }
        addFixtureGrants(grants, environment);
        return new BrokerPolicy(Map.copyOf(retention), Set.copyOf(grants));
    }

    private static void addWriters(
            Set<AclBinding> grants, Properties topics, String name, String writers, String readers) {
        if (!name.endsWith(".dlq")) {
            var target = topics.getProperty(name + ".dlq", "").strip().split("\\s+");
            if (target.length != 3 || !Set.of(readers.split(",", -1)).equals(Set.of(target[1].split(",", -1)))) {
                throw new IllegalArgumentException("Dead-letter writers must match source readers");
            }
            serviceGrant(grants, name, writers, WRITE);
            return;
        }
        var source = name.substring(0, name.length() - ".dlq".length());
        if (!"-".equals(readers) || source.endsWith(".dlq") || !topics.containsKey(source)) {
            throw new IllegalArgumentException("Invalid dead-letter source or readers");
        }
        for (String writer : writers.split(",", -1)) {
            serviceGrant(grants, name, writer, WRITE);
        }
    }

    private static void serviceGrant(Set<AclBinding> grants, String name, String service, AclOperation operation) {
        if ("-".equals(service)) {
            return;
        }
        if (!SERVICES.contains(service)) {
            throw new IllegalArgumentException("Unknown service in Kafka policy");
        }
        grants.add(topic(name, service, operation));
        if (operation == READ) {
            grants.add(group(service + ".", service, READ));
            grants.add(group(service + ".", "metrics", DESCRIBE));
        }
    }

    private static void addFixtureGrants(Set<AclBinding> grants, Map<String, String> env) {
        String audience = env.getOrDefault("KAFKA_AUDIENCE", "game");
        switch (audience) {
            case "game" -> {
                // Playable brokers never grant fixture access.
            }
            case "e2e" -> {
                grants.add(topic(TIMELINE_EVENTS, "e2e-observer", READ));
                grants.add(group("e2e-band-probe-", "e2e-observer", READ));
                grants.add(topic(TIMELINE_EVENTS, "e2e-injector", WRITE));
                grants.add(topic("game.events.dlq", "e2e-injector", WRITE));
            }
            case "security", "simulation" -> {
                boolean simulation = "simulation".equals(audience);
                String lane = simulation ? env.getOrDefault("SIMULATION_LANE", "") : "sim-lane";
                if (!lane.matches("[a-z0-9][a-z0-9-]*")) {
                    throw new IllegalArgumentException("Invalid lane identifier");
                }
                String observer = lane + "-observer";
                grants.add(group(observer + ".", observer, READ));
                if (simulation) {
                    grants.add(group("read-service.", observer, DESCRIBE));
                }
                for (String name : OBSERVED) {
                    grants.add(topic(name, observer, READ));
                    if (simulation && "true".equals(env.get("KAFKA_REDELIVERY"))) {
                        grants.add(topic(name, lane + "-injector", WRITE));
                    }
                }
            }
            default -> throw new IllegalArgumentException("Unknown Kafka audience");
        }
    }

    private static AclBinding topic(String name, String role, AclOperation operation) {
        return new AclBinding(new ResourcePattern(TOPIC, name, LITERAL), entry(role, operation));
    }

    private static AclBinding group(String prefix, String role, AclOperation operation) {
        return new AclBinding(new ResourcePattern(GROUP, prefix, PREFIXED), entry(role, operation));
    }

    private static AccessControlEntry entry(String role, AclOperation operation) {
        return new AccessControlEntry("User:" + role, "*", operation, AclPermissionType.ALLOW);
    }
}
