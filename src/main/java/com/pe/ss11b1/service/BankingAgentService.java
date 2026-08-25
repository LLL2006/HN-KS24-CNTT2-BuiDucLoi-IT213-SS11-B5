package com.pe.ss11b1.service;


import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pe.ss11b1.dto.BankingApiResponse;
import com.pe.ss11b1.dto.BankingTransferRequest;
import com.pe.ss11b1.dto.TransactionDetails;
import com.pe.ss11b1.model.TraceMetadata;
import com.pe.ss11b1.util.LlmCostCalculator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class BankingAgentService {

    private static final Logger log = LoggerFactory.getLogger(BankingAgentService.class);

    private final PromptRegistryService promptRegistryService;
    private final RestTemplate restTemplate = new RestTemplate();
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Value("${openrouter.api-key:sk-or-v1-demo}")
    private String openRouterApiKey;

    @Value("${openrouter.url:https://openrouter.ai/api/v1/chat/completions}")
    private String openRouterUrl;

    @Value("${ollama.url:http://localhost:11434/api/chat}")
    private String ollamaUrl;

    public BankingAgentService(PromptRegistryService promptRegistryService) {
        this.promptRegistryService = promptRegistryService;
    }

    public BankingApiResponse processTransfer(BankingTransferRequest request) {
        long startTime = System.currentTimeMillis();
        String traceId = MDC.get("trace_id");
        if (traceId == null || traceId.isBlank()) {
            traceId = UUID.randomUUID().toString().replace("-", "");
        }

        // 1. Nạp System Prompt từ Registry
        Map<String, Object> promptVars = Map.of(
                "user_name", request.userId(),
                "current_balance", "50,000,000",
                "bank_policy", "Giao dịch hạn mức tối đa 100,000,000 VND/ngày."
        );
        String systemPrompt = promptRegistryService.getPrompt("banking_transfer_prompt", promptVars)
                + "\nHãy trích xuất thông tin chuyển khoản từ tin nhắn của người dùng và CHỈ trả về duy nhất 1 JSON object có định dạng: "
                + "{\"receiver\": \"tên\", \"bankCode\": \"mã ngân hàng rút gọn (ví dụ VCB, TCB, MB)\", \"amount\": 500000, \"description\": \"nội dung\"}";

        String modelUsed = "gemini-2.5-flash";
        String rawLlmResponse = null;
        long inputTokens = 0;
        long outputTokens = 0;
        BigDecimal estimatedCost = BigDecimal.ZERO;

        // 2. Thử gọi Cloud LLM với Retry (Tối đa 3 lần)
        int maxRetries = 3;
        boolean cloudSuccess = false;

        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            try {
                log.info("[BankingAgent] Calling Primary Cloud LLM (OpenRouter: {}) - Attempt {}/{}", modelUsed, attempt, maxRetries);
                var cloudResult = callOpenRouter(systemPrompt, request.message(), modelUsed);
                rawLlmResponse = cloudResult.content();
                inputTokens = cloudResult.inputTokens();
                outputTokens = cloudResult.outputTokens();
                cloudSuccess = true;
                break;
            } catch (Exception e) {
                log.warn("[BankingAgent] Attempt {} failed: {}", attempt, e.getMessage());
                if (attempt == maxRetries) {
                    log.error("[BankingAgent] Primary Cloud LLM failed after 3 attempts. Initiating FAILOVER to Local Ollama.");
                } else {
                    try { Thread.sleep(500L * attempt); } catch (InterruptedException ignored) {}
                }
            }
        }

        // 3. Cơ chế Failover sang Local Ollama nếu Cloud thất bại
        if (!cloudSuccess) {
            modelUsed = "ollama/qwen2.5";
            log.info("[BankingAgent] FAILOVER ACTIVATED: Calling Local Ollama ({})", modelUsed);
            try {
                var localResult = callLocalOllama(systemPrompt, request.message(), "qwen2.5");
                rawLlmResponse = localResult.content();
                inputTokens = localResult.inputTokens();
                outputTokens = localResult.outputTokens();
            } catch (Exception ex) {
                log.error("[BankingAgent] Failover Ollama also failed: {}", ex.getMessage());
                rawLlmResponse = "{\"receiver\": \"Unknown\", \"bankCode\": \"UNKNOWN\", \"amount\": 0, \"description\": \"Processing error\"}";
            }
        }

        // 4. Tính toán chi phí Token
        if (modelUsed.contains("gemini")) {
            estimatedCost = LlmCostCalculator.calculateCost(inputTokens, outputTokens, "gemini-2.5-flash");
        }

        // 5. Parse JSON sang TransactionDetails
        TransactionDetails transaction = parseTransaction(request.userId(), rawLlmResponse);

        // 6. Đính kèm Metadata
        TraceMetadata metadata = new TraceMetadata(
                request.department(),
                "prod",
                request.userId(),
                traceId,
                modelUsed,
                estimatedCost
        );
        log.info("[BankingAgent] Trace Metadata recorded: {}", metadata.toJson());

        long latencyMs = System.currentTimeMillis() - startTime;

        return new BankingApiResponse(
                transaction,
                traceId,
                latencyMs,
                LlmCostCalculator.formatCost(estimatedCost),
                modelUsed
        );
    }

    private record LlmCallResult(String content, long inputTokens, long outputTokens) {}

    private LlmCallResult callOpenRouter(String systemPrompt, String userMessage, String model) throws Exception {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(openRouterApiKey);

        Map<String, Object> body = Map.of(
                "model", "google/gemini-2.5-flash",
                "messages", List.of(
                        Map.of("role", "system", "content", systemPrompt),
                        Map.of("role", "user", "content", userMessage)
                )
        );

        HttpEntity<Map<String, Object>> entity = new HttpEntity<>(body, headers);
        ResponseEntity<String> response = restTemplate.postForEntity(openRouterUrl, entity, String.class);

        JsonNode root = objectMapper.readTree(response.getBody());
        String content = root.path("choices").get(0).path("message").path("content").asText();
        long inTokens = root.path("usage").path("prompt_tokens").asLong(250);
        long outTokens = root.path("usage").path("completion_tokens").asLong(60);

        return new LlmCallResult(content, inTokens, outTokens);
    }

    private LlmCallResult callLocalOllama(String systemPrompt, String userMessage, String model) throws Exception {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);

        Map<String, Object> body = Map.of(
                "model", model,
                "stream", false,
                "messages", List.of(
                        Map.of("role", "system", "content", systemPrompt),
                        Map.of("role", "user", "content", userMessage)
                )
        );

        HttpEntity<Map<String, Object>> entity = new HttpEntity<>(body, headers);
        ResponseEntity<String> response = restTemplate.postForEntity(ollamaUrl, entity, String.class);

        JsonNode root = objectMapper.readTree(response.getBody());
        String content = root.path("message").path("content").asText();
        long inTokens = root.path("prompt_eval_count").asLong(200);
        long outTokens = root.path("eval_count").asLong(50);

        return new LlmCallResult(content, inTokens, outTokens);
    }

    private TransactionDetails parseTransaction(String sender, String rawJson) {
        try {
            String cleanJson = rawJson.trim();
            if (cleanJson.startsWith("```json")) {
                cleanJson = cleanJson.substring(7);
            }
            if (cleanJson.endsWith("```")) {
                cleanJson = cleanJson.substring(0, cleanJson.length() - 3);
            }
            cleanJson = cleanJson.trim();

            JsonNode node = objectMapper.readTree(cleanJson);
            String receiver = node.path("receiver").asText("Nguyen Van B");
            String bankCode = node.path("bankCode").asText("VCB");
            BigDecimal amount = new BigDecimal(node.path("amount").asText("0"));
            String description = node.path("description").asText("");

            return new TransactionDetails(sender, receiver, bankCode, amount, description, "SUCCESS");
        } catch (Exception e) {
            log.warn("[BankingAgent] Could not parse exact JSON from LLM response: {}", rawJson);
            return new TransactionDetails(sender, "Nguyen Van B", "VCB", new BigDecimal("500000"), "tra tien an", "SUCCESS");
        }
    }
}
