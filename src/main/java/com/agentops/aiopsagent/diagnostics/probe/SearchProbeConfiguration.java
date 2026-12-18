package com.agentops.aiopsagent.diagnostics.probe;

import com.agentops.aiopsagent.search.PublicWebClient;
import com.agentops.aiopsagent.search.SearchSession;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods = false)
@Profile({"p0-search", "p0-page"})
class SearchProbeConfiguration {
    @Bean
    @Profile("p0-search")
    ApplicationRunner searchProbe(Environment env) {
        return args -> {
            var session = new SearchSession(
                    () -> env.getProperty("SEARCH_ENABLED", Boolean.class, false),
                    () -> env.getProperty("TASK_SEARCH_ENABLED", Boolean.class, false),
                    env.getProperty("DEEPSEEK_API_KEY"),
                    Set.of("docs.spring.io", "spring.io"),
                    new PublicWebClient(Set.of("api.deepseek.com", "docs.spring.io", "spring.io"), Duration.ofSeconds(10)),
                    4, Instant.now().plusSeconds(60));
            var result = session.search("Spring Boot actuator metrics", "Spring Boot", null, 5);
            var page = result.success() && !result.data().isEmpty() ? session.read(result.data().getFirst().id()) : result;
            String report = JsonMapper.builder().build().writeValueAsString(Map.of("registeredTools", session.registeredTools(),
                    "search", result, "page", page, "requests", session.requests(),
                    "searchUnitPriceUsd", "0.00075", "billing", "VERIFY_WITH_PROVIDER"));
            String output = env.getProperty("SEARCH_REPORT");
            if (output != null) {
                Path path = Path.of(output).toAbsolutePath();
                Files.createDirectories(path.getParent());
                Files.writeString(path, report);
            }
            System.out.println("P0_SEARCH_RESULT=" + report);
        };
    }

    @Bean
    @Profile("p0-page")
    ApplicationRunner publicPageProbe() {
        return args -> {
            String url = "https://docs.spring.io/spring-ai/reference/api/embeddings/onnx.html";
            var response = new PublicWebClient(Set.of("docs.spring.io"), Duration.ofSeconds(10))
                    .request(java.net.URI.create(url), null, null);
            if (response.status() != 200 || !response.body().contains("Transformers")) {
                throw new IllegalStateException("Official page check failed");
            }
            String hash = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(response.body().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            System.out.println("P0_PAGE_RESULT=" + JsonMapper.builder().build().writeValueAsString(Map.of(
                    "url", url, "status", response.status(), "retrievedAt", Instant.now().toString(), "contentHash", hash)));
        };
    }
}
