package com.example.router.experiment;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

class FilePromptSourceTest {

    @Test
    void cyclesFromTheFirstPromptRow() throws Exception {
        Path file = Files.createTempFile("prompts", ".jsonl");
        Files.writeString(file, """
                {"text":"alpha","kind":"short","tokens":3}
                {"text":"beta","kind":"long","tokens":5}
                """);

        FilePromptSource source = new FilePromptSource(file);

        assertEquals("alpha", source.next("E1", 1, 123L).text());
        assertEquals("beta", source.next("E1", 2, 123L).text());
        assertEquals("alpha", source.next("E1", 3, 123L).text());
    }
}
