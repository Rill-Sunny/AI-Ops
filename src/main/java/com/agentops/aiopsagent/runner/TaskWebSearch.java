package com.agentops.aiopsagent.runner;

import com.agentops.aiopsagent.api.JsonSupport;
import com.agentops.aiopsagent.investigation.InvestigationEvidence.Finding;
import com.agentops.aiopsagent.investigation.InvestigationEvidence.Quality;
import com.agentops.aiopsagent.investigation.InvestigationEvidence.SemanticSummary;
import com.agentops.aiopsagent.investigation.InvestigationEvidence.SearchTopic;
import com.agentops.aiopsagent.investigation.InvestigationEvidence.Signal;
import com.agentops.aiopsagent.search.PublicWebClient;
import com.agentops.aiopsagent.search.SearchSession;
import org.springframework.core.env.Environment;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** One attempt owns its opaque search handles, bounded transport and citation files. */
final class TaskWebSearch {
    interface Budget {
        void reserveSearch(boolean replay, long micros);
        void settleSearch(long micros);
    }
    private static final Set<String> DOMAINS = Set.of("dev.mysql.com", "redis.io", "docs.spring.io");
    private static final Set<String> HOSTS = Set.of("api.deepseek.com", "dev.mysql.com", "redis.io", "docs.spring.io");
    private static final Pattern TAG = Pattern.compile(":(\\d+\\.\\d+)(?:[.@-]|$)");
    private static final Pattern MYSQL_DOC = Pattern.compile("^/doc/refman/(\\d+\\.\\d+)/.+");
    private static final Pattern REDIS_DOC = Pattern.compile("^/docs/(?:latest/)?(?:versions/)?(\\d+\\.\\d+)/.+");
    private record Topic(SearchTopic name, String component, String query, String expected, SemanticSummary summary) {}
    private record Owner(int caseIndex, Topic topic) {}
    private record Cached(String file, List<ObjectNode> references, List<Finding> findings) {}
    private final JobManifest job;
    private final Supplier<Path> archive;
    private final Environment env;
    private final Budget budget;
    private final List<Map<String,Object>> events = new ArrayList<>();
    private final Map<String,Owner> owners = new HashMap<>();
    private final Map<String,Cached> cache = new HashMap<>();
    private SearchSession session;
    private long deadlineNanos;
    private Instant sessionDeadline;
    private long searchCost;
    private long unconfirmed;

    TaskWebSearch(JobManifest job, Supplier<Path> archive, Environment env, Budget budget) {
        this.job = job;
        this.archive = archive;
        this.env = env;
        this.budget = budget;
    }

    private boolean appEnabled() { return env.getProperty("SEARCH_ENABLED", Boolean.class, false); }
    private boolean taskEnabled() { return job.snapshot().path("searchEnabled").asBoolean(false); }
    boolean enabled() { return appEnabled() && taskEnabled(); }

    Map<String,Object> report() {
        return Map.of("applicationEnabled", appEnabled(), "taskEnabled", taskEnabled(), "enabled", enabled(),
                "reason", !appEnabled() ? "APPLICATION_DISABLED" : taskEnabled() ? "ENABLED" : "TASK_DISABLED",
                "requests", session == null ? 0 : session.requests(), "searchCostMicros", searchCost,
                "unconfirmedCostMicros", unconfirmed, "events", List.copyOf(events));
    }

    private SearchSession session() {
        if (session != null) return session;
        int port = env.getProperty("SEARCH_REPLAY_PORT", Integer.class, 0);
        if (port < 0 || port > 65535) throw new IllegalArgumentException("Invalid search replay port");
        String key = port != 0 ? "local-fixture" : env.getProperty("DEEPSEEK_API_KEY");
        if (key != null && (key.length() > 4096 || !key.chars().allMatch(c -> c >= 33 && c <= 126)
                || key.equals("DEEPSEEK_API_KEY") || key.equals("${DEEPSEEK_API_KEY}"))) key = null;
        int max = Math.clamp(env.getProperty("SEARCH_MAX_REQUESTS", Integer.class, 4), 0, 4);
        long unitPrice = env.getProperty("SEARCH_UNIT_PRICE_MICROS", Long.class, 750L);
        if (unitPrice <= 0) throw new IllegalArgumentException("Invalid search unit price");
        sessionDeadline = Instant.now().plusSeconds(60);
        session = new SearchSession(this::appEnabled, this::taskEnabled, key, DOMAINS, (uri, body, credential) -> {
            long ms = Math.min(Duration.between(Instant.now(), sessionDeadline).toMillis(),
                    Duration.ofNanos(deadlineNanos - System.nanoTime()).toMillis());
            if (ms < 1) throw new IllegalStateException("DEADLINE");
            var timeout = Duration.ofMillis(Math.min(10_000, ms));
            var transport = port == 0 ? new PublicWebClient(HOSTS, timeout) : PublicWebClient.replay(HOSTS, timeout, port);
            var response = transport.request(uri, body, credential);
            if (body != null && response.status() == 200) {
                budget.settleSearch(unitPrice);
                unconfirmed -= unitPrice;
            }
            return response;
        }, max, sessionDeadline, () -> {
            budget.reserveSearch(port != 0, unitPrice);
            searchCost += unitPrice;
            unconfirmed += unitPrice;
        });
        return session;
    }

    List<Finding> read(String tool, int index, String resultId, Duration remaining) {
        return read(tool, index, resultId, null, remaining);
    }

    List<Finding> read(String tool, int index, String resultId, SearchTopic requested, Duration remaining) {
        Instant start = Instant.now();
        deadlineNanos = System.nanoTime() + remaining.toNanos();
        String file = "evidence/web-" + (events.size() + 1) + ".json";
        boolean search = tool.equals("search_web");
        var owner = owners.get(resultId);
        Topic topic = search ? topic(index, requested) : owner == null ? null : owner.topic();
        String cacheKey = index + "/" + (search ? topic.name() : resultId);
        String reason;
        var refs = new ArrayList<ObjectNode>();
        var findings = new ArrayList<Finding>();
        if (!enabled()) reason = "DISABLED";
        else if (remaining.isNegative() || remaining.isZero()) reason = "DEADLINE";
        else if (!search && (owner == null || owner.caseIndex() != index)) reason = "UNKNOWN_REFERENCE";
        else if (cache.containsKey(cacheKey)) {
            var cached = cache.get(cacheKey);
            record(tool, index, topic, cached.file, "OK", true, cached.references);
            return cached.findings;
        } else {
            String query = topic.query + (topic.expected == null ? "" : " " + topic.expected);
            var result = search ? session().search(query, topic.component, topic.expected, 5) : session().read(resultId);
            reason = result.success() ? (result.data().isEmpty() ? "NO_RESULTS" : "OK") : result.errorCode();
            for (var ref : result.data()) {
                String pointer = file + "#/references/" + refs.size();
                String actual = citedVersion(ref.finalUrl(), topic.component);
                String versionStatus = actual == null || topic.expected == null ? "UNKNOWN"
                        : actual.equals(topic.expected) ? "MATCH" : "MISMATCH";
                var data = (ObjectNode) JsonSupport.tree(ref);
                data.put("applicableVersion", actual);
                data.put("expectedVersion", topic.expected);
                data.put("versionStatus", versionStatus);
                refs.add(data);
                if (search) {
                    owners.put(ref.id(), new Owner(index, topic));
                    findings.add(Finding.searchHit(pointer, start, Instant.now(), ref.id(), SemanticSummary.DOCUMENT_MATCH));
                } else if (versionStatus.equals("MATCH") && relevant(ref.excerpt(), topic.component)) {
                    findings.add(Finding.knowledge(Signal.WEB_PAGE_VERIFIED, pointer, start, Instant.now(), topic.summary));
                } else {
                    Signal signal = versionStatus.equals("MISMATCH") ? Signal.WEB_VERSION_MISMATCH : Signal.WEB_UNVERIFIED_PAGE;
                    findings.add(new Finding(signal, Quality.UNAVAILABLE, pointer, start, Instant.now()));
                }
            }
        }
        if (findings.isEmpty()) {
            var signal = switch (reason) {
                case "REQUEST_LIMIT", "ACCOUNT_LIMIT", "TASK_COST_LIMIT" -> Signal.WEB_BUDGET_LIMIT;
                case "NO_RESULTS" -> Signal.WEB_NO_RESULTS;
                default -> Signal.WEB_UNAVAILABLE;
            };
            findings.add(new Finding(signal, Quality.UNAVAILABLE, file + "#/reason", start, Instant.now()));
        }
        record(tool, index, topic, file, reason, false, refs);
        if (reason.equals("OK")) cache.put(cacheKey, new Cached(file, List.copyOf(refs), List.copyOf(findings)));
        return List.copyOf(findings);
    }

    private void record(String tool, int index, Topic topic, String file, String reason, boolean cached, List<ObjectNode> refs) {
        var event = new LinkedHashMap<>(Map.<String,Object>of("taskId", job.taskId(), "attemptId", job.attemptId(), "tool", tool,
                "caseIndex", index, "sourceReference", file, "reason", reason, "cached", cached, "references", List.copyOf(refs)));
        if (topic != null) event.put("topic", topic.name());
        if (!cached) {
            try {
                Path root = archive.get().toRealPath();
                Path directory = root.resolve("evidence");
                Files.createDirectories(directory);
                if (!directory.toRealPath().equals(directory)) throw new IOException("Invalid evidence directory");
                Path path = root.resolve(file);
                // CREATE_NEW avoids following existing files or links, including a leftover partial write.
                Files.writeString(path, JsonSupport.canonical(JsonSupport.tree(event)), java.nio.file.StandardOpenOption.CREATE_NEW);
            } catch (IOException error) { throw new IllegalStateException("WEB_ARCHIVE_ERROR", error); }
        }
        events.add(event);
    }

    private Topic topic(int index, SearchTopic requested) {
        var subject = requested == null ? defaultTopic(index) : requested;
        return switch (subject) {
            case MYSQL_LOCK_WAITS -> new Topic(subject, "MySQL", "MySQL performance schema data lock waits",
                    job.recipe() == null ? null : tag(job.recipe().mysqlImage()), SemanticSummary.DATABASE_LOCK_WAITS);
            case REDIS_HEALTH -> new Topic(subject, "Redis", "Redis connection health readiness",
                    job.recipe() == null ? null : tag(job.recipe().redisImage()), SemanticSummary.DEPENDENCY_HEALTH);
            case SPRING_AUTHENTICATION -> new Topic(subject, "Spring Security", "Spring Security authenticated user profile",
                    null, SemanticSummary.AUTHENTICATED_PROFILE);
        };
    }

    private SearchTopic defaultTopic(int index) {
        var steps = job.snapshot().path("cases").path(index).path("definition").path("steps");
        boolean health = false;
        for (var outer : steps) {
            var step = outer.has("step") ? outer.path("step") : outer;
            String path = step.path("path").asString("");
            if (step.path("type").asString("").equals("readonlyProbe") || path.contains("/reservations")) return SearchTopic.MYSQL_LOCK_WAITS;
            if (path.equals("/actuator/health")) health = true;
        }
        return health ? SearchTopic.REDIS_HEALTH : SearchTopic.SPRING_AUTHENTICATION;
    }

    private static boolean relevant(String excerpt, String component) {
        String text = excerpt.toLowerCase(Locale.ROOT);
        return component.equals("MySQL") ? text.contains("lock") && text.contains("wait")
                : component.equals("Redis") && text.contains("redis") && (text.contains("connect") || text.contains("health"));
    }
    private static String tag(String image) {
        if (image == null) return null;
        var matcher = TAG.matcher(image);
        return matcher.find() ? matcher.group(1) : null;
    }
    private static String citedVersion(String url, String component) {
        if (url == null) return null;
        var uri = URI.create(url);
        Pattern format;
        if (component.equals("MySQL") && "dev.mysql.com".equals(uri.getHost())) format = MYSQL_DOC;
        else if (component.equals("Redis") && "redis.io".equals(uri.getHost())) format = REDIS_DOC;
        else return null;
        var matcher = format.matcher(uri.normalize().getPath());
        return matcher.matches() ? matcher.group(1) : null;
    }
}
