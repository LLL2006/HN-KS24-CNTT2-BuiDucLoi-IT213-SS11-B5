package com.pe.ss11b1.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class PromptRegistryService {

    private static final Logger log = LoggerFactory.getLogger(PromptRegistryService.class);

    public static final String DEFAULT_FALLBACK_PROMPT =
            "Bạn là trợ lý ảo ngân hàng RikkeiPay Assistant chuyên nghiệp. " +
                    "Khách hàng: {{user_name}}, Số dư khả dụng: {{current_balance}} VND. " +
                    "Quy định ngân hàng: {{bank_policy}}. Hãy hỗ trợ khách hàng an toàn, chính xác.";

    @Value("${langfuse.host:http://localhost:3000}")
    private String host;

    @Value("${langfuse.public-key:}")
    private String publicKey;

    @Value("${langfuse.secret-key:}")
    private String secretKey;

    @Value("${langfuse.cache.ttl-seconds:60}")
    private long ttlSeconds;

    private final RestTemplate restTemplate = new RestTemplate();
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final Map<String, CachedPrompt> cache = new ConcurrentHashMap<>();

    private record CachedPrompt(String rawTemplate, Instant expiresAt) {
        boolean isExpired() {
            return Instant.now().isAfter(expiresAt);
        }
    }

    public String getPrompt(String promptName, Map<String, Object> variables) {
        String template;
        CachedPrompt cached = cache.get(promptName);

        // Tầng 2: In-Memory Cache
        if (cached != null && !cached.isExpired()) {
            log.info("[PromptRegistry] Cache HIT for prompt '{}' (latency ~0ms)", promptName);
            template = cached.rawTemplate();
        } else {
            // Tầng 1: Remote Fetch qua REST API
            try {
                log.info("[PromptRegistry] Cache MISS/EXPIRED. Fetching prompt '{}' (label: production) from Langfuse Server...", promptName);

                String url = String.format("%s/api/public/v2/prompts/%s?label=production", host, promptName);
                String auth = publicKey + ":" + secretKey;
                String encodedAuth = Base64.getEncoder().encodeToString(auth.getBytes(StandardCharsets.UTF_8));

                HttpHeaders headers = new HttpHeaders();
                headers.set("Authorization", "Basic " + encodedAuth);
                HttpEntity<String> entity = new HttpEntity<>(headers);

                ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.GET, entity, String.class);
                JsonNode root = objectMapper.readTree(response.getBody());
                template = root.path("prompt").asText();

                cache.put(promptName, new CachedPrompt(template, Instant.now().plusSeconds(ttlSeconds)));
                log.info("[PromptRegistry] Successfully fetched & cached prompt '{}' (TTL: {}s)", promptName, ttlSeconds);
            } catch (Exception e) {
                // Tầng 3: Defensive Fallback
                log.warn("[PromptRegistry] WARNING: Failed to fetch prompt '{}' from Langfuse (Error: {}). Activating DEFAULT_FALLBACK_PROMPT.",
                        promptName, e.getMessage());
                template = DEFAULT_FALLBACK_PROMPT;
            }
        }

        // Tầng 4: Compile Variables
        return compileVariables(template, variables);
    }

    private String compileVariables(String template, Map<String, Object> variables) {
        if (template == null || variables == null || variables.isEmpty()) {
            return template;
        }
        String result = template;
        for (Map.Entry<String, Object> entry : variables.entrySet()) {
            result = result.replace("{{" + entry.getKey() + "}}", String.valueOf(entry.getValue()));
        }
        return result;
    }
}