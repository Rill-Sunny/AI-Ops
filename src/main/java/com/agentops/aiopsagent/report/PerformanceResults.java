package com.agentops.aiopsagent.report;

import com.agentops.aiopsagent.api.ApiException;
import com.agentops.aiopsagent.api.JsonSupport;
import com.agentops.aiopsagent.security.ApiAccess;
import com.agentops.aiopsagent.task.TaskService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Service
@Profile("api")
public class PerformanceResults {
    public record Attachment(String runId, String profile, String sha256) {}
    private record Saved(String digest,String json) {}
    private static final Set<String> PROFILES = Set.of("pr","full","all");
    private static final Set<String> VERDICTS = Set.of("PASS","FAIL","INCONCLUSIVE");
    private static final List<String> METRICS = List.of("p50","p95","p99","throughput");
    private final JdbcTemplate jdbc;
    private final TaskService tasks;
    private final Path root;

    public PerformanceResults(JdbcTemplate jdbc, TaskService tasks,
                              @Value("${agent.performance.root:verification/p4}") String root) {
        this.jdbc = jdbc;
        this.tasks = tasks;
        this.root = Path.of(root).toAbsolutePath().normalize();
    }

    @Transactional
    public JsonNode attach(String taskId, Attachment input, ApiAccess access) {
        var task = tasks.get(taskId,access,"task:execute");
        if (input==null || input.runId()==null || !input.runId().matches("day17-[A-Za-z0-9]{1,48}")
                || input.profile()==null || !PROFILES.contains(input.profile()) || input.sha256()==null
                || !input.sha256().matches("[0-9a-f]{64}")) throw ApiException.invalid("Invalid performance report reference");
        var live = jdbc.queryForList("SELECT retention_state FROM test_task WHERE id=? FOR UPDATE",String.class,taskId);
        if (!live.equals(List.of("LIVE"))) throw ApiException.missing("Task");
        var prior=jdbc.query("""
                SELECT report_sha256,report_json FROM task_performance_comparison
                WHERE task_id=? AND profile=? FOR UPDATE
                """,(rs,n)->new Saved(rs.getString(1),rs.getString(2)),taskId,input.profile());
        if (!prior.isEmpty() && prior.getFirst().digest().equals(input.sha256())) {
            var receipt=JsonSupport.tree(prior.getFirst().json());
            if (!input.runId().equals(receipt.path("runId").asString(""))) throw invalid();
            return receipt;
        }
        var summary=summary(load(input),input,task.projectId(),task.snapshot().path("projectVersion").path("sourceSha").asString(""));
        if (!prior.isEmpty())
            throw new ApiException(409,"PERFORMANCE_ALREADY_ATTACHED","This task profile already has a different measurement");
        jdbc.update("INSERT INTO task_performance_comparison(task_id,profile,report_sha256,report_json) VALUES(?,?,?,?)",
                taskId,input.profile(),input.sha256(),JsonSupport.canonical(summary));
        // MySQL normalizes JSON numbers. Return the same representation as a replay or report read.
        var stored=jdbc.queryForObject("SELECT report_json FROM task_performance_comparison WHERE task_id=? AND profile=?",
                String.class,taskId,input.profile());
        return JsonSupport.tree(stored);
    }

    private JsonNode load(Attachment input) {
        try {
            var realRoot = root.toRealPath();
            var expected = realRoot.resolve(input.runId()).resolve("comparison-"+input.profile()+".json");
            if (!expected.equals(expected.toRealPath()) || !Files.isRegularFile(expected))
                throw ApiException.invalid("Invalid local performance report");
            try (var stream=Files.newInputStream(expected)) {
                byte[] bytes=stream.readNBytes(512_001);
                if (bytes.length>512_000) throw ApiException.invalid("Performance report is too large");
                String json=new String(bytes,StandardCharsets.UTF_8);
                if (!JsonSupport.hash(json).equals(input.sha256()))
                    throw new ApiException(409,"PERFORMANCE_DIGEST_MISMATCH","Performance report changed");
                var parsed=JsonSupport.tree(json);
                if (parsed==null || !parsed.isObject()) throw invalid();
                return parsed;
            }
        } catch (tools.jackson.core.JacksonException malformed) { throw invalid(); }
        catch (IOException e) { throw ApiException.missing("Local performance report"); }
    }

    static ObjectNode summary(JsonNode report, Attachment ref, String project, String revision) {
        if (!project.equals(report.path("projectId").asString("")) || !revision.matches("[0-9a-f]{40}")
                || !revision.equals(report.path("candidateSha").asString("")))
            throw new ApiException(409,"PERFORMANCE_VERSION_MISMATCH","Performance result belongs to a different project or source version");
        String verdict=report.path("verdict").asString("");
        if (report.path("version").asInt()!=1 || !ref.runId().equals(report.path("runId").asString(""))
                || !ref.profile().equals(report.path("profile").asString("")) || !VERDICTS.contains(verdict)
                || !report.path("baselineId").asString("").matches("[A-Za-z0-9_-]{1,80}")
                || !report.path("workloadId").asString("").matches("[A-Za-z0-9_-]{1,80}")) throw invalid();
        var summary=TaskReport.object().put("reportSha256",ref.sha256());
        for (String field:List.of("runId","projectId","workloadId","profile","baselineId","candidateSha","verdict"))
            summary.set(field,report.get(field));
        if (report.has("baselineSha")) {
            if (!report.path("baselineSha").asString("").matches("[0-9a-f]{40}")
                    || !report.path("baselineDigest").asString("").matches("[0-9a-f]{64}")
                    || !report.path("thresholdsDigest").asString("").matches("[0-9a-f]{64}")) throw invalid();
            for (String field:List.of("baselineSha","baselineDigest","thresholdsDigest")) summary.set(field,report.get(field));
        } else if (!verdict.equals("INCONCLUSIVE")) throw invalid();

        summary.set("reasons",reasons(report.path("reasons")));
        var levels=summary.putObject("levels");
        var expected=new HashSet<String>();
        if (!ref.profile().equals("full")) expected.addAll(List.of("pr-10","pr-20"));
        if (!ref.profile().equals("pr")) expected.addAll(List.of("full-10","full-50","full-100"));
        Set<String> results=new HashSet<>();
        if (!report.path("levels").isObject()) throw invalid();
        for (var entry:report.path("levels").properties()) {
            if (!expected.remove(entry.getKey())) throw invalid();
            var row=entry.getValue();
            String outcome=row.path("verdict").asString("");
            if (!VERDICTS.contains(outcome)) throw invalid();
            results.add(outcome);
            var out=levels.putObject(entry.getKey());
            out.put("verdict",outcome);
            out.set("reasons",reasons(row.path("reasons")));
            if (!row.path("changePercent").isObject()) throw invalid();
            boolean comparable=!row.path("changePercent").isEmpty();
            if (outcome.equals("PASS") != out.path("reasons").isEmpty()
                    || outcome.equals("PASS") && !comparable || outcome.equals("INCONCLUSIVE") && comparable) throw invalid();
            var absolute=out.putObject("candidate");
            var relative=out.putObject("changePercent");
            var reference=out.putObject("reference");
            for (String name:METRICS) {
                absolute.put(name,number(row.path("candidate"),name,false));
                if (comparable) relative.put(name,number(row.path("changePercent"),name,true));
                var origin=row.path("reference").path(name);
                if (origin.isObject()) {
                    var cell=reference.putObject(name);
                    cell.put("reference",number(origin,"reference",false));
                    cell.put("thresholdPercent",number(origin,"thresholdPercent",false));
                    cell.put("spreadPercent",number(origin,"spreadPercent",false));
                } else if (comparable) throw invalid();
            }
            var operations=out.putObject("perOperation");
            for (String side:List.of("reference","candidate")) {
                var source=row.path("perOperation").path(side);
                if (source.isMissingNode()) continue;
                var measurements=operations.putObject(side);
                for (String op:List.of("own","anonymous")) {
                    var timings=measurements.putObject(op);
                    for (String metric:List.of("p50","p95","p99"))
                        timings.put(metric,number(source.path(op),metric,false));
                }
            }
            var counts=out.putObject("counts");
            for (String name:List.of("success","expectedReject","businessMismatch","technicalError")) {
                var count=row.path("counts").path(name);
                if (!count.isIntegralNumber() || count.asLong()<0) throw invalid();
                counts.put(name,count.asLong());
            }
        }
        String aggregate=results.contains("FAIL") ? "FAIL" : !expected.isEmpty() || results.contains("INCONCLUSIVE") ? "INCONCLUSIVE" : "PASS";
        if (!verdict.equals(aggregate) || (verdict.equals("PASS") != summary.path("reasons").isEmpty())) throw invalid();
        return summary;
    }

    private static JsonNode reasons(JsonNode values) {
        if (!values.isArray() || values.size()>32) throw invalid();
        for (var code:values) if (!code.isString() || !code.asString().matches("[A-Z0-9_]{1,64}")) throw invalid();
        return values;
    }
    private static double number(JsonNode obj,String field,boolean signed) {
        var value=obj.path(field);
        if (!value.isNumber() || !Double.isFinite(value.asDouble()) || !signed && value.asDouble()<0) throw invalid();
        return value.asDouble();
    }
    private static ApiException invalid() { return ApiException.invalid("Invalid performance comparison"); }
}
