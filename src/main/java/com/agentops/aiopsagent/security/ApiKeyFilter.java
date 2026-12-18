package com.agentops.aiopsagent.security;

import com.agentops.aiopsagent.api.ApiException;
import com.agentops.aiopsagent.api.JsonSupport;
import com.agentops.aiopsagent.tools.metrics.TaskMetricAccess;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.IOException;
import java.util.HashSet;
import java.util.Set;

@Component
@Profile("api")
public class ApiKeyFilter extends OncePerRequestFilter {
    private final JdbcTemplate jdbc;
    private final TaskMetricAccess metrics;

    public ApiKeyFilter(JdbcTemplate jdbc, Environment env, TransactionTemplate transactions,
                        TaskMetricAccess metrics) {
        this.metrics = metrics;
        this.jdbc = jdbc;
        String key = env.getRequiredProperty("agent.api.key");
        if (key.length() < 32 || key.length() > 512 || key.chars().anyMatch(c -> c < 33 || c > 126)) {
            throw new IllegalStateException("AGENT_API_KEY must contain 32-512 printable ASCII characters without spaces");
        }
        // A restart rotates only this locally managed admin key, preserving task ownership.
        transactions.executeWithoutResult(tx -> {
            jdbc.queryForObject("SELECT id FROM serial_slot WHERE id = 1 FOR UPDATE", Integer.class);
            jdbc.update("""
                    INSERT INTO api_client (id, key_sha256, projects_json, operations_json)
                    SELECT 'bootstrap', ?, '["*"]', '["*"]' WHERE NOT EXISTS
                    (SELECT 1 FROM api_client WHERE id = 'bootstrap')
                    """, JsonSupport.hash(key));
            jdbc.update("UPDATE api_client SET key_sha256 = ?, enabled = TRUE WHERE id = 'bootstrap'", JsonSupport.hash(key));
        });
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !(request.getServletPath().equals("/api") || request.getServletPath().startsWith("/api/"));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        var headers = request.getHeaders("X-API-Key");
        String key = headers.hasMoreElements() ? headers.nextElement() : null;
        if (key == null || key.length() > 512 || headers.hasMoreElements()) {
            reject(response, 401, "UNAUTHORIZED");
            return;
        }
        try {
            var clients = jdbc.query("""
                    SELECT id, projects_json, operations_json FROM api_client WHERE key_sha256 = ? AND enabled = TRUE
                    """, (rs, row) -> new ApiAccess(rs.getString(1), values(rs.getString(2)), values(rs.getString(3))),
                    JsonSupport.hash(key));
            if (clients.isEmpty()) {
                reject(response, 401, "UNAUTHORIZED");
                return;
            }
            var access = clients.getFirst();
            request.setAttribute(ApiAccess.class.getName(), access);
            if (request.getServletPath().equals("/api/mcp")) {
                if (request.getHeader("Origin") != null) { reject(response,403,"MCP_ORIGIN_DENIED"); return; }
                request.setAttribute("metricBinding",metrics.binding(access));
            }
        } catch (ApiException denied) {
            reject(response,denied.status(),denied.code());
            return;
        } catch (DataAccessException failure) {
            reject(response, 503, "DATABASE_UNAVAILABLE");
            return;
        }
        chain.doFilter(request, response);
    }

    private static Set<String> values(String json) {
        var values = new HashSet<String>();
        JsonSupport.tree(json).forEach(node -> values.add(node.asString()));
        return Set.copyOf(values);
    }

    private static void reject(HttpServletResponse response, int status, String code) throws IOException {
        org.slf4j.LoggerFactory.getLogger(ApiKeyFilter.class).info("API access refused: status={} reason={}", status, code);
        response.setStatus(status);
        response.setContentType("application/json");
        response.getWriter().write("{\"code\":\"" + code + "\"}");
    }
}
