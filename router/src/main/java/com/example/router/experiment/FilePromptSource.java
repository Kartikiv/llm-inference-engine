package com.example.router.experiment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Loads prompts from a JSONL file (one JSON object per line).
 *
 * Expected format per line: {"text": "...", "kind": "...", "tokens": N}
 * Cycles through lines in request order, starting from the first row.
 */
public class FilePromptSource implements PromptSource {

    private static final Logger log = LoggerFactory.getLogger(FilePromptSource.class);
    private final List<Prompt> prompts;

    public FilePromptSource(Path file) throws IOException {
        ObjectMapper mapper = new ObjectMapper();
        List<String> lines = Files.readAllLines(file);
        prompts = new ArrayList<>(lines.size());
        for (String line : lines) {
            if (line.isBlank()) continue;
            JsonNode node = mapper.readTree(line);
            prompts.add(new Prompt(
                    node.path("text").asText(""),
                    node.path("kind").asText("file"),
                    node.path("tokens").asInt(Math.max(1, node.path("text").asText("").length() / 4))
            ));
        }
        if (prompts.isEmpty()) {
            throw new IOException("Prompt file is empty: " + file);
        }
        log.info("Loaded {} prompts from {}", prompts.size(), file);
    }

    @Override
    public Prompt next(String experiment, int seq, long seed) {
        int zeroBasedIndex = Math.max(0, seq - 1) % prompts.size();
        return prompts.get(zeroBasedIndex);
    }
}
