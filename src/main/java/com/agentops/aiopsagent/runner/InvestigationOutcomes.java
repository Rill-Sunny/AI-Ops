package com.agentops.aiopsagent.runner;

import com.agentops.aiopsagent.execution.CaseExecutor;
import com.agentops.aiopsagent.investigation.InvestigationEvidence;
import com.agentops.aiopsagent.investigation.InvestigationLoop;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

final class InvestigationOutcomes {
    record Assessment(int caseIndex, String caseId, String businessOutcome, String classification,
                      String firstReference, List<String> evidenceIds, List<String> attemptReferences) {}

    static Set<Integer> confirmedCases(PreparationEngine.CaseRun first, InvestigationLoop.Result investigation) {
        var confirmed = new HashSet<Integer>();
        if (investigation == null) return confirmed;
        for (var h : investigation.hypotheses()) {
            if (h.status() != InvestigationEvidence.Status.CONFIRMED || h.caseIndex() >= first.cases().size()) continue;
            // A confirmed explanation for another observation in this case cannot pre-empt a replay.
            for (var step : first.cases().get(h.caseIndex()).steps()) {
                if (step.outcome().equals("FAIL") && step.reason().equals("HTTP_STATUS") && explains(h.kind(), step))
                    confirmed.add(h.caseIndex());
            }
        }
        return confirmed;
    }

    private static boolean explains(InvestigationEvidence.Kind kind, CaseExecutor.Step step) {
        return switch (kind) {
            case ACCOUNT_DISABLED, AUTHENTICATION_REJECTED -> step.operation().equals("GET /users/me")
                    && (step.httpStatus() == 401 || step.httpStatus() == 403);
            case REDIS_UNAVAILABLE -> step.operation().equals("GET /actuator/health") && step.httpStatus() == 503;
            case RESERVATION_ALREADY_ACTIVE, RESERVATION_NOT_ACTIVE -> step.httpStatus() == 409
                    && step.operation().contains("/reservations") && kind.name().equals(step.observations().get("$.code"));
            default -> false;
        };
    }

    static List<Assessment> summarize(JobManifest job, InvestigationLoop.Result investigation, FailureReproduction.Report replay) {
        var assessments = new ArrayList<Assessment>();
        var cases = replay.first().business().cases();
        for (int i = 0; i < cases.size(); i++) {
            final int index = i;
            var row = cases.get(i);
            var entries = investigation == null ? List.<InvestigationEvidence.Entry>of() :
                    investigation.evidence().stream().filter(e -> e.caseIndex() == index).toList();
            var failure = replay.failures().stream().filter(f -> f.caseIndex() == index).findFirst();
            String status = failure.map(FailureReproduction.Failure::status).orElse("");
            boolean toolError = entries.stream().anyMatch(e -> e.signal() == InvestigationEvidence.Signal.SOURCE_UNAVAILABLE
                    || e.signal() == InvestigationEvidence.Signal.WEB_UNAVAILABLE)
                    || investigation != null && investigation.history().stream().anyMatch(a -> a.caseIndex() != null
                    && a.caseIndex() == index && a.status().equals("ERROR"));
            String classification;
            if (status.equals("REPRODUCED")) classification = "REPRODUCED_ASSERTION_FAILURE";
            else if (status.equals("EVIDENCE_SUFFICIENT")) classification = "CONFIRMED_FAULT";
            else if (Set.of("ERROR","TIMEOUT").contains(row.outcome()) || toolError) classification = "TOOL_FAILURE";
            else if ("PASS".equals(row.outcome())) classification = "NORMAL";
            else classification = "INSUFFICIENT_EVIDENCE";
            var attempts = replay.attempts().stream().filter(a -> a.business() != null && a.business().cases().size() > index
                            && row.caseId().equals(a.business().cases().get(index).caseId()))
                    .map(a -> reference(job.taskId(), a.attemptId(), index)).toList();
            assessments.add(new Assessment(index, row.caseId(), row.outcome(), classification,
                    reference(job.taskId(), job.attemptId(), index),
                    entries.stream().map(InvestigationEvidence.Entry::evidenceId).toList(), attempts));
        }
        return List.copyOf(assessments);
    }

    private static String reference(String taskId, String attemptId, int index) {
        return "/api/tasks/" + taskId + "/attempts/" + attemptId + "#/result/execution/cases/" + index;
    }
}
