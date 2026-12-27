package com.utkarshanand.engine;

import jakarta.validation.Valid;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/executions")
public class ExecutionController {

    private final ExecutionJobService jobService;
    private final String apiKey;

    public ExecutionController(
            ExecutionJobService jobService,
            @Value("${sandbox.api-key:dev-key}") String apiKey) {
        this.jobService = jobService;
        this.apiKey = apiKey;
    }

    @PostMapping
    public ResponseEntity<?> execute(
            @RequestHeader(value = "X-Api-Key", required = false) String providedKey,
            @Valid @RequestBody ExecutionRequest request) throws Exception {
        if (providedKey == null || !providedKey.equals(apiKey)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        String jobId = jobService.enqueue(request);
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(Map.of("jobId", jobId, "status", "QUEUED"));
    }

    @GetMapping("/{jobId}")
    public ResponseEntity<ExecutionJobRecord> status(
            @RequestHeader(value = "X-Api-Key", required = false) String providedKey,
            @PathVariable String jobId) throws Exception {
        if (providedKey == null || !providedKey.equals(apiKey)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        return jobService.getStatus(jobId)
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.notFound().build());
    }
}