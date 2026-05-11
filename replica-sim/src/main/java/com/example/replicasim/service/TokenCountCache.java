package com.example.replicasim.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Caches token counts obtained from llama.cpp's POST /tokenize endpoint.
 *
 * Tokenization is deterministic for a given input, so results are cached
 * in an LRU map (max 1000 entries). Falls back to chars/4 estimation if the
 * endpoint is unavailable.
 */
public class TokenCountCache {

    private static final Logger log = LoggerFactory.getLogger(TokenCountCache.class);
    private static final double CHARS_PER_TOKEN_FALLBACK = 4.0;
    private static final int MAX_CACHE_SIZE = 1000;

    private final HttpClient httpClient;
    private final String llamaUrl;
    private final ObjectMapper mapper = new ObjectMapper();

    // LRU cache: insertion-ordered, removes eldest when over capacity.
    private final Map<String, Integer> cache = new LinkedHashMap<>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Integer> eldest) {
            return size() > MAX_CACHE_SIZE;
        }
    };

    public TokenCountCache(HttpClient httpClient, String llamaUrl) {
        this.httpClient = httpClient;
        this.llamaUrl = llamaUrl;
    }

    /**
     * Returns the token count for the given text. Uses the llama.cpp /tokenize
     * endpoint if available, falling back to chars/4 estimation.
     *
     * @param text the text to tokenize
     */
    public int countTokens(String text) {
        if (text == null || text.isEmpty()) return 0;
        String key = cacheKey(text);

        synchronized (cache) {
            Integer cached = cache.get(key);
            if (cached != null) return cached;
        }

        int count = tokenizeViaEndpoint(text);
        synchronized (cache) {
            cache.put(key, count);
        }
        return count;
    }

    private String cacheKey(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            return Integer.toHexString(text.hashCode()) + ":" + text.length();
        }
    }

    private int tokenizeViaEndpoint(String text) {
        try {
            String body = mapper.writeValueAsString(Map.of("content", text));
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(llamaUrl + "/tokenize"))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(2))
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200) {
                JsonNode node = mapper.readTree(resp.body());
                JsonNode tokens = node.path("tokens");
                if (tokens.isArray()) {
                    return tokens.size();
                }
            }
        } catch (Exception e) {
            log.debug("Tokenize endpoint unavailable, using fallback: {}", e.getMessage());
        }
        // Fallback: chars / 4
        return Math.max(1, (int) (text.length() / CHARS_PER_TOKEN_FALLBACK));
    }
}
