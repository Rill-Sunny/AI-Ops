package com.agentops.aiopsagent.runner;

import com.agentops.aiopsagent.api.JsonSupport;
import com.agentops.aiopsagent.execution.CaseExecutor;
import com.agentops.aiopsagent.investigation.InvestigationEvidence.*;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;

/** Reads only the fixed revision and the immutable container IDs created for this attempt. */
final class TaskEvidenceReader implements Reader {
    private static final Set<String> TOOLS = Set.of("query_trace", "query_logs", "query_database", "query_middleware", "locate_source");
    private static final Pattern REQUEST_LOG = Pattern.compile("HTTP request method=(GET|POST) path=(/[^ ]+) status=([1-5][0-9]{2}) durationMs=([0-9]{1,12})");
    private static final String REQUEST_FILTER = "com.limitactivitysystem.observability.RequestLoggingFilter";
    private final JobManifest job;
    private final Path archive;
    private final BoundedProcess process;
    private final ReservationFixture fixture;
    private final String app, redis, rabbit;
    private final Map<Integer,List<Span>> spans = new HashMap<>();

    TaskEvidenceReader(JobManifest job, Path archive, BoundedProcess process, ReservationFixture fixture,
                       String app, String redis, String rabbit) {
        this.job = job;
        this.archive = archive;
        this.process = process;
        this.fixture = fixture;
        this.app = app;
        this.redis = redis;
        this.rabbit = rabbit;
    }

    record Span(String traceId, String spanId, String requestId, Instant started, Instant ended, long durationMicros,
                String method, String route, boolean credentialSupplied, int status, String code) {}
    record Item(Signal signal, Quality quality, Instant start, Instant end, Object measurement, String correlationId) {
        Item(Signal signal, Quality quality, Instant start, Instant end, Object measurement) {
            this(signal, quality, start, end, measurement, null);
        }
    }

    // CaseExecutor may launch several independent HTTP participants for the same case.
    synchronized void record(int index, String method, String path, boolean hasCredential, CaseExecutor.Reply reply, String wire) {
        String prefix = "AIOPS_HTTP_SPAN=";
        for (String line : wire.lines().filter(s -> s.startsWith(prefix)).toList()) {
            String[] fields = line.substring(prefix.length()).split(" ", -1);
            if (fields.length != 5 || !fields[0].matches("[a-f0-9]{32}") || !fields[1].matches("[a-f0-9]{16}")
                    || !(fields[2].equals("-") || fields[2].matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"))
                    || !fields[4].matches("[0-9]{1,9}")) continue;
            try {
                Instant start = Instant.parse(fields[3]);
                long micros = Long.parseLong(fields[4]);
                String code = reply.body().path("code").asString("");
                if (!Set.of("UNAUTHORIZED","RESERVATION_ALREADY_ACTIVE","RESERVATION_NOT_ACTIVE").contains(code)) code = "OTHER";
                String route = template(path);
                if (route == null || !Set.of("GET","POST").contains(method)) return;
                spans.computeIfAbsent(index, ignored -> new ArrayList<>()).add(new Span(fields[0], fields[1], fields[2],
                        start, start.plusNanos(micros * 1000), micros, method, route, hasCredential, reply.status(), code));
            } catch (java.time.DateTimeException ignored) { /* Bad telemetry cannot fail the business operation. */ }
            return;
        }
    }

    private static String template(String path) {
        if (Set.of("/users/me","/actuator/health","/auth/login","/auth/register").contains(path)) return path;
        if (path.matches("/sessions/[1-9][0-9]{0,17}/reservations")) return "/sessions/{sessionId}/reservations";
        if (path.matches("/reservations/[1-9][0-9]{0,17}/cancel")) return "/reservations/{id}/cancel";
        if (path.matches("/activities/[1-9][0-9]{0,17}")) return "/activities/{id}";
        return null;
    }

    @Override public List<Finding> read(String tool, int caseIndex, Duration remaining) {
        if (!TOOLS.contains(tool) || caseIndex < 0 || caseIndex >= job.snapshot().path("cases").size())
            throw new IllegalArgumentException("Unregistered evidence query");
        if (remaining.isNegative() || remaining.isZero()) throw new PreparationFailure("EVIDENCE_DEADLINE");
        long deadline = System.nanoTime() + Math.min(remaining.toNanos(), Duration.ofSeconds(10).toNanos());
        List<Span> calls;
        synchronized (this) { calls = List.copyOf(spans.getOrDefault(caseIndex, List.of())); }
        var items = new ArrayList<Item>();
        Instant start = Instant.now();
        try {
            switch (tool) {
                case "query_trace" -> calls.forEach(span -> recordTrace(items, span));
                case "query_logs" -> logs(calls, items, deadline);
                case "query_database" -> database(calls, items, deadline);
                case "query_middleware" -> middleware(items, deadline);
                case "locate_source" -> locate(calls, items, deadline);
                default -> throw new IllegalArgumentException("Unregistered evidence query");
            }
        } catch (PreparationFailure failure) {
            items.add(unavailable(start, "READ_UNAVAILABLE"));
        }
        if (items.isEmpty()) items.add(unavailable(start, "NO_MATCH_IN_CASE_WINDOW"));
        return archive(tool, caseIndex, items);
    }

    private static Signal traceSignal(Span span) {
        if (span.status() == 401) return Signal.TRACE_UNAUTHORIZED;
        if (span.status() == 403) return Signal.TRACE_FORBIDDEN;
        if (span.status() == 503) return Signal.TRACE_HTTP_503;
        if (span.status() == 409 && span.code().equals("RESERVATION_ALREADY_ACTIVE")) return Signal.TRACE_ALREADY_ACTIVE;
        if (span.status() == 409 && span.code().equals("RESERVATION_NOT_ACTIVE")) return Signal.TRACE_NOT_ACTIVE;
        return Signal.TRACE_HTTP_OTHER;
    }

    private static void recordTrace(List<Item> items, Span span) {
        var measurement = Map.of("instrumentation", "RUNNER_HTTP_CLIENT", "span", span);
        String requestId = span.requestId().equals("-") ? null : span.requestId();
        items.add(new Item(traceSignal(span), Quality.DIRECT, span.started(), span.ended(), measurement, requestId));
        if ((span.status() == 401 || span.status() == 403) && span.credentialSupplied() && span.route().equals("/users/me")) {
            items.add(new Item(Signal.TRACE_PROFILE_REJECTED, Quality.DIRECT, span.started(), span.ended(), measurement, requestId));
        }
        if (span.status() == 503 && span.route().equals("/actuator/health")) {
            items.add(new Item(Signal.TRACE_HEALTH_UNAVAILABLE, Quality.DIRECT, span.started(), span.ended(), measurement, requestId));
        }
    }

    private void logs(List<Span> calls, List<Item> items, long deadline) {
        if (calls.isEmpty()) return;
        var byRequest = new HashMap<String,Span>();
        for (Span span : calls) if (!span.requestId().equals("-")) byRequest.put(span.requestId(), span);
        if (byRequest.isEmpty()) return;
        Instant earliest = calls.stream().map(Span::started).min(Instant::compareTo).orElseThrow().minusSeconds(1);
        Instant latest = calls.stream().map(Span::ended).max(Instant::compareTo).orElseThrow().plusSeconds(1);
        String raw = process.require(List.of("docker","logs","--since",earliest.toString(),"--until",latest.toString(),
                "--tail","2000",app), Map.of(), left(deadline), "LOG_READ_UNAVAILABLE");
        for (String line : raw.lines().filter(s -> s.startsWith("{") && s.contains("HTTP request method=")).toList()) {
            try {
                JsonNode log = JsonSupport.tree(line);
                Span span = byRequest.get(log.path("requestId").asString(""));
                if (span != null) {
                    Item item = matchLog(span, log);
                    if (item != null) items.add(item);
                }
            } catch (tools.jackson.core.JacksonException ignored) { /* Nonmatching lines are never archived. */ }
        }
    }

    static Item matchLog(Span span, JsonNode log) {
        if (!span.requestId().equals(log.path("requestId").asString(""))
                || !REQUEST_FILTER.equals(log.path("logger_name").asString(log.path("logger").asString("")))) return null;
        var match = REQUEST_LOG.matcher(log.path("message").asString(""));
        if (!match.matches() || !match.group(1).equals(span.method()) || !span.route().equals(template(match.group(2)))
                || !match.group(3).equals(Integer.toString(span.status()))) return null;
        Signal signal = switch(span.status()) {
            case 401 -> Signal.LOG_HTTP_401; case 403 -> Signal.LOG_HTTP_403; case 409 -> Signal.LOG_HTTP_409;
            case 503 -> Signal.LOG_HTTP_503; default -> Signal.LOG_HTTP_OTHER;
        };
        return new Item(signal, Quality.DIRECT, span.started(), span.ended(), Map.of("logger",REQUEST_FILTER,
                "requestId",span.requestId(),"method",span.method(),"route",span.route(),
                "status",span.status(),"serverDurationMs",Long.parseLong(match.group(4))),span.requestId());
    }

    private void database(List<Span> calls, List<Item> items, long deadline) {
        Instant start = Instant.now();
        JsonNode user = fixture.read("initial-user-state", left(deadline).toMillis());
        String state = user.path("status").asString("");
        Signal signal = switch (state) {
            case "DISABLED" -> Signal.DB_USER_DISABLED; case "ACTIVE" -> Signal.DB_USER_ACTIVE; default -> Signal.DB_OTHER;
        };
        items.add(new Item(signal, Quality.DIRECT, start, Instant.now(), Map.of("template","initial-user-state",
                "status", signal == Signal.DB_OTHER ? "OTHER" : state)));
        if (calls.stream().noneMatch(span -> span.route().contains("reservations"))) return;
        start = Instant.now();
        JsonNode row = fixture.read("diagnostic-reservations", left(deadline).toMillis());
        int active = count(row.get("active")), cancelled = count(row.get("cancelled"));
        Signal reservation = active > 0 ? Signal.DB_RESERVATION_ACTIVE
                : cancelled > 0 ? Signal.DB_RESERVATION_INACTIVE : Signal.DB_OTHER;
        items.add(new Item(reservation, Quality.DIRECT, start, Instant.now(), Map.of("template","diagnostic-reservations",
                "scope","TASK_USER_AND_SESSION", "active",active,"cancelled",cancelled)));
    }

    private static int count(JsonNode value) {
        if (value == null || !value.isIntegralNumber() || !value.canConvertToInt() || value.asInt() < 0)
            throw new PreparationFailure("INVALID_DATABASE_MEASUREMENT");
        return value.asInt();
    }

    private void middleware(List<Item> items, long deadline) {
        Instant start = Instant.now();
        try {
            String running = process.require(List.of("docker","container","inspect","--format","{{.State.Running}}",redis),
                    Map.of(), left(deadline), "REDIS_STATE_UNAVAILABLE");
            if (running.equals("false")) {
                items.add(new Item(Signal.REDIS_UNAVAILABLE, Quality.DIRECT, start, Instant.now(),
                        Map.of("containerId",redis,"containerRunning",false)));
            } else if (running.equals("true") && process.require(List.of("docker","exec",redis,"redis-cli","--raw","PING"),
                    Map.of(), left(deadline), "REDIS_PING_UNAVAILABLE").equals("PONG")) {
                items.add(new Item(Signal.REDIS_REACHABLE, Quality.DIRECT, start, Instant.now(),
                        Map.of("containerId",redis,"containerRunning",true,"ping","PONG")));
            } else items.add(unavailable(start, "REDIS_QUERY_UNAVAILABLE"));
        } catch (PreparationFailure failure) { items.add(unavailable(start, "REDIS_QUERY_UNAVAILABLE")); }
        start = Instant.now();
        process.require(List.of("docker","exec",rabbit,"rabbitmq-diagnostics","-q","ping"), Map.of(), left(deadline), "RABBIT_PING_UNAVAILABLE");
        items.add(new Item(Signal.RABBIT_REACHABLE, Quality.DIRECT, start, Instant.now(),
                Map.of("containerId",rabbit,"template","rabbitmq-diagnostics-ping","exitCode",0)));
    }

    private record Anchor(Signal signal, String path, String text) {}
    private static final String JAVA = "src/main/java/com/limitactivitysystem/";
    private static final Anchor DISABLED = new Anchor(Signal.SOURCE_DISABLED_USER,JAVA+"security/AppUserJwtAuthenticationConverter.java",
            "if (user == null || !\"ACTIVE\".equals(user.getStatus())");
    private static final Anchor AUTH = new Anchor(Signal.SOURCE_AUTH_REQUIRED,JAVA+"security/JsonAuthenticationEntryPoint.java",
            "response.setStatus(HttpServletResponse.SC_UNAUTHORIZED)");
    private static final Anchor DUPLICATE = new Anchor(Signal.SOURCE_ALREADY_ACTIVE,JAVA+"reservation/service/FreeReservationService.java",
            "throw failure(RESERVATION_ALREADY_ACTIVE,");
    private static final Anchor CANCELLED = new Anchor(Signal.SOURCE_NOT_ACTIVE,JAVA+"reservation/service/FreeReservationService.java",
            "throw failure(RESERVATION_NOT_ACTIVE,");
    private static final Anchor REDIS = new Anchor(Signal.SOURCE_HEALTH_REDIS,"src/main/resources/application-docker.yml",
            "include: readinessState,db,redis,rabbit");

    private void locate(List<Span> calls, List<Item> items, long deadline) {
        var selected = new LinkedHashMap<Anchor,Set<String>>();
        for (Span span : calls) {
            switch (traceSignal(span)) {
                case TRACE_UNAUTHORIZED -> {
                    select(selected, AUTH, null);
                    if (span.credentialSupplied() && span.route().equals("/users/me")) select(selected, DISABLED, span.requestId());
                }
                case TRACE_ALREADY_ACTIVE -> select(selected, DUPLICATE, null);
                case TRACE_NOT_ACTIVE -> select(selected, CANCELLED, null);
                case TRACE_HTTP_503 -> { if (span.route().equals("/actuator/health")) select(selected, REDIS, span.requestId()); }
                default -> { }
            }
        }
        for (var selection : selected.entrySet()) {
            Anchor anchor = selection.getKey();
            Instant start = Instant.now();
            var raw = process.run(List.of("git","-C",job.repository(),"show","--no-ext-diff","--no-textconv",
                    job.sourceSha()+":"+anchor.path()),Map.of(),left(deadline));
            if (raw.exitCode() != 0) { items.add(unavailable(start,"SOURCE_OBJECT_UNAVAILABLE")); continue; }
            var lines = raw.output().lines().toList();
            int number = 0;
            for (int i=0; i<lines.size(); i++) if (lines.get(i).contains(anchor.text())) { number = i+1; break; }
            if (number == 0) { items.add(unavailable(start,"SOURCE_ANCHOR_MISSING")); continue; }
            var measurement = Map.of("revision",job.sourceSha(),"path",anchor.path(),"line",number,"matchedText",anchor.text());
            for (String requestId : selection.getValue()) {
                items.add(new Item(anchor.signal(), Quality.CONTEXT, start, Instant.now(), measurement, requestId));
            }
        }
    }

    private static void select(Map<Anchor,Set<String>> selected, Anchor anchor, String requestId) {
        selected.computeIfAbsent(anchor, ignored -> new LinkedHashSet<>()).add("-".equals(requestId) ? null : requestId);
    }

    private List<Finding> archive(String tool, int caseIndex, List<Item> items) {
        // Keep failed operations first in the bounded view. The complete business results remain in preparation.json.
        List<Item> bounded = items.stream().sorted(Comparator.comparing(item ->
                item.signal() == Signal.TRACE_HTTP_OTHER || item.signal() == Signal.LOG_HTTP_OTHER)).limit(32).toList();
        String file = "evidence/" + caseIndex + "-" + tool + "-" + UUID.randomUUID() + ".json";
        try {
            Path folder = Files.createDirectories(archive.resolve("evidence"));
            if (Files.isSymbolicLink(folder) || !folder.toRealPath().getParent().equals(archive.toRealPath()))
                throw new PreparationFailure("EVIDENCE_ARCHIVE_REJECTED");
            RunnerFiles.json(archive.resolve(file), Map.of("taskId",job.taskId(),"attemptId",job.attemptId(),"revision",job.sourceSha(),
                    "caseIndex",caseIndex,"tool",tool,"matchedCount",items.size(),"items",bounded));
        } catch (IOException e) { throw new PreparationFailure("EVIDENCE_ARCHIVE_FAILED"); }
        var findings = new ArrayList<Finding>();
        for (Item item : bounded) findings.add(new Finding(item.signal(),item.quality(),file+"#/items/"+findings.size(),
                item.start(),item.end(),item.correlationId()));
        return List.copyOf(findings);
    }

    private static Item unavailable(Instant start, String reason) {
        return new Item(Signal.SOURCE_UNAVAILABLE, Quality.UNAVAILABLE, start, Instant.now(), Map.of("reason",reason));
    }
    private static Duration left(long deadline) {
        long nanos = deadline - System.nanoTime();
        if (nanos < 1_000_000) throw new PreparationFailure("EVIDENCE_DEADLINE");
        return Duration.ofNanos(nanos);
    }
}
