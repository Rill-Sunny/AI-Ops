package com.agentops.aiopsagent.report;

import com.agentops.aiopsagent.api.ApiException;
import com.agentops.aiopsagent.api.JsonSupport;
import com.agentops.aiopsagent.security.ApiAccess;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import tools.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.util.List;

@RestController
@Profile("api")
@RequestMapping("/api/tasks")
public class ReportController {
    private static final List<String> FORMATS = List.of("json","markdown","html");
    private static final List<MediaType> TYPES = List.of(MediaType.APPLICATION_JSON,
            MediaType.valueOf("text/markdown"),MediaType.TEXT_HTML);
    private final ReportService reports;
    private final PerformanceResults performance;

    public ReportController(ReportService reports, PerformanceResults performance) {
        this.reports = reports;
        this.performance = performance;
    }

    @PostMapping("/{id}/performance")
    JsonNode attach(@PathVariable String id, @RequestBody PerformanceResults.Attachment reference,
                    HttpServletRequest request) {
        return performance.attach(id, reference, ApiAccess.from(request));
    }

    @GetMapping("/{id}/report")
    ResponseEntity<byte[]> read(@PathVariable String id, @RequestParam(required=false) String format,
                                @RequestHeader(value="Accept",required=false) String accept, HttpServletRequest request) {
        var report = reports.read(id, ApiAccess.from(request));
        int index = formatIndex(format, accept);
        byte[] body = ReportRenderer.render(report, FORMATS.get(index)).getBytes(StandardCharsets.UTF_8);
        boolean complete = "COMPLETE".equals(report.path("publication").asString(""));
        return ResponseEntity.status(complete ? 200 : 422)
                .contentType(new MediaType(TYPES.get(index),StandardCharsets.UTF_8))
                .header("Vary","Accept").header("Cache-Control","private, no-store")
                .header("X-Content-Type-Options","nosniff")
                .header("X-Report-SHA256",JsonSupport.hash(JsonSupport.canonical(report)))
                .body(body);
    }

    static int formatIndex(String format, String accept) {
        if (format != null) {
            int index = FORMATS.indexOf(format);
            if (index < 0) throw ApiException.invalid("format must be json, markdown or html");
            return index;
        }
        if (accept == null || accept.isBlank()) return 0;
        List<MediaType> ranges;
        try { ranges = MediaType.parseMediaTypes(accept); }
        catch (IllegalArgumentException invalid) { throw ApiException.invalid("Invalid Accept header"); }
        int selected = -1;
        double best = 0;
        for (int i=0; i<TYPES.size(); i++) {
            MediaType match = null;
            for (var range : ranges) {
                if (!range.isCompatibleWith(TYPES.get(i))) continue;
                if (match == null || specificity(range)>specificity(match)
                        || (specificity(range)==specificity(match) && range.getQualityValue()>match.getQualityValue())) match = range;
            }
            if (match != null && match.getQualityValue()>best) { selected=i; best=match.getQualityValue(); }
        }
        if (selected < 0) throw new ApiException(406,"UNSUPPORTED_REPORT_FORMAT","No supported report format requested");
        return selected;
    }
    private static int specificity(MediaType type) { return type.isWildcardType() ? 0 : type.isWildcardSubtype() ? 1 : 2; }
}
