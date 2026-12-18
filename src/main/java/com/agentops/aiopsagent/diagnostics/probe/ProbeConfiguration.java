package com.agentops.aiopsagent.diagnostics.probe;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;

import com.agentops.aiopsagent.model.deepseek.DeepSeekProbe;
import com.agentops.aiopsagent.tools.metrics.MetricTool;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.web.server.context.WebServerInitializedEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods = false)
@Profile({"p0-mcp", "p0-model"})
class ProbeConfiguration {
    private static final String DEEPSEEK_ENDPOINT = "https://api.deepseek.com";
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .build();

    @Bean
    MetricTool metricTool(Environment env) {
        return new MetricTool(env.getRequiredProperty("P0_TASK_ID"),
                env.getRequiredProperty("P0_METRICS_PORT", Integer.class), env.getRequiredProperty("P0_METRICS_PASSWORD"), JSON);
    }

    @Bean
    @Profile("p0-mcp")
    Filter clientAuthentication(Environment env) {
        String key = env.getRequiredProperty("P0_CLIENT_KEY");
        if (key.isBlank()) {
            throw new IllegalArgumentException("Missing MCP client credential");
        }
        byte[] expected = ("Bearer " + key).getBytes(StandardCharsets.UTF_8);
        String task = env.getRequiredProperty("P0_TASK_ID");
        return (request, response, chain) -> {
            var http = (HttpServletRequest) request;
            String authorization = http.getHeader("Authorization");
            int denied = 0;
            if (http.getHeader("Origin") != null) {
                denied = 403;
            } else if (authorization == null || !MessageDigest.isEqual(expected, authorization.getBytes(StandardCharsets.UTF_8))) {
                denied = 401;
            }
            if (denied != 0) {
                LoggerFactory.getLogger(ProbeConfiguration.class).warn("mcp task={} client=unverified status={}", task, denied);
                ((HttpServletResponse) response).setStatus(denied);
                return;
            }
            chain.doFilter(request, response);
        };
    }

    @Bean
    @Profile("p0-mcp")
    ApplicationListener<WebServerInitializedEvent> boundPort() {
        return event -> System.out.println("P0_MCP_PORT=" + event.getWebServer().getPort());
    }

    @Bean
    @Profile("p0-model")
    ApplicationRunner modelProbe(MetricTool tool, Environment env) {
        return args -> {
            // Replay uses a separate local endpoint and never receives the provider credential.
            Integer replayPort = env.getProperty("P0_REPLAY_PORT", Integer.class);
            String endpoint = replayPort == null ? DEEPSEEK_ENDPOINT : "http://127.0.0.1:" + replayPort;
            String key = replayPort == null ? env.getRequiredProperty("DEEPSEEK_API_KEY") : "local-fixture";
            var result = new DeepSeekProbe(endpoint, key, tool, Duration.ofSeconds(30), JSON).run();
            System.out.println("P0_MODEL_RESULT=" + JSON.writeValueAsString(result));
            if (!"OK".equals(result.status())) {
                throw new IllegalStateException(result.status());
            }
        };
    }
}
