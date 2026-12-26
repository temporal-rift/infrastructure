package io.github.temporalrift.systemtest.security;

import java.util.Properties;

import org.apache.kafka.clients.CommonClientConfigs;

import io.github.temporalrift.systemtest.E2eKafka;

/** Credentials from the isolated security fixture, with a separate login for each role. */
final class SecureKafka {
    private SecureKafka() {}

    static Properties clientProperties(String principal) {
        var properties = E2eKafka.credentials("security", principal);
        properties.put(CommonClientConfigs.BOOTSTRAP_SERVERS_CONFIG, "localhost:39092");
        return properties;
    }

    static Properties adminProperties() {
        return clientProperties("admin");
    }

    static Properties gameServiceProperties() {
        return clientProperties("game-service");
    }

    static Properties timelineServiceProperties() {
        return clientProperties("timeline-service");
    }

    static Properties readServiceProperties() {
        return clientProperties("read-service");
    }
}
