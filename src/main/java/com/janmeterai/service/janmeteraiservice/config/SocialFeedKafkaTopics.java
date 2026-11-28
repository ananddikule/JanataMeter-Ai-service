package com.janmeterai.service.janmeteraiservice.config;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

@Configuration
@ConditionalOnProperty(name="janmeter.social.enabled",havingValue="true")
public class SocialFeedKafkaTopics {
    @Bean NewTopic socialSyncTopic(@Value("${janmeter.social.topic:janmeter.social.sync.v1}")String topic,
                                 @Value("${janmeter.kafka.topic-replicas:1}")int replicas){
        return TopicBuilder.name(topic).partitions(3).replicas(replicas).config("retention.ms","604800000")
                .config("cleanup.policy","delete").config("min.insync.replicas",replicas>1?"2":"1").build();
    }
}
