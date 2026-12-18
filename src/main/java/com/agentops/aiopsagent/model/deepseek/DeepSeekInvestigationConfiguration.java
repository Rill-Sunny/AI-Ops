package com.agentops.aiopsagent.model.deepseek;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

import java.math.BigDecimal;

@Configuration(proxyBeanMethods = false)
@Profile("api")
class DeepSeekInvestigationConfiguration {
    @Bean
    DeepSeekInvestigationPlanner deepSeekInvestigationPlanner(Environment env) {
        Integer replayPort = env.getProperty("DEEPSEEK_REPLAY_PORT", Integer.class);
        if (replayPort != null) return DeepSeekInvestigationPlanner.fixture(replayPort);
        var hit = env.getProperty("DEEPSEEK_CACHED_INPUT_USD_PER_MILLION", BigDecimal.class);
        var miss = env.getProperty("DEEPSEEK_INPUT_USD_PER_MILLION", BigDecimal.class);
        var output = env.getProperty("DEEPSEEK_OUTPUT_USD_PER_MILLION", BigDecimal.class);
        var rates = hit == null || miss == null || output == null ? null : new DeepSeekInvestigationPlanner.Rates(hit, miss, output);
        return DeepSeekInvestigationPlanner.provider(env.getProperty("DEEPSEEK_API_KEY"), rates);
    }
}
