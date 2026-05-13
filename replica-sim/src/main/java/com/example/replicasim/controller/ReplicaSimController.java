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

    @GetMapping("/kv/slots")
    public ResponseEntity<?> kvSlots() {
        return ResponseEntity.ok(service.slotViews());
    }

    @PostMapping("/kv/export")
    public ResponseEntity<?> exportKv(@RequestBody ReplicaSimService.KvExportRequest request) {
        try {
            return ResponseEntity.ok(service.exportKv(request));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", e.getMessage()));
        } catch (Exception e) {
            log.warn("KV export failed: {}", e.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/kv/import")
    public ResponseEntity<?> importKv(@RequestBody ReplicaSimService.KvImportRequest request) {
        try {
            return ResponseEntity.ok(service.importKv(request));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", e.getMessage()));
        } catch (Exception e) {
            log.warn("KV import failed: {}", e.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Map.of("error", e.getMessage()));
        }
    }

    @GetMapping(value = "/kv/files/{filename}", produces = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public ResponseEntity<byte[]> downloadKvFile(@PathVariable String filename) {
        try {
            return ResponseEntity.ok(service.readMigrationFile(filename));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
        }
    }

    @PostMapping(value = "/kv/files/{filename}", consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public ResponseEntity<Map<String, Object>> uploadKvFile(@PathVariable String filename,
                                                            @RequestBody byte[] bytes) {
        try {
            service.writeMigrationFile(filename, bytes);
            return ResponseEntity.ok(Map.of("filename", filename, "bytes", bytes.length));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/reset/cache")
    public ResponseEntity<Map<String, String>> resetCache(
            @RequestParam(required = false) String policy) {
        service.clearCache(policy);
        return ResponseEntity.ok(Map.of(
                "status", "cleared",
                "policy", policy != null && !policy.isBlank() ? policy : "llama-slot-cache"
        ));
    }

    @GetMapping("/health")
    public ResponseEntity<Map<String, String>> health() {
        if (!service.isVllmReady()) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("status", "WAITING_FOR_LLAMA"));
        }
        return ResponseEntity.ok(Map.of("status", "UP"));
    }
}
