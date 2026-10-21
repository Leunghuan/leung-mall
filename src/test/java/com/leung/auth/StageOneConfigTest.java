package com.leung.auth;

import com.leung.config.AuthSafetyConfig;
import com.leung.config.KafkaTopicConfig;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class StageOneConfigTest {
    @Test void developmentAidsCannotBeEnabledInDefaultProfile() {
        assertThrows(IllegalStateException.class, () -> new AuthSafetyConfig(new MockEnvironment(), true, false));
        assertThrows(IllegalStateException.class, () -> new AuthSafetyConfig(new MockEnvironment(), false, true));
        MockEnvironment dev = new MockEnvironment();
        dev.setActiveProfiles("dev");
        assertDoesNotThrow(() -> new AuthSafetyConfig(dev, true, true));
    }

    @Test void topicReplicaSettingsMatchEnvironment() {
        assertEquals(1, new KafkaTopicConfig(1, 1).orderCreatedTopic().replicationFactor());
        assertEquals(3, new KafkaTopicConfig(3, 2).orderCreatedTopic().replicationFactor());
        assertEquals("2", new KafkaTopicConfig(3, 2).orderCreatedTopic().configs().get("min.insync.replicas"));
        assertThrows(IllegalArgumentException.class, () -> new KafkaTopicConfig(1, 2));
    }

    @Test @SuppressWarnings("unchecked")
    void composeUsesExplicitPasswordsAndSingleBrokerApplicationSettings() throws Exception {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        try (InputStream input = Files.newInputStream(Paths.get("docker-compose.yml"))) {
            Map<String, Object> compose = new Yaml(options).load(input);
            Map<String, Object> services = (Map<String, Object>) compose.get("services");
            Map<String, Object> app = (Map<String, Object>) services.get("app");
            Map<String, Object> env = (Map<String, Object>) app.get("environment");
            assertEquals("dev", env.get("SPRING_PROFILES_ACTIVE"));
            assertEquals(1, env.get("LEUNG_KAFKA_REPLICAS"));
            assertEquals(1, env.get("LEUNG_KAFKA_MIN_ISR"));
            assertTrue(env.get("SPRING_DATASOURCE_PASSWORD").toString().contains(":?"));
            assertTrue(env.get("SPRING_REDIS_PASSWORD").toString().contains(":?"));
        }
    }

    @Test void jdbcDriverSupportsJava8AndModernMysqlAuthentication() throws Exception {
        assertNotNull(Class.forName("com.mysql.cj.jdbc.Driver").newInstance());
    }
}
