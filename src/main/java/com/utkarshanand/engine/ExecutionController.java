package com.utkarshanand.engine;

import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/executions")
public class ExecutionController {

private final DockerExecutionService executionService;
private final String apiKey;

public ExecutionController(
        DockerExecutionService executionService,
        @Value("${sandbox.api-key:dev-key}") String apiKey) {
    this.executionService = executionService;
    this.apiKey = apiKey;
}

@PostMapping
public ResponseEntity<?> execute(
        @RequestHeader(value = "X-Api-Key", required = false) String providedKey,
        @Valid @RequestBody ExecutionRequest request) {
    if (providedKey == null || !providedKey.equals(apiKey)) {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
    }
    ExecutionResult result = executionService.execute(request);
    return ResponseEntity.ok(result);
}
}