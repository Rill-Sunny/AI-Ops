package com.agentops.aiopsagent.report;

import tools.jackson.databind.JsonNode;
import java.util.Map;
import java.util.function.BiConsumer;

final class ReportRenderer {
    private static final Map<String,String> TITLES = Map.ofEntries(
            Map.entry("publication","发布状态"), Map.entry("validationIssues","完整性检查"), Map.entry("recordedSteps","已登记的步骤状态"),
            Map.entry("task","任务与输入版本"), Map.entry("results","执行结果"), Map.entry("coverage","用例覆盖"),
            Map.entry("apiCoverage","接口覆盖"), Map.entry("firstResults","首次结果与断言"), Map.entry("reproductions","独立复现"), Map.entry("evidence","证据与来源"),
            Map.entry("diagnosis","调查结论及正反证据"), Map.entry("stopReason","停止原因"),
            Map.entry("cost","费用"), Map.entry("timeline","事件时间线"), Map.entry("performanceComparison","性能对比"),
            Map.entry("limitations","限制与未解决问题"), Map.entry("recommendations","修复建议"), Map.entry("schemaVersion","报告版本"));

    static String render(JsonNode report, String format) {
        if (format.equals("json")) return report.toPrettyString();
        boolean html = format.equals("html");
        var out = new StringBuilder();
        out.append(html ? """
                <!doctype html><html lang="zh-CN"><head><meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1">
                <meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'">
                <title>任务测试报告</title><style>
                body{font:16px/1.55 system-ui,sans-serif;max-width:75rem;margin:2rem auto;padding:0 1rem;color:#18252a}
                table{width:100%;border-collapse:collapse}td,th{padding:.35rem .6rem;border-bottom:1px solid #cad4d7;text-align:left;overflow-wrap:anywhere}
                th{width:40%;font-weight:500}h2{margin-top:2rem}code{white-space:pre-wrap}
                </style></head><body><main><h1>任务测试报告</h1>
                """ : "# 任务测试报告\n");
        for (var entry : report.properties()) {
            String title = TITLES.getOrDefault(entry.getKey(), entry.getKey());
            if (html) out.append("<section><h2>").append(escape(title)).append("</h2><table>\n");
            else out.append("\n## ").append(title).append("\n\n");
            leaves("", entry.getValue(), (path,value) -> {
                String field = path.isEmpty() ? entry.getKey() : path;
                if (html) out.append("<tr><th scope=\"row\">").append(escape(field)).append("</th><td><code>")
                        .append(escape(value)).append("</code></td></tr>\n");
                else out.append("- ").append(inline(field)).append("　").append(inline(value)).append('\n');
            });
            if (html) out.append("</table></section>\n");
        }
        if (html) out.append("</main></body></html>\n");
        return out.toString();
    }

    private static void leaves(String path, JsonNode node, BiConsumer<String,String> row) {
        if (node.isObject() && !node.isEmpty()) {
            node.properties().forEach(e -> leaves(join(path,e.getKey()),e.getValue(),row));
        } else if (node.isArray() && !node.isEmpty()) {
            for (int i=0; i<node.size(); i++) leaves(join(path,Integer.toString(i)),node.get(i),row);
        } else row.accept(path, node.toString());
    }
    private static String join(String path,String field) { return path.isEmpty() ? field : path + " / " + field; }
    private static String escape(String text) {
        return text.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;").replace("\"","&quot;").replace("'","&#39;");
    }
    private static String inline(String value) {
        String fence = "`";
        while (value.contains(fence)) fence += "`";
        return fence + " " + value + " " + fence;
    }
}
