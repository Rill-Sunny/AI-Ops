package com.agentops.aiopsagent.model.deepseek;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.springframework.ai.deepseek.api.DeepSeekApi;
import org.springframework.ai.deepseek.api.DeepSeekApi.*;
import org.springframework.ai.deepseek.api.DeepSeekApi.ChatCompletionMessage.Role;
import org.springframework.ai.deepseek.api.ResponseFormat;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.DefaultResponseErrorHandler;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

public final class DeepSeekProbe {
    static final String MODEL = "deepseek-v4-pro";
    private final DeepSeekApi api;
    private final ToolCallback tool;
    private final JsonMapper json;
    private final List<Map<String, Integer>> usage = new ArrayList<>();
    private int attempts;

    public DeepSeekProbe(String endpoint, String key, ToolCallback tool, Duration timeout, JsonMapper json) {
        this.tool = tool;
        this.json = json;
        var client = java.net.http.HttpClient.newBuilder().connectTimeout(timeout).build();
        var http = new JdkClientHttpRequestFactory(client);
        http.setReadTimeout(timeout);
        api = DeepSeekApi.builder().baseUrl(endpoint).apiKey(key)
                .restClientBuilder(RestClient.builder().requestFactory(http).bufferContent((uri, method) -> true))
                .responseErrorHandler(new DefaultResponseErrorHandler()).build();
    }

    public record Result(String status, int attempts, List<Map<String, Integer>> usage, JsonNode observation, JsonNode answer) {}

    public Result run() {
        try {
            var messages = new ArrayList<ChatCompletionMessage>();
            messages.add(new ChatCompletionMessage("""
                    Call query_metrics exactly once for jvm.memory.used. After receiving the tool observation,
                    return only a JSON object copying exactly evidenceId, metric, unit and numeric value from it.
                    """, Role.USER));
            var definition = tool.getToolDefinition();
            var function = new FunctionTool.Function(definition.description(), definition.name(), definition.inputSchema());
            var first = complete(request(messages).tools(List.of(new FunctionTool(function))).build(),
                    ChatCompletionFinishReason.TOOL_CALLS);
            var calls = first.toolCalls();
            if (calls == null || calls.size() != 1) {
                throw new ProbeFailure("INVALID_TOOL_CALL");
            }
            var call = calls.getFirst();
            if (call.id() == null || call.id().isBlank() || !"function".equals(call.type()) || call.function() == null
                    || !definition.name().equals(call.function().name())) {
                throw new ProbeFailure("INVALID_TOOL_CALL");
            }
            String data;
            try {
                data = tool.call(call.function().arguments());
            } catch (IllegalArgumentException invalid) {
                throw new ProbeFailure("INVALID_ARGUMENTS");
            } catch (IllegalStateException failure) {
                throw new ProbeFailure("SOURCE_UNAVAILABLE");
            }
            messages.add(first);
            messages.add(new ChatCompletionMessage(data, Role.TOOL, null, call.id(), null));
            var format = ResponseFormat.builder().type(ResponseFormat.Type.JSON_OBJECT).build();
            var reply = complete(request(messages).responseFormat(format).build(), ChatCompletionFinishReason.STOP);
            JsonNode answer = json.readTree(reply.content());
            JsonNode observation = json.readTree(data);
            if (!answer.isObject() || answer.size() != 4 || !answer.path("value").isNumber()
                    || answer.path("value").decimalValue().compareTo(observation.path("value").decimalValue()) != 0
                    || !List.of("metric", "unit", "evidenceId").stream().allMatch(k -> observation.path(k).equals(answer.path(k)))) {
                throw new ProbeFailure("EVIDENCE_MISMATCH");
            }
            return new Result("OK", attempts, List.copyOf(usage), observation, answer);
        } catch (ProbeFailure failure) {
            return failed(failure.getMessage());
        } catch (RestClientResponseException response) {
            return failed(response.getStatusCode().value() == 429 ? "RATE_LIMITED" : "PROVIDER_HTTP_" + response.getStatusCode().value());
        } catch (org.springframework.web.client.RestClientException failure) {
            if (failure.contains(java.net.http.HttpTimeoutException.class) || failure.contains(java.net.SocketTimeoutException.class)) {
                return failed("TIMEOUT");
            }
            return failed(failure instanceof ResourceAccessException ? "TRANSPORT_ERROR" : "INVALID_JSON");
        } catch (tools.jackson.core.JacksonException invalid) {
            return failed("INVALID_JSON");
        }
    }

    private Result failed(String reason) {
        return new Result(reason, attempts, List.copyOf(usage), null, null);
    }

    private ChatCompletionRequest.Builder request(List<ChatCompletionMessage> messages) {
        return ChatCompletionRequest.builder().model(MODEL).messages(List.copyOf(messages)).stream(false)
                .maxTokens(384).thinking(ChatCompletionRequest.Thinking.DISABLED);
    }

    private ChatCompletionMessage complete(ChatCompletionRequest request, ChatCompletionFinishReason expected) {
        attempts++;
        var body = api.chatCompletionEntity(request).getBody();
        if (body == null || body.choices() == null || body.choices().size() != 1 || body.choices().getFirst() == null) {
            throw new ProbeFailure("INVALID_RESPONSE");
        }
        if (body.usage() != null && body.usage().promptTokens() != null && body.usage().completionTokens() != null) {
            usage.add(Map.of("promptTokens", body.usage().promptTokens(), "completionTokens", body.usage().completionTokens()));
        }
        var choice = body.choices().getFirst();
        if (choice.finishReason() == ChatCompletionFinishReason.LENGTH) {
            throw new ProbeFailure("TRUNCATED");
        }
        if (choice.finishReason() != expected || choice.message() == null || choice.message().role() != Role.ASSISTANT
                || (expected == ChatCompletionFinishReason.STOP && (choice.message().content() == null
                    || choice.message().content().isBlank() || (choice.message().toolCalls() != null && !choice.message().toolCalls().isEmpty())))) {
            throw new ProbeFailure("INVALID_RESPONSE");
        }
        return choice.message();
    }

    private static final class ProbeFailure extends RuntimeException {
        ProbeFailure(String code) { super(code); }
    }
}
