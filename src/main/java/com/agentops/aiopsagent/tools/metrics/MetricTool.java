package com.agentops.aiopsagent.tools.metrics;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

public final class MetricTool implements ToolCallback {
    private static final String METRIC = "jvm.memory.used";
    private static final Logger LOG = LoggerFactory.getLogger(MetricTool.class);
    private static final ToolDefinition DEFINITION = ToolDefinition.builder()
            .name("query_metrics").description("Read current JVM memory use in bytes for the bound LAS task.")
            .inputSchema("""
                    {"type":"object","properties":{"metric":{"type":"string","enum":["jvm.memory.used"]}},
                     "required":["metric"],"additionalProperties":false}
                    """).build();

    private final String task;
    private final JsonMapper json;
    public interface Source { JsonNode read() throws Exception; }
    private final Source source;

    public MetricTool(String task, JsonMapper json, Source source) {
        this.task = task;
        this.json = json;
        this.source = source;
    }

    public static ToolDefinition definition() { return DEFINITION; }

    public MetricTool(String task, int port, String password, JsonMapper json) {
        if (!task.matches("[a-zA-Z0-9-]{1,80}") || port < 1 || port > 65535 || password.isBlank()) {
            throw new IllegalArgumentException("Invalid metric source registration");
        }
        this.task = task;
        this.json = json;
        String basic = Base64.getEncoder().encodeToString(("prometheus:" + password).getBytes(StandardCharsets.UTF_8));
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/actuator/metrics/" + METRIC))
                .header("Authorization", "Basic " + basic).timeout(Duration.ofSeconds(5)).GET().build();
        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        source = () -> {
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) throw new IllegalStateException();
            return json.readTree(response.body());
        };
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return DEFINITION;
    }

    @Override
    public String call(String arguments) {
        return call(arguments, UUID.randomUUID().toString());
    }

    public String call(String arguments, String auditId) {
        try {
            JsonNode args = json.readTree(arguments);
            if (!args.isObject() || args.size() != 1 || !METRIC.equals(args.path("metric").asString(""))) {
                throw new IllegalArgumentException();
            }
        } catch (RuntimeException invalid) {
            LOG.warn("tool=query_metrics task={} audit={} result=INVALID_ARGUMENTS", task, auditId);
            throw new IllegalArgumentException("INVALID_ARGUMENTS");
        }
        try {
            JsonNode body = source.read();
            JsonNode value = body.at("/measurements/0/value");
            if (!METRIC.equals(body.path("name").asString("")) || !"bytes".equals(body.path("baseUnit").asString(""))
                    || !"VALUE".equals(body.at("/measurements/0/statistic").asString("")) || !value.isNumber()
                    || !Double.isFinite(value.asDouble()) || value.asDouble() < 0) {
                throw new IllegalStateException();
            }
            LOG.info("tool=query_metrics task={} audit={} result=OK", task, auditId);
            return json.writeValueAsString(Map.of("metric", METRIC, "unit", "bytes", "value", value,
                    "evidenceId", auditId, "observedAt", Instant.now().toString(), "taskId", task));
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            LOG.warn("tool=query_metrics task={} audit={} result=SOURCE_UNAVAILABLE", task, auditId);
            throw new IllegalStateException("SOURCE_UNAVAILABLE", failure);
        }
    }
}
