package com.knowledgeflow.ai.grounding;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.knowledgeflow.ai.grounding.scope.ScopeGateProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties({GroundingProperties.class, ScopeGateProperties.class, CompositionProperties.class})
public class GroundingConfiguration {

    @Bean
    GovernedComposer governedComposer(ObjectMapper objectMapper) {
        return new GovernedComposer(objectMapper);
    }
}
