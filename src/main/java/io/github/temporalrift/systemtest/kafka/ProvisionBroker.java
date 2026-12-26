package io.github.temporalrift.systemtest.kafka;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AlterConfigOp;
import org.apache.kafka.clients.admin.ConfigEntry;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.acl.AclBinding;
import org.apache.kafka.common.acl.AclBindingFilter;
import org.apache.kafka.common.config.ConfigResource;
import org.apache.kafka.common.config.TopicConfig;

/** Runs after broker readiness and before any application starts. */
public final class ProvisionBroker {
    private ProvisionBroker() {}

    public static void main(String[] args)
            throws IOException, ExecutionException, InterruptedException, TimeoutException {
        if (args.length != 1) {
            throw new IllegalArgumentException("Expected a Kafka topic policy file");
        }
        var policy = BrokerPolicy.load(read(args[0]), System.getenv());
        var settings = read("/identity/client.properties");
        settings.setProperty("bootstrap.servers", "kafka:9092");
        try (var admin = Admin.create(settings)) {
            provision(admin, policy);
        }
    }

    static void provision(Admin admin, BrokerPolicy policy)
            throws ExecutionException, InterruptedException, TimeoutException {
        var missing = missingGrants(policy, currentGrants(admin));
        reconcileTopics(admin, policy);
        if (!missing.isEmpty()) {
            admin.createAcls(missing).all().get(30, TimeUnit.SECONDS);
        }
        for (int tries = 0; tries < 40; tries++) {
            if (missingGrants(policy, currentGrants(admin)).isEmpty()) {
                return;
            }
            Thread.sleep(250);
        }
        throw new IllegalStateException("Kafka permissions have not converged");
    }

    static Set<AclBinding> missingGrants(BrokerPolicy policy, Set<AclBinding> current) {
        if (!policy.grants().containsAll(current)) {
            throw new IllegalStateException("Unexpected broker ACLs. Refusing startup.");
        }
        var missing = new HashSet<>(policy.grants());
        missing.removeAll(current);
        return missing;
    }

    private static Set<AclBinding> currentGrants(Admin admin)
            throws ExecutionException, InterruptedException, TimeoutException {
        return Set.copyOf(admin.describeAcls(AclBindingFilter.ANY).values().get(15, TimeUnit.SECONDS));
    }

    private static void reconcileTopics(Admin admin, BrokerPolicy policy)
            throws ExecutionException, InterruptedException, TimeoutException {
        var existing = admin.listTopics().names().get(30, TimeUnit.SECONDS);
        var create = policy.retention().keySet().stream()
                .filter(name -> !existing.contains(name))
                .map(name -> new NewTopic(name, 3, (short) 1))
                .toList();
        if (!create.isEmpty()) {
            admin.createTopics(create).all().get(30, TimeUnit.SECONDS);
        }
        var updates = new HashMap<ConfigResource, java.util.Collection<AlterConfigOp>>();
        policy.retention()
                .forEach((name, value) -> updates.put(
                        new ConfigResource(ConfigResource.Type.TOPIC, name),
                        List.of(new AlterConfigOp(
                                new ConfigEntry(TopicConfig.RETENTION_MS_CONFIG, value), AlterConfigOp.OpType.SET))));
        admin.incrementalAlterConfigs(updates).all().get(30, TimeUnit.SECONDS);
    }

    private static Properties read(String path) throws IOException {
        var properties = new Properties();
        try (var input = Files.newInputStream(Path.of(path))) {
            properties.load(input);
        }
        return properties;
    }
}
