package com.example.replicasim.controller;

import com.example.replicasim.model.InferenceRequest;
import com.example.replicasim.model.InferenceResponse;
import com.example.replicasim.model.ReplicaStats;
import com.example.replicasim.service.ReplicaSimService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;

import java.util.Map;

@RestController
public class ReplicaSimController {

    private static final Logger log = LoggerFactory.getLogger(ReplicaSimController.class);

    private final ReplicaSimService service;

    public ReplicaSimController(ReplicaSimService service) {
        this.service = service;
    }

    @PostMapping("/generate")
    public ResponseEntity<InferenceResponse> generate(@RequestBody InferenceRequest request) {
        try {
            InferenceResponse response = service.process(request);
            return ResponseEntity.ok(response);
        } catch (IllegalStateException e) {
            // Queue full
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .header("Retry-After", "1")
                    .build();
        } catch (Exception e) {
            log.error("Error processing request {}: {}", request.requestId(), e.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
        }
    }

    @PostMapping(value = "/generate/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseBodyEmitter streamGenerate(@RequestBody InferenceRequest request) {
        ResponseBodyEmitter emitter = new ResponseBodyEmitter(120_000L);
        Thread.ofVirtual().start(() -> {
            try {
                service.stream(request, emitter);
            } catch (Exception e) {
                log.error("Streaming error {}: {}", request.requestId(), e.getMessage());
                try { emitter.send("data: {\"error\":\"" + e.getMessage() + "\"}\n\n"); } catch (Exception ignored) {}
                emitter.completeWithError(e);
            }
        });
        return emitter;
    }

    @GetMapping("/stats")
    public ResponseEntity<ReplicaStats> stats() {
        if (!service.isVllmReady()) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        return ResponseEntity.ok(service.getStats());
    }

    @PostMapping("/reset/cache")
    public ResponseEntity<Map<String, String>> resetCache(
            @RequestParam(required = false) String policy) {
        service.clearCache(policy);
        return ResponseEntity.ok(Map.of(
                "status", "cleared",
                "policy", "vllm-prefix-cache"
        ));
    }

    @GetMapping("/health")
    public ResponseEntity<Map<String, String>> health() {
        if (!service.isVllmReady()) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("status", "WAITING_FOR_VLLM"));
        }
        return ResponseEntity.ok(Map.of("status", "UP"));
    }
}
