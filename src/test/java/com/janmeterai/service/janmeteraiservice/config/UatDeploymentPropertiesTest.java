package com.janmeterai.service.janmeteraiservice.config;

import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertiesPropertySource;
import org.springframework.core.env.PropertySourcesPropertyResolver;
import org.springframework.core.io.ClassPathResource;
import java.util.Map;
import java.util.Properties;
import static org.junit.jupiter.api.Assertions.*;

class UatDeploymentPropertiesTest {
    private PropertySourcesPropertyResolver config(Map<String, Object> environment) throws Exception {
        Properties profile = new Properties();
        try (var stream = new ClassPathResource("application-uat.properties").getInputStream()) {
            profile.load(stream);
        }
        MutablePropertySources sources = new MutablePropertySources();
        sources.addLast(new MapPropertySource("deployment", environment));
        sources.addLast(new PropertiesPropertySource("uat", profile));
        return new PropertySourcesPropertyResolver(sources);
    }

    @Test void deploymentSecretKeysResolveWithoutLegacyAliases() throws Exception {
        var config = config(Map.of("SPRING_DATASOURCE_PASSWORD", "test-db-secret",
                "JANMETER_JWT_SECRET", "test-jwt-secret", "OPENAI_API_KEY", "test-openai-key"));
        assertEquals("test-db-secret", config.getRequiredProperty("spring.datasource.password"));
        assertEquals("test-openai-key", config.getRequiredProperty("spring.ai.openai.api-key"));
        assertEquals("jdbc:postgresql://postgresql.database.svc.cluster.local:5432/janmeter",
                config.getRequiredProperty("spring.datasource.url"));
    }

    @Test void legacySecretAliasesStillResolve() throws Exception {
        var config = config(Map.of("DB_PASSWORD", "old-db-secret", "JWT_SECRET", "old-jwt-secret"));
        assertEquals("old-db-secret", config.getRequiredProperty("spring.datasource.password"));
    }

    @Test void uatUsesSharedInfrastructureAndNoRedisPassword() throws Exception {
        var config = config(Map.of());
        assertEquals("redis.cache.svc.cluster.local", config.getRequiredProperty("spring.data.redis.host"));
        assertEquals("", config.getRequiredProperty("spring.data.redis.password"));
        assertEquals("kafka.messaging.svc.cluster.local:9092", config.getRequiredProperty("spring.kafka.bootstrap-servers"));
        assertEquals("PLAINTEXT", config.getRequiredProperty("spring.kafka.properties.security.protocol"));
    }

    @Test void deploymentCanOverrideInfrastructure() throws Exception {
        var config = config(Map.of("SPRING_DATASOURCE_URL", "jdbc:postgresql://custom:5432/test",
                "SPRING_DATA_REDIS_PASSWORD", "redis-secret", "SPRING_KAFKA_BOOTSTRAP_SERVERS", "other-kafka:9092"));
        assertEquals("jdbc:postgresql://custom:5432/test", config.getRequiredProperty("spring.datasource.url"));
        assertEquals("redis-secret", config.getRequiredProperty("spring.data.redis.password"));
        assertEquals("other-kafka:9092", config.getRequiredProperty("spring.kafka.bootstrap-servers"));
    }
}
