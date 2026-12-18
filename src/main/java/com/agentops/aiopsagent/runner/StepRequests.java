package com.agentops.aiopsagent.runner;

import com.agentops.aiopsagent.api.ApiException;
import com.agentops.aiopsagent.api.JsonSupport;
import com.agentops.aiopsagent.execution.CaseExecutor;
import tools.jackson.databind.JsonNode;
import java.util.Map;
import java.util.function.Function;

final class StepRequests {
    private final AttemptCheckpoints checkpoints;
    private final CheckpointSecrets secrets;
    private final ReservationFixture fixture;
    StepRequests(AttemptCheckpoints checkpoints,CheckpointSecrets secrets,ReservationFixture fixture) {
        this.checkpoints=checkpoints; this.secrets=secrets; this.fixture=fixture;
    }
    CaseExecutor.Reply write(AttemptCheckpoints.Position p,String method,String path,JsonNode body,String credential,boolean concurrent,
                            Function<String,CaseExecutor.Reply> send) {
        // Bind the real payload and credential to this operation without publishing either.
        String digest=secrets.digest(JsonSupport.canonical(JsonSupport.tree(Map.of("method",method,"path",path,
                "body",body==null?JsonSupport.tree("null"):body,"credential",credential==null?"":credential))));
        var intent=checkpoints.plan(p,method,path,digest,()->observation(path,concurrent));
        return switch(intent.state()) {
            case "OBSERVED" -> {
                var reply=secrets.read(p.field(),intent.reply());
                yield new CaseExecutor.Reply(reply.path("status").asInt(),reply.path("body"));
            }
            case "VERIFIED" -> verifiedReply(intent.verification());
            case "SENDING","UNKNOWN" -> reconcile(intent,concurrent);
            case "INTENT" -> {
                checkpoints.sending(intent);
                CaseExecutor.Reply reply;
                try { reply=send.apply(intent.key()); }
                catch(ApiException control) { throw control; }
                catch(RuntimeException lostResponse) { yield reconcile(intent,concurrent); }
                checkpoints.observed(intent,secrets.seal(p.field(),Map.of("status",reply.status(),"body",reply.body())));
                yield reply;
            }
            default -> throw CheckpointSecrets.unknown();
        };
    }
    private JsonNode observation(String path,boolean concurrent) {
        if(concurrent) return JsonSupport.tree(Map.of());
        try { return fixture.reservationState(path); }
        catch(PreparationFailure unavailable) { return JsonSupport.tree(Map.of("readFailure",unavailable.code())); }
    }
    CaseExecutor.Reply reconcile(AttemptCheckpoints.Intent intent,boolean concurrent) {
        JsonNode now=observation(intent.path(),concurrent);
        if(!ReservationFixture.provesEffect(intent.path(),intent.baseline(),now)) {
            String reason=concurrent ? "AMBIGUOUS_PARTICIPANT" : !now.has("count") ? "NO_READONLY_PROOF" : "NO_UNIQUE_CHANGE";
            checkpoints.unknown(intent,JsonSupport.tree(Map.of("reason",reason,"observation",now)));
            throw CheckpointSecrets.unknown();
        }
        checkpoints.verified(intent,now);
        return verifiedReply(now);
    }
    private CaseExecutor.Reply verifiedReply(JsonNode evidence) {
        return new CaseExecutor.Reply(0,evidence,true);
    }
}
