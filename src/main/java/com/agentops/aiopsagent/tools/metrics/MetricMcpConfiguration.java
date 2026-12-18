package com.agentops.aiopsagent.tools.metrics;


import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.McpStatelessServerFeatures;
import java.util.List;
import java.util.Map;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.mcp.McpToolUtils;
import org.springframework.ai.mcp.customizer.McpStatelessSyncServerCustomizer;
import org.springframework.ai.mcp.server.webmvc.transport.WebMvcStatelessServerTransport;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods=false)
@Profile("api")
class MetricMcpConfiguration {
    @Bean
    WebMvcStatelessServerTransport metricTransport(@Qualifier("mcpServerJsonMapper") JsonMapper json) {
        return WebMvcStatelessServerTransport.builder().jsonMapper(new JacksonMcpJsonMapper(json))
                .messageEndpoint("/api/mcp")
                .contextExtractor(request -> McpTransportContext.create(Map.of("metricBinding",
                        request.attribute("metricBinding").orElseThrow()))).build();
    }

    // MetricTool enforces the published schema before any source read. Dispatch invalid
    // arguments to it as well so the task audit records denials alongside successful calls.
    @Bean
    McpStatelessSyncServerCustomizer metricInputValidation() {
        return builder -> builder.validateToolInputs(false);
    }

    @Bean
    List<McpStatelessServerFeatures.SyncToolSpecification> taskMetricTools(TaskMetricAccess metrics) {
        var callback = new ToolCallback() {
            public ToolDefinition getToolDefinition() { return MetricTool.definition(); }
            public String call(String arguments) { throw new IllegalStateException("MCP_SCOPE_REQUIRED"); }
            public String call(String arguments, ToolContext context) {
                var transport = (McpTransportContext) context.getContext().get(McpToolUtils.TOOL_CONTEXT_MCP_EXCHANGE_KEY);
                return metrics.call((TaskMetricAccess.Binding) transport.get("metricBinding"),arguments);
            }
        };
        return List.of(McpToolUtils.toStatelessSyncToolSpecification(callback, null));
    }
}
