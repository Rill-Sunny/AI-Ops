package com.agentops.aiopsagent.execution;

import com.agentops.aiopsagent.api.JsonSupport;
import tools.jackson.databind.JsonNode;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.function.BiConsumer;
import java.util.function.IntConsumer;
import java.util.regex.Pattern;

/** Runs one registered case. Only assertion outcomes and operation templates leave the executor. */
public final class CaseExecutor {
    public record Reply(int status, JsonNode body, boolean verifiedEffect) {
        public Reply(int status,JsonNode body) { this(status,body,false); }
    }
    public interface Target {
        Reply http(String method, String path, JsonNode body, String credential, long timeoutMs);
        default Reply http(int index,int participant,String method,String path,JsonNode body,String credential,long timeoutMs) {
            return http(method,path,body,credential,timeoutMs);
        }
        JsonNode probe(String id, long timeoutMs);
    }
    public record Step(String id, String operation, String outcome, String reason, int httpStatus,
                       int attempts, List<Step> participants, Map<String,Object> observations) {
        Step observed(Map<String,Object> values) {
            return new Step(id,operation,outcome,reason,httpStatus,attempts,participants,Map.copyOf(values));
        }
    }
    public record Result(String caseId, JsonNode ruleRefs, String outcome, List<Step> steps) {}
    public record Saved(Step step,Map<String,JsonNode> bindings) {}
    public interface Journal {
        Saved saved(int index);
        void start(int index);
        void finish(int index,Step step,Map<String,JsonNode> bindings);
    }
    private final Target target;
    private final long deadline;
    private final Journal journal;
    private static final Pattern SEGMENT = Pattern.compile("\\{([A-Za-z][A-Za-z0-9_]*)}");
    private static final Pattern FIELD = Pattern.compile("\\.([A-Za-z0-9_]+)|\\[([0-9]+)]");

    public CaseExecutor(Target target, long deadline, Consumer<Step> evidence) {
        this(target,deadline,index -> {},(index,step) -> evidence.accept(step));
    }
    public CaseExecutor(Target target, long deadline, IntConsumer onStart, BiConsumer<Integer,Step> onFinish) {
        this(target,deadline,new Journal() {
            public Saved saved(int i) { return null; }
            public void start(int i) { onStart.accept(i); }
            public void finish(int i,Step step,Map<String,JsonNode> bindings) { onFinish.accept(i,step); }
        });
    }
    public CaseExecutor(Target target,long deadline,Journal journal) {
        this.target = target;
        this.deadline = deadline;
        this.journal = journal;
    }
    public Result run(JsonNode definition, Map<String, JsonNode> initial) {
        var variables = new HashMap<>(initial);
        variables.put("@caseId",definition.path("caseId"));
        var results = new ArrayList<Step>();
        String outcome = "PASS";
        for (var step : definition.path("steps")) {
            Step result;
            int index = results.size();
            var saved=journal.saved(index);
            if(saved!=null) {
                variables.putAll(saved.bindings());
                results.add(saved.step());
                if(outcome.equals("PASS")) outcome=saved.step().outcome();
                continue;
            }
            if (outcome.equals("PASS") && !definition.path("ruleRefs").isEmpty()) journal.start(index);
            try {
                if (!outcome.equals("PASS")) result = result(step, "NOT_RUN", "EARLIER_STEP", 0, 0);
                else if (definition.path("ruleRefs").isEmpty()) result = result(step, "INCONCLUSIVE", "NO_CONFIRMED_RULE", 0, 0);
                else {
                    remaining(deadline);
                    result = switch (step.path("type").asString()) {
                        case "await" -> await(step,variables);
                        case "concurrent" -> concurrent(step, variables,index);
                        default -> single(step, variables, deadline,index,0);
                    };
                }
            } catch (Limit e) { result = result(step, "TIMEOUT", "DEADLINE", 0, 0); }
            catch (com.agentops.aiopsagent.api.ApiException control) { throw control; }
            catch (RuntimeException e) { result = result(step, "ERROR", "EXECUTION_ERROR", 0, 0); }
            results.add(result);
            journal.finish(index,result,variables);
            if (outcome.equals("PASS")) outcome = result.outcome();
        }
        return new Result(definition.path("caseId").asString(), definition.path("ruleRefs"), outcome, List.copyOf(results));
    }

    private Step single(JsonNode step, Map<String, JsonNode> vars, long end,int index,int participant) {
        if (step.path("expect").isEmpty()) return result(step,"INCONCLUSIVE","NO_EXPECTATION",0,0);
        if (step.path("type").asString().equals("readonlyProbe")) {
            var body = target.probe(step.path("probeId").asString(), remaining(end));
            return check(step, new Reply(0, body), vars);
        }
        String template = step.path("path").asString();
        String path = step.path("basicCheck").asBoolean(false) ? com.agentops.aiopsagent.runner.ContainerHttpProbe.missingFixturePath(template) : SEGMENT.matcher(template).replaceAll(match -> {
            var value = vars.get(match.group(1));
            if (value == null || !value.asString().matches("[1-9][0-9]{0,17}")) throw new IllegalArgumentException("Invalid path binding");
            return value.asString();
        });
        String reference = step.path("credentialRef").asString("");
        String credential = reference.isEmpty() ? null : vars.get(reference).asString();
        var body = step.get("body");
        if (template.startsWith("/auth/")) {
            var name = vars.get("username");
            if (template.equals("/auth/register") && "{newUsername}".equals(body.path("username").asString("")))
                name = JsonSupport.tree((Object)("case_" + JsonSupport.hash(name.asString()+":"+vars.get("@caseId").asString()
                        +":"+step.get("id").asString()).substring(0,28)));
            body = JsonSupport.tree(Map.of("username",name,"password",vars.get("password")));
        }
        if (body != null && Set.of("/ticket-orders","/ticket-refunds").contains(template)) body = TicketCase.bind(template,body,vars);
        var reply = target.http(index,participant,step.path("method").asString(), path, body, credential, remaining(end));
        if(reply.verifiedEffect()) return result(step,"INCONCLUSIVE","VERIFIED_EFFECT_RESPONSE_UNAVAILABLE",0,1);
        Step checked = check(step, reply, vars);
        if (!checked.outcome().equals("PASS")) return checked;
        if (template.equals("/auth/login") && reply.status() == 200) {
            String token = reply.body().path("accessToken").asString("");
            if (token.isBlank()) return result(step,"FAIL","MISSING_TOKEN",200,1);
            vars.put("login-token", JsonSupport.tree((Object) token));
        }
        for (var field : step.path("extract").properties()) {
            JsonNode value = at(reply.body(), field.getValue().asString());
            if (value.isMissingNode() || !value.isValueNode() || value.isNull()) return result(step,"FAIL","EXTRACTION",reply.status(),1);
            vars.put(field.getKey(), value);
        }
        return checked;
    }
    private Step check(JsonNode step, Reply reply, Map<String, JsonNode> vars) {
        var observed = new LinkedHashMap<String,Object>();
        int index = 0;
        for (var assertion : step.path("expect")) {
            if (assertion.has("status")) {
                if (reply.status() != assertion.get("status").asInt()) return mismatch(step, reply, "HTTP_STATUS", index, observed);
            } else {
                String path = assertion.get("jsonPath").asString();
                JsonNode actual = at(reply.body(), path);
                if (Set.of("$.active","$.mine","$.remaining","$.capacity","$.availableSeats","$.validTickets","$.buyerCount","$.reservationId","$.userId","$.id").contains(path)
                        && actual.isIntegralNumber()) observed.put(path,actual.asLong());
                if (Set.of("$.status","$.role","$.code").contains(path) && Set.of("UP","USER","PUBLISHER","ACTIVE","CANCELLED",
                        "DISABLED","UNAUTHORIZED","FORBIDDEN","PENDING_PAYMENT","PAID","CLOSED","PENDING","SUCCEEDED","REFUNDED",
                        "RESERVATION_ALREADY_ACTIVE","RESERVATION_NOT_ACTIVE").contains(actual.asString("")))
                    observed.put(path,actual.asString());
                if (assertion.has("type")) {
                    if (!matchesType(actual, assertion.get("type").asString())) return mismatch(step, reply, "RESPONSE_SHAPE", index, observed);
                } else {
                    JsonNode expected = assertion.get("equals");
                    if (expected.isString() && SEGMENT.matcher(expected.asString()).matches()) {
                        String name = expected.asString();
                        expected = vars.get(name.substring(1, name.length()-1));
                        if (expected == null) throw new IllegalArgumentException("Missing comparison binding");
                    }
                    if (!equalValue(expected, actual)) return mismatch(step, reply, "VALUE_MISMATCH", index, observed);
                }
            }
            index++;
        }
        return result(step,"PASS","MATCHED",reply.status(),1).observed(observed);
    }
    private Step mismatch(JsonNode step, Reply reply, String reason, int index, Map<String,Object> observed) {
        observed.put("assertionIndex", index);
        String code = reply.body().path("code").asString("");
        if (Set.of("UNAUTHORIZED", "RESERVATION_ALREADY_ACTIVE", "RESERVATION_NOT_ACTIVE").contains(code))
            observed.put("$.code", code);
        return result(step,"FAIL",reason,reply.status(),1).observed(observed);
    }
    private static boolean equalValue(JsonNode a, JsonNode b) {
        return a.isNumber() && b.isNumber() ? a.decimalValue().compareTo(b.decimalValue()) == 0 : a.equals(b);
    }
    private static boolean matchesType(JsonNode n, String type) {
        return switch(type) {
            case "object" -> n.isObject(); case "array" -> n.isArray(); case "string" -> n.isString();
            case "number" -> n.isNumber(); case "boolean" -> n.isBoolean(); case "null" -> n.isNull();
            default -> false;
        };
    }
    private static JsonNode at(JsonNode node, String path) {
        var fields = FIELD.matcher(path);
        while (fields.find()) node = fields.group(1) == null ? node.path(Integer.parseInt(fields.group(2))) : node.path(fields.group(1));
        return node;
    }
    private Step await(JsonNode step, Map<String, JsonNode> vars) {
        var probe = step.get("step");
        if (probe.path("expect").isEmpty()) return result(step,"INCONCLUSIVE","NO_EXPECTATION",0,0);
        long end = Math.min(deadline, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(step.get("timeoutMs").asInt()));
        int count = 0;
        try {
            while (remaining(end) > 0) {
                count++;
                var value = target.probe(probe.get("probeId").asString(), remaining(end));
                remaining(end);
                var terminal = step.get("failWhen");
                if (terminal != null && equalValue(terminal.get("equals"), at(value,terminal.get("jsonPath").asString())))
                    return result(step,"FAIL","TERMINAL_STATE",0,count);
                var checked = check(probe,new Reply(0,value),vars);
                if (checked.outcome().equals("PASS")) return result(step,"PASS","MATCHED",0,count).observed(checked.observations());
                Thread.sleep(Math.min(step.get("intervalMs").asInt(), remaining(end)));
            }
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); return result(step,"ERROR","INTERRUPTED",0,count); }
        catch (com.agentops.aiopsagent.api.ApiException control) { throw control; }
        catch (RuntimeException e) {
            if (!(e instanceof Limit) && System.nanoTime() < end) return result(step,"ERROR","PROBE_ERROR",0,count);
        }
        return result(step,"TIMEOUT","AWAIT_DEADLINE",0,count);
    }
    private Step concurrent(JsonNode step, Map<String, JsonNode> vars,int index) {
        int count = step.get("repetitions").asInt(), width = Math.min(count,step.get("concurrency").asInt());
        var pool = Executors.newFixedThreadPool(width);
        var start = new CountDownLatch(1);
        var ready = new CountDownLatch(width);
        var results = new ArrayList<Step>();
        var futures = new ArrayList<Future<Step>>();
        try {
            for (int i=0; i<count; i++) {
                int participant=i;
                futures.add(pool.submit(() -> {
                ready.countDown();
                start.await();
                return single(step.get("step"), new HashMap<>(vars), deadline,index,participant);
            }));
            }
            if (!ready.await(remaining(deadline),TimeUnit.MILLISECONDS)) throw new Limit();
            start.countDown();
            for (var future : futures) {
                try { results.add(future.get(remaining(deadline),TimeUnit.MILLISECONDS)); }
                catch (ExecutionException e) {
                    if(e.getCause() instanceof com.agentops.aiopsagent.api.ApiException control) throw control;
                    results.add(result(step.get("step"),"ERROR","EXECUTION_ERROR",0,1));
                }
            }
        } catch (TimeoutException | Limit e) {
            return interruptedGroup(step, futures, "TIMEOUT", "GROUP_DEADLINE");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return interruptedGroup(step, futures, "ERROR", "INTERRUPTED");
        }
        finally { pool.shutdownNow(); }
        String outcome = results.stream().map(Step::outcome).filter(s -> !s.equals("PASS")).findFirst().orElse("PASS");
        return new Step(step.get("id").asString(),"concurrent",outcome,"GROUP",0,count,List.copyOf(results),Map.of());
    }
    private static Step interruptedGroup(JsonNode group,List<Future<Step>> futures,String outcome,String reason) {
        var participants = new ArrayList<Step>();
        for (var future : futures) {
            if (future.state() == Future.State.SUCCESS) participants.add(future.resultNow());
            else if (future.state() == Future.State.FAILED) participants.add(result(group.get("step"),"ERROR","EXECUTION_ERROR",0,1));
            else {
                future.cancel(true);
                participants.add(result(group.get("step"),outcome,"RESULT_UNKNOWN",0,0));
            }
        }
        return new Step(group.get("id").asString(),"concurrent",outcome,reason,0,
                futures.size(),List.copyOf(participants),Map.of());
    }
    private static Step result(JsonNode step, String outcome, String reason, int status, int attempts) {
        String operation = step.path("type").asString();
        if (operation.equals("http")) operation = step.path("method").asString()+" "+step.path("path").asString();
        if (operation.equals("readonlyProbe")) operation = step.path("probeId").asString();
        return new Step(step.get("id").asString(), operation, outcome, reason, status, attempts, List.of(),Map.of());
    }
    private static long remaining(long end) {
        long ms = TimeUnit.NANOSECONDS.toMillis(end - System.nanoTime());
        if (ms < 1) throw new Limit();
        return ms;
    }
    private static final class Limit extends RuntimeException {}
}
