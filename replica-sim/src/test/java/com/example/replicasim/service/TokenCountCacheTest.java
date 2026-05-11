package com.example.replicasim.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TokenCountCacheTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void tokenizesFullTextAndCachesByFullPromptIdentity() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/tokenize", exchange -> {
            calls.incrementAndGet();
            String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String content = mapper.readTree(request).path("content").asText("");
            int tokenCount = content.length();
            StringBuilder response = new StringBuilder("{\"tokens\":[");
            for (int i = 0; i < tokenCount; i++) {
                if (i > 0) {
                    response.append(',');
                }
                response.append(i);
            }
            response.append("]}");
            byte[] body = response.toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.start();
        try {
            TokenCountCache cache = new TokenCountCache(
                    HttpClient.newHttpClient(),
                    "http://localhost:" + server.getAddress().getPort());

            String sharedPrefix = "x".repeat(512);
            String first = sharedPrefix + "AAAA";
            String second = sharedPrefix + "BBBBBBBB";

            assertEquals(first.length(), cache.countTokens(first));
            assertEquals(first.length(), cache.countTokens(first));
            assertEquals(second.length(), cache.countTokens(second));
            assertEquals(2, calls.get());
        } finally {
            server.stop(0);
        }
    }
}
