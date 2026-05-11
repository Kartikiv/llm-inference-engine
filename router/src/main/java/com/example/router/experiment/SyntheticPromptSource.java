package com.example.router.experiment;

import java.util.List;

/**
 * Generates synthetic experiment prompts (the original hardcoded logic).
 */
public class SyntheticPromptSource implements PromptSource {

    @Override
    public Prompt next(String experiment, int seq, long seed) {
        String kind = switch (experiment) {
            case "E5_long_context" -> "long";
            case "E4_burst" -> seq % 30 < 10 ? "burst" : "steady";
            case "E3_cold_vs_warm" -> seq < 20 ? "cold" : "warm";
            default -> seq % 5 == 0 ? "random" : "repeat";
        };
        String base = switch (kind) {
            case "long" -> "Explain KV cache management, batching, routing, and migration in LLM serving. ".repeat(32 + seq % 32);
            case "random" -> "Unique request " + (seed + seq) + " about distributed inference and memory scheduling.";
            case "burst" -> "Burst workload prompt about tail latency and overload protection.";
            default -> List.of("Explain transformer attention.", "What is KV cache reuse?", "How does request routing affect TTFT?",
                    "Describe MELL migration.", "Explain bin packing for inference.").get(seq % 5);
        };
        return new Prompt(base, kind, Math.max(1, base.length() / 4));
    }
}
