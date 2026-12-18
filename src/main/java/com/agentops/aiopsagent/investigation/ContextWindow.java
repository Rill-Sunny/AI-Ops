package com.agentops.aiopsagent.investigation;

import com.agentops.aiopsagent.api.JsonSupport;
import com.agentops.aiopsagent.investigation.InvestigationEvidence.Hypothesis;
import com.agentops.aiopsagent.investigation.InvestigationLoop.Audit;
import com.agentops.aiopsagent.investigation.InvestigationLoop.ContextAudit;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;

/** Builds a bounded view of the original audit rows. Local evidence and registered search handles stay intact. */
final class ContextWindow {
    record Prepared(JsonNode input, ContextAudit audit) {}
    private record Item(int row, String field, int index, JsonNode value, int priority) {}

    static int bytes(JsonNode input) { return input.toString().getBytes(StandardCharsets.UTF_8).length; }

    static Prepared prepare(Map<String,Object> base, List<Audit> history, List<Hypothesis> hypotheses, Predicate<JsonNode> fits) {
        JsonNode rows = JsonSupport.tree(history);
        Set<String> allIds = evidenceIds(rows);
        JsonNode full = assemble(base, rows, hypotheses, allIds);
        int before = bytes(full);
        if (fits.test(full)) {
            return new Prepared(full, new ContextAudit(before, before, false, List.of(), List.of(), List.copyOf(allIds), 0));
        }
        var boundedBase = new LinkedHashMap<>(base);
        boundedBase.put("contextTrimmed", 1);
        boundedBase.put("totalHistorySteps", history.size());
        boundedBase.put("totalEvidenceIds", allIds.size());
        JsonNode emptyRows = JsonSupport.tree(List.of());
        JsonNode current = assemble(boundedBase, emptyRows, List.of(), Set.of());
        var selected = new ArrayList<Item>();
        var keptHypotheses = new ArrayList<Hypothesis>();
        if (fits.test(current)) {
            var candidates = items(rows, hypotheses);
            int rejected = 0;
            for (Item item : candidates) {
                if (item.row() < 0) keptHypotheses.add(hypotheses.get(item.index()));
                else selected.add(item);
                JsonNode keptRows = rows(rows, selected);
                JsonNode next = assemble(boundedBase, keptRows, keptHypotheses, evidenceIds(keptRows));
                if (fits.test(next)) {
                    current = next;
                } else {
                    if (item.row() < 0) keptHypotheses.removeLast();
                    else selected.removeLast();
                    // Once the envelope is full, avoid retrying thousands of lower-priority records.
                    if (++rejected >= 64) break;
                }
            }
        } else {
            current = null;
        }
        var kept = current == null ? emptyRows : current.path("history");
        Set<String> visible = evidenceIds(kept);
        var selectedRows = new TreeMap<Integer,JsonNode>();
        for (JsonNode row : kept) selectedRows.put(row.path("step").intValue(), row);
        var removed = new ArrayList<Integer>();
        var partial = new ArrayList<Integer>();
        for (JsonNode row : rows) {
            int step = row.path("step").intValue();
            if (!selectedRows.containsKey(step)) removed.add(step);
            else if (!selectedRows.get(step).equals(row)) partial.add(step);
        }
        var audit = new ContextAudit(before, current == null ? 0 : bytes(current), true, List.copyOf(removed),
                List.copyOf(partial), List.copyOf(visible), allIds.size() - visible.size());
        return new Prepared(current, audit);
    }

    private static List<Item> items(JsonNode rows, List<Hypothesis> hypotheses) {
        var opposing = new HashSet<String>();
        var supporting = new HashSet<String>();
        var items = new ArrayList<Item>();
        for (int i = 0; i < hypotheses.size(); i++) {
            Hypothesis h = hypotheses.get(i);
            opposing.addAll(h.opposes());
            supporting.addAll(h.supports());
            items.add(new Item(-1, null, i, null, h.status() == InvestigationEvidence.Status.CONFIRMED ? 4 : i == 0 ? 0 : 2));
        }
        var priorityGroups = new HashSet<String>();
        for (int row = rows.size() - 1; row >= 0; row--) {
            JsonNode observation = rows.get(row).path("observation");
            String field = observation.has("evidence") ? "evidence" : observation.has("cases") ? "cases"
                    : observation.has("steps") ? "steps" : null;
            boolean latest = row == rows.size() - 1;
            if (field == null || observation.path(field).isEmpty()) {
                items.add(new Item(row, null, 0, observation, latest ? 0 : 5));
                continue;
            }
            int index = 0;
            for (JsonNode item : observation.get(field)) {
                String id = item.path("evidenceId").asString("");
                String outcome = item.path("outcome").asString("");
                int priority = 5;
                if (opposing.contains(id)) priority = priorityGroups.add("counter") ? 0 : 1;
                else if (Set.of("FAIL", "ERROR", "TIMEOUT", "INCONCLUSIVE").contains(outcome))
                    priority = priorityGroups.add(field) ? 0 : 2;
                else if (latest && index == 0) priority = 0;
                else if (supporting.contains(id)) priority = 2;
                else if (latest || "RUNTIME".equals(item.path("sourceCategory").asString(""))) priority = 3;
                else if (!id.isEmpty()) priority = 4;
                items.add(new Item(row, field, index++, item, priority));
            }
        }
        items.sort(Comparator.comparingInt(Item::priority).thenComparing(Comparator.comparingInt(Item::row).reversed()));
        return items;
    }

    private static JsonNode rows(JsonNode original, List<Item> selected) {
        var grouped = new TreeMap<Integer,List<Item>>();
        for (Item item : selected) grouped.computeIfAbsent(item.row(), ignored -> new ArrayList<>()).add(item);
        var result = new ArrayList<JsonNode>();
        for (var group : grouped.entrySet()) {
            ObjectNode row = ((ObjectNode) original.get(group.getKey())).deepCopy();
            List<Item> items = group.getValue();
            String field = items.getFirst().field();
            if (field != null) {
                items.sort(Comparator.comparingInt(Item::index));
                row.set("observation", JsonSupport.tree(Map.of(field, items.stream().map(Item::value).toList())));
            }
            result.add(row);
        }
        return JsonSupport.tree(result);
    }

    private static Set<String> evidenceIds(JsonNode rows) {
        var ids = new LinkedHashSet<String>();
        for (JsonNode row : rows) for (JsonNode item : row.path("observation").path("evidence")) {
            ids.add(item.get("evidenceId").asString());
        }
        return ids;
    }

    private static JsonNode assemble(Map<String,Object> base, JsonNode rows, List<Hypothesis> hypotheses, Set<String> visible) {
        var context = new LinkedHashMap<>(base);
        context.put("history", rows);
        if (!hypotheses.isEmpty()) {
            var summaries = new ArrayList<Map<String,Object>>();
            for (Hypothesis h : hypotheses) {
                List<?> supports = references(h.supports(), visible), opposes = references(h.opposes(), visible);
                var summary = new LinkedHashMap<String,Object>();
                summary.put("kind", h.kind());
                summary.put("caseIndex", h.caseIndex());
                if (!supports.isEmpty()) summary.put("supports", supports);
                if (!opposes.isEmpty()) summary.put("opposes", opposes);
                int missing = h.supports().size() + h.opposes().size() - supports.size() - opposes.size();
                if (missing == 0) summary.put("status", h.status());
                else summary.put("omittedReferences", missing);
                summaries.add(summary);
            }
            context.put("hypotheses", summaries);
        }
        return JsonSupport.tree(context);
    }

    private static List<Map<String,String>> references(List<String> references, Set<String> visible) {
        return references.stream().filter(visible::contains).map(id -> Map.of("evidenceId", id)).toList();
    }
}
