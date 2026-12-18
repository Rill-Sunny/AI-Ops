package com.agentops.aiopsagent.runner;

import com.agentops.aiopsagent.api.JsonSupport;
import com.agentops.aiopsagent.investigation.InvestigationEvidence.SemanticSummary;
import com.agentops.aiopsagent.knowledge.KnowledgeIndex.*;
import com.agentops.aiopsagent.knowledge.LocalVectorIndex.Scope;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;

/** Corpus inputs come from exact registered locations; links in their contents are never followed. */
final class TaskKnowledgeCorpus {
    private record Section(Kind kind, String file, String start, String end) {}
    private static final String JAVA = "src/main/java/com/limitactivitysystem/";
    private static final List<Section> SECTIONS = List.of(
            new Section(Kind.SOURCE,JAVA+"security/AppUserJwtAuthenticationConverter.java","public AbstractAuthenticationToken convert",null),
            new Section(Kind.SOURCE,JAVA+"reservation/service/FreeReservationService.java","public ReservationResponse create","private Long lockActiveUser"),
            new Section(Kind.SOURCE,JAVA+"deployment/ContainerHealthController.java","@GetMapping",null),
            new Section(Kind.DESIGN,"docs/architecture.md","## 请求与可信身份","## 模块职责"),
            new Section(Kind.DESIGN,"docs/free-reservations.md","## 原子扣减与历史同事务","## 对账与冻结"),
            new Section(Kind.DESIGN,"docs/deployment.md","## 检查健康与访问地址","默认地址如下"));
    private static final List<String> ROUTES = List.of("/auth/register","/auth/login","/users/me","/sessions/{sessionId}/reservations",
            "/reservations/{id}/cancel","/activities/{id}","/actuator/health");
    private static final Pattern EXCLUDED = Pattern.compile(
            "(?i)blind.?test|ground.?truth|holdout|scoring|评分|盲测|注入控制|expectedOutcome|qa/reports/|"
            + "-----BEGIN [A-Z ]*PRIVATE KEY|eyJ[A-Za-z0-9_-]+\\.|sk-[a-zA-Z0-9_-]{12,}|"
            + "bearer\\s+[a-zA-Z0-9_.-]{16,}|(?:password|api.?key|secret|access.?token)[\\x22']?\\s*[:=]\\s*[\\x22']?[^\\s,}]{4,}|"
            + "[A-Z0-9._%+-]+@[A-Z0-9.-]+\\.[A-Z]{2,}");
    private static final int WIDTH = 320;

    static List<String> files() { return SECTIONS.stream().map(Section::file).distinct().toList(); }

    static Request load(JobManifest job, Map<String,String> pinnedFiles, int caseIndex) throws IOException {
        var snapshot = job.snapshot();
        var cases = snapshot.path("cases");
        if (!cases.isArray() || caseIndex < 0 || caseIndex >= cases.size()) throw new IllegalArgumentException("Invalid task case");
        var project = snapshot.path("projectVersion");
        var rules = snapshot.path("ruleVersion");
        String ruleDigest = rules.path("contentSha256").asString("");
        if (!job.projectId().equals(project.path("projectId").asString("")) || !job.projectId().equals(rules.path("projectId").asString(""))
                || !job.sourceSha().equals(project.path("sourceSha").asString("")) || !job.ruleVersion().equals(rules.path("version").asString(""))
                || !job.openapiSha256().equals(JsonSupport.hash(JsonSupport.canonical(project.path("openapi"))))
                || !ruleDigest.equals(JsonSupport.hash(JsonSupport.canonical(rules.path("rules")))))
            throw new IllegalArgumentException("Task knowledge version mismatch");
        var chunks = new ArrayList<Chunk>();
        if ("las".equals(job.projectId())) {
            for (Section section : SECTIONS) {
                String file = pinnedFiles.get(section.file());
                if (file == null) continue;
                var lines = file.lines().toList();
                int from = 0;
                while (from < lines.size() && !lines.get(from).strip().startsWith(section.start())) from++;
                int to = from;
                while (to < lines.size() && (section.end() == null || !lines.get(to).strip().startsWith(section.end()))) to++;
                if (from < to) add(chunks,section.kind(),section.file()+"@"+job.sourceSha(),lines.subList(from,to),from+1);
            }
        }
        JsonNode paths = project.path("openapi").path("paths");
        for (String route : ROUTES) {
            for (String method : List.of("get","post")) {
                JsonNode operation = paths.path(route).path(method);
                if (!operation.isObject()) continue;
                String title = operation.path("summary").asString("");
                String id = operation.path("operationId").asString("");
                var statuses = operation.path("responses").propertyNames().stream().filter(s -> s.matches("[1-5][0-9]{2}")).sorted().toList();
                add(chunks,Kind.API,"openapi@"+job.openapiSha256()+"#"+method+" "+route,
                        List.of(method.toUpperCase(Locale.ROOT)+" "+route+" "+id+" "+title+" HTTP "+String.join(", ",statuses)),1);
            }
        }
        var registeredIds = new HashSet<String>();
        for (JsonNode item : cases) item.path("definition").path("ruleRefs").forEach(ref -> registeredIds.add(ref.asString("")));
        for (JsonNode rule : rules.path("rules")) {
            String id = rule.path("id").asString("");
            String statement = rule.path("statement").asString("");
            if (registeredIds.contains(id) && id.matches("[A-Za-z0-9_-]{1,64}") && !EXCLUDED.matcher(statement).find())
                add(chunks,Kind.RULE,"confirmed-rule@"+ruleDigest+"#"+id,statement.lines().toList(),1);
        }
        try (var input = TaskKnowledgeCorpus.class.getResourceAsStream("/knowledge/reviewed-las-cases-v1.json")) {
            if (input == null) throw new IOException("Reviewed corpus unavailable");
            var history = JsonSupport.tree(new String(input.readAllBytes(),StandardCharsets.UTF_8));
            if (job.projectId().equals(history.path("project").asString()) && job.sourceSha().equals(history.path("revision").asString())
                    && job.ruleVersion().equals(history.path("ruleVersion").asString()) && ruleDigest.equals(history.path("ruleDigest").asString())
                    && "PROJECT_TUNING_ONLY".equals(history.path("share").asString()) && "REDACTED_EXCERPTS".equals(history.path("review").asString())) {
                for (JsonNode note : history.path("cases")) add(chunks,Kind.HISTORY,
                        "reviewed-las-cases-v1/"+history.path("source").asString()+"#"+note.path("id").asString(),
                        List.of(note.path("excerpt").asString()),1);
            }
        }
        var scope = new Scope(job.projectId(),job.sourceSha(),job.ruleVersion(),job.taskId(),job.attemptId());
        return new Request(scope,List.copyOf(chunks),query(cases.path(caseIndex).path("definition").path("steps")));
    }

    private static void add(List<Chunk> chunks, Kind kind, String source, List<String> lines, int firstLine) {
        var text = new StringBuilder();
        int start = firstLine, end = firstLine;
        boolean fence = false;
        for (int i=0; i<lines.size(); i++) {
            String line = lines.get(i).strip();
            if (line.startsWith("```")) { fence = !fence; continue; }
            if (fence || line.isBlank() || EXCLUDED.matcher(line).find()) continue;
            int number = firstLine+i;
            for (int offset=0; offset<line.length(); offset+=WIDTH) {
                String part = line.substring(offset,Math.min(line.length(),offset+WIDTH));
                if (!text.isEmpty() && text.length()+part.length()+1>WIDTH) {
                    emit(chunks,kind,source,start,end,text.toString());
                    text.setLength(0);
                }
                if (text.isEmpty()) start = number;
                else text.append('\n');
                text.append(part);
                end = number;
            }
        }
        if (!text.isEmpty()) emit(chunks,kind,source,start,end,text.toString());
    }

    private static void emit(List<Chunk> chunks, Kind kind, String source, int from, int to, String text) {
        String id = JsonSupport.hash(kind+"\n"+source+"\n"+from+"\n"+to+"\n"+text);
        chunks.add(new Chunk(id,kind,source,from,to,text,summary(text)));
    }

    static SemanticSummary summary(String text) {
        String s = text.toLowerCase(Locale.ROOT);
        if (s.contains("!\"active\".equals(user.getstatus())") || s.contains("确认账号为 `active`")
                || s.contains("authenticated profile belongs to the active user") || s.contains("reject a disabled account"))
            return SemanticSummary.PROFILE_REQUIRES_ACTIVE_USER;
        if (s.contains("最多一个有效预约") || s.contains("最多持有一项有效预约") || s.contains("one active reservation consumes one quota")
                || s.contains("an active reservation already exists for this session")) return SemanticSummary.ONE_ACTIVE_RESERVATION_PER_SESSION;
        if (s.contains("取消只返还一次") || s.contains("cancellation restores it exactly once")) return SemanticSummary.CANCELLATION_RESTORES_QUOTA;
        if (s.contains("健康检查包含 redis") || s.contains("公开健康检查包含应用就绪、mysql、redis")
                || s.contains("includes redis, database and rabbitmq health contributors")) return SemanticSummary.READINESS_INCLUDES_REDIS;
        if (s.contains("reservation") || s.contains("预约")) return SemanticSummary.RESERVATION_LIFECYCLE;
        if (s.contains("/users/me") || s.contains("用户") && s.contains("认证") || s.contains("account") || s.contains("jwt") || s.contains("个人资料"))
            return SemanticSummary.AUTHENTICATED_PROFILE;
        if (s.contains("readiness") || s.contains("health") || s.contains("健康检查")) return SemanticSummary.DEPENDENCY_HEALTH;
        if (s.contains("lock wait") || s.contains("锁等待")) return SemanticSummary.DATABASE_LOCK_WAITS;
        return SemanticSummary.DOCUMENT_MATCH;
    }

    private static String query(JsonNode steps) {
        var operations = new LinkedHashSet<String>();
        for (JsonNode outer : steps) {
            JsonNode step = outer.has("step") ? outer.path("step") : outer;
            String route = step.path("path").asString("");
            if (ROUTES.contains(route)) operations.add(route);
            String probe = step.path("probeId").asString("");
            if (Set.of("initial-user-state","reservation-balance").contains(probe)) operations.add(probe);
        }
        if (operations.stream().anyMatch(s -> s.contains("reservation"))) return "免费预约创建、重复预约和取消的名额约束 reservation active cancellation quota";
        if (operations.contains("/actuator/health")) return "应用就绪检查和 Redis 依赖故障 readiness health Redis dependency";
        if (operations.stream().anyMatch(s -> s.contains("user") || s.contains("auth"))) return "认证用户资料与启用账号状态 authenticated profile active user disabled account";
        return "已确认接口规则与运行调查 application API business rules";
    }
    private TaskKnowledgeCorpus() {}
}
