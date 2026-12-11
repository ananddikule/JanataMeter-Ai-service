package com.janmeterai.service.janmeteraiservice.config;

import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.config.TopicConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

@Configuration
@ConditionalOnProperty(name = "janmeter.work-news.enabled", havingValue = "true")
public class WorkNewsKafkaTopics {
    @Bean NewTopic workNewsSearchTopic(@Value("${janmeter.work-news.search-topic:janmeter.work-news.search.v1}") String name,
                                       @Value("${janmeter.kafka.topic-replicas:1}") int replicas) {
        return topic(name, 604800000L, replicas);
    }
    @Bean NewTopic workNewsProcessTopic(@Value("${janmeter.work-news.process-topic:janmeter.work-news.process.v1}") String name,
                                        @Value("${janmeter.kafka.topic-replicas:1}") int replicas) {
        return topic(name, 604800000L, replicas);
    }
    @Bean NewTopic workNewsRetryTopic(@Value("${janmeter.work-news.retry-topic:janmeter.work-news.retry.v1}") String name,
                                      @Value("${janmeter.kafka.topic-replicas:1}") int replicas) {
        return topic(name, 1209600000L, replicas);
    }
    @Bean NewTopic workNewsDltTopic(@Value("${janmeter.work-news.dlt-topic:janmeter.work-news.dlt.v1}") String name,
                                    @Value("${janmeter.kafka.topic-replicas:1}") int replicas) {
        return topic(name, 2592000000L, replicas);
    }
    private NewTopic topic(String name, long retention, int replicas) {
        return TopicBuilder.name(name).partitions(3).replicas(replicas)
                .config(TopicConfig.CLEANUP_POLICY_CONFIG, TopicConfig.CLEANUP_POLICY_DELETE)
                .config(TopicConfig.RETENTION_MS_CONFIG, Long.toString(retention))
                .config(TopicConfig.MIN_IN_SYNC_REPLICAS_CONFIG, replicas > 1 ? "2" : "1").build();
    }
}
