package com.example.router.experiment;

/**
 * Abstraction for generating or loading experiment prompts.
 * Implementations can produce synthetic prompts or load from file.
 */
public interface PromptSource {

    record Prompt(String text, String kind, int tokens) {}

    Prompt next(String experiment, int seq, long seed);
}
