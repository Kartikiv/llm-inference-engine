package com.example.router.experiment;

import java.util.List;

/**
 * Generates bounded synthetic workloads sized for the current CPU llama.cpp
 * cluster. Outputs are capped by ExperimentService; prompts stay small enough
 * to avoid measuring pure hardware saturation instead of scheduling quality.
 */
public class SyntheticPromptSource implements PromptSource {

    @Override
    public Prompt next(String experiment, int seq, long seed) {
        String kind = switch (experiment) {
            case "mell_kv_pressure" -> seq % 7 == 0 ? "kv-unique" : "kv-repeat";
            case "mell_migration_benefit" -> seq % 6 == 0 ? "migration-unique" : "migration-repeat";
            case "mell_steady_slo" -> seq % 8 == 0 ? "steady-unique" : "steady-repeat";
            default -> seq % 5 == 0 ? "random" : "repeat";
        };
        String base = switch (kind) {
            case "kv-repeat" -> "Shared KV prefix for cache packing. " + List.of(
                    "Explain slot reuse.", "Describe cache eviction.", "Summarize routing fairness.",
                    "Define useful cached tokens.", "Explain request placement.").get(seq % 5);
            case "kv-unique" -> "Unique KV pressure request " + (seed + seq) + " about replica memory balance.";
            case "migration-repeat" -> ("MELL migration benchmark shared prefix about KV cache placement, "
                    + "request movement, slot reuse, and memory pressure. ").repeat(5 + seq % 2)
                    + List.of("Explain why migration helps.", "Compare source and target slots.",
                    "Describe saved prefill work.").get(seq % 3);
            case "migration-unique" -> "Unique migration probe " + (seed + seq)
                    + " with moderate prompt length and bounded response.";
            case "steady-unique", "random" -> "Unique request " + (seed + seq)
                    + " about distributed inference scheduling.";
            default -> List.of("Explain transformer attention.", "What is KV cache reuse?", "How does request routing affect TTFT?",
                    "Describe MELL migration.", "Explain bin packing for inference.").get(seq % 5);
        };
        return new Prompt(base, kind, Math.max(1, base.length() / 4));
    }
}
