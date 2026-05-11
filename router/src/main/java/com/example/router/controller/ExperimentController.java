package com.example.router.controller;

import com.example.router.experiment.ExperimentModels.ExperimentJob;
import com.example.router.experiment.ExperimentModels.ExperimentRequest;
import com.example.router.experiment.ExperimentService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/v1/experiments")
public class ExperimentController {
    private final ExperimentService experiments;

    public ExperimentController(ExperimentService experiments) {
        this.experiments = experiments;
    }

    @PostMapping("/run")
    public ExperimentJob run(@RequestBody(required = false) ExperimentRequest request) {
        return experiments.start(request);
    }

    @GetMapping("/{id}")
    public ResponseEntity<ExperimentJob> get(@PathVariable String id) {
        ExperimentJob job = experiments.get(id);
        return job == null ? ResponseEntity.notFound().build() : ResponseEntity.ok(job);
    }

    @GetMapping
    public List<ExperimentJob> history() {
        return experiments.history();
    }

    @GetMapping("/{id}/csv")
    public ResponseEntity<String> csv(@PathVariable String id) {
        String csv = experiments.csv(id);
        if (csv == null) return ResponseEntity.notFound().build();
        return ResponseEntity.ok()
                .contentType(new MediaType("text", "csv"))
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + id + ".csv\"")
                .body(csv);
    }
}
