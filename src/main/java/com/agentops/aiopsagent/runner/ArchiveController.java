package com.agentops.aiopsagent.runner;

import com.agentops.aiopsagent.api.ApiException;
import com.agentops.aiopsagent.security.ApiAccess;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("api")
@RequestMapping("/api/tasks/{id}")
public class ArchiveController {
    public record Importance(Boolean important) {}
    private final ReproductionPackage packages;
    private final ArchiveRetention retention;
    public ArchiveController(ReproductionPackage packages,ArchiveRetention retention) {
        this.packages=packages; this.retention=retention;
    }
    @GetMapping("/reproduction-package")
    ResponseEntity<byte[]> download(@PathVariable String id,HttpServletRequest request) {
        byte[] bytes=packages.download(id,ApiAccess.from(request));
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("application/zip"))
                .header("Cache-Control","private, no-store").header("X-Content-Type-Options","nosniff")
                .header("Content-Disposition","attachment; filename=\"reproduction-"+id+".zip\"")
                .header("X-Package-SHA256",AttemptArchive.digest(bytes)).body(bytes);
    }
    @GetMapping("/retention")
    ArchiveRetention.Policy retention(@PathVariable String id,HttpServletRequest request) {
        return retention.read(id,ApiAccess.from(request));
    }
    @PutMapping("/retention")
    ArchiveRetention.Policy protect(@PathVariable String id,@RequestBody Importance input,HttpServletRequest request) {
        if(input.important()==null) throw ApiException.invalid("important must be true or false");
        return retention.protect(id,input.important(),ApiAccess.from(request));
    }
}
