package com.agentops.aiopsagent.execution;

import com.agentops.aiopsagent.api.JsonSupport;
import tools.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Request shapes for the operator's two-seat paid fixture. IDs always come from this attempt. */
public final class TicketCase {
    private TicketCase() {}

    public static boolean needsFixture(JsonNode step) {
        return !step.path("basicCheck").asBoolean(false) && (step.path("path").asString("").startsWith("/ticket-")
                || step.path("probeId").asString("").equals("ticket-stock"));
    }

    static boolean validBody(String path, JsonNode body, Set<String> bindings) {
        if (!body.isObject() || !body.path("requestId").asString("").matches("[a-zA-Z0-9_-]{1,48}")) return false;
        if (path.equals("/ticket-orders")) {
            var item = body.path("items").path(0);
            return body.size() == 3 && body.path("sessionId").asString("").equals("{paidSessionId}")
                    && body.path("items").isArray() && body.path("items").size() == 1 && item.size() == 4
                    && item.path("zoneId").asString("").equals("{paidZoneId}")
                    && item.path("allocationMode").asString("").equals("AUTO_ASSIGN")
                    && item.path("quantity").isIntegralNumber() && Set.of(1L,2L).contains(item.path("quantity").asLong())
                    && item.path("acceptNonAdjacent").isBoolean() && item.path("acceptNonAdjacent").asBoolean();
        }
        var tickets = body.path("ticketIds");
        return path.equals("/ticket-refunds") && body.size() == 4 && bindings.containsAll(List.of("orderId","ticketId"))
                && body.path("orderId").asString("").equals("{orderId}") && tickets.isArray() && tickets.size() == 1
                && tickets.path(0).asString("").equals("{ticketId}") && body.path("reason").asString("").equals("DAY16");
    }

    static JsonNode bind(String path, JsonNode body, Map<String,JsonNode> vars) {
        String key = body.get("requestId").asString();
        if (path.equals("/ticket-orders")) return JsonSupport.tree(Map.of("requestId",key,"sessionId",id(vars,"paidSessionId"),
                "items",List.of(Map.of("zoneId",id(vars,"paidZoneId"),"allocationMode","AUTO_ASSIGN",
                "quantity",body.path("items").path(0).path("quantity").asInt(),"acceptNonAdjacent",true))));
        return JsonSupport.tree(Map.of("requestId",key,"orderId",id(vars,"orderId"),
                "ticketIds",List.of(id(vars,"ticketId")),"reason","DAY16"));
    }

    private static long id(Map<String,JsonNode> vars, String name) {
        var value = vars.get(name);
        if (value == null || !value.isIntegralNumber() || value.asLong() <= 0) throw new IllegalArgumentException("Invalid fixture ID");
        return value.asLong();
    }
}
