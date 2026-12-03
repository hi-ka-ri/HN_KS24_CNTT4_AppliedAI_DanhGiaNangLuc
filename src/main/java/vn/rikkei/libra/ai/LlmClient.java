package vn.rikkei.libra.ai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import vn.rikkei.libra.common.BusinessException;

@Component
public class LlmClient {

    private static final Logger log = LoggerFactory.getLogger(LlmClient.class);
    private static final long MAX_RETRY_AFTER_MS = 3_000L;
    private static final long DEFAULT_RETRY_AFTER_MS = 500L;

    private final String baseUrl;
    private final String apiKey;
    private final String model;
    private final int timeoutSeconds;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public LlmClient(
            @Value("${llm.base-url}") String baseUrl,
            @Value("${llm.api-key:}") String apiKey,
            @Value("${llm.model}") String model,
            @Value("${llm.timeout-seconds:20}") int timeoutSeconds,
            ObjectMapper objectMapper) {
        this.baseUrl = baseUrl == null ? "" : baseUrl.trim();
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.model = model == null ? "" : model.trim();
        this.timeoutSeconds = Math.max(1, timeoutSeconds);
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(this.timeoutSeconds))
                .build();
    }

    public String getModel() {
        return model;
    }

    public String chatCompletion(String systemPrompt, String userPrompt) {
        String requestJson = buildRequestJson(systemPrompt, userPrompt);
        URI endpoint = buildEndpointUri();

        HttpRequest request = HttpRequest.newBuilder(endpoint)
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(requestJson, StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> response = sendWithRateLimitRetry(request);
        if (response.statusCode() != 200) {
            log.warn("LLM trả mã HTTP {} tại model {}", response.statusCode(), model);
            throw aiUnavailable();
        }
        return extractAssistantContent(response.body());
    }

    private HttpResponse<String> sendWithRateLimitRetry(HttpRequest request) {
        HttpResponse<String> response = sendOnce(request);
        if (response.statusCode() == 429) {
            long waitMillis = parseRetryAfterMillis(response);
            log.warn("LLM trả 429 (vượt hạn mức), chờ {} ms rồi thử lại một lần", waitMillis);
            sleepSafely(waitMillis);
            response = sendOnce(request);
        }
        return response;
    }

    private HttpResponse<String> sendOnce(HttpRequest request) {
        try {
            return httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.warn("Yêu cầu gọi LLM bị gián đoạn");
            throw aiUnavailable();
        } catch (IOException | IllegalArgumentException ex) {
            log.warn("Không gọi được dịch vụ LLM ({}): {}", ex.getClass().getSimpleName(), ex.getMessage());
            throw aiUnavailable();
        }
    }

    private String buildRequestJson(String systemPrompt, String userPrompt) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("temperature", 0.2);
        body.put("response_format", Map.of("type", "json_object"));
        body.put("messages", List.of(
                Map.of("role", "system", "content", systemPrompt),
                Map.of("role", "user", "content", userPrompt)));
        try {
            return objectMapper.writeValueAsString(body);
        } catch (JsonProcessingException ex) {
            throw aiUnavailable();
        }
    }

    private URI buildEndpointUri() {
        try {
            String normalized = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
            return URI.create(normalized + "/chat/completions");
        } catch (IllegalArgumentException ex) {
            log.warn("Địa chỉ llm.base-url không hợp lệ");
            throw aiUnavailable();
        }
    }

    private String extractAssistantContent(String responseBody) {
        if (responseBody == null || responseBody.isBlank()) {
            throw new InvalidLlmOutputException("Nội dung phản hồi LLM rỗng");
        }
        try {
            JsonNode root = objectMapper.readTree(responseBody);
            JsonNode contentNode = root.path("choices").path(0).path("message").path("content");
            if (!contentNode.isTextual()) {
                throw new InvalidLlmOutputException("Thiếu trường choices[0].message.content");
            }
            return contentNode.asText();
        } catch (JsonProcessingException ex) {
            throw new InvalidLlmOutputException("Phản hồi từ LLM không phải JSON hợp lệ", ex);
        }
    }

    private long parseRetryAfterMillis(HttpResponse<String> response) {
        Optional<String> header = response.headers().firstValue("Retry-After");
        if (header.isEmpty()) {
            return DEFAULT_RETRY_AFTER_MS;
        }
        String raw = header.get().trim();
        if (raw.isEmpty()) {
            return DEFAULT_RETRY_AFTER_MS;
        }
        try {
            double seconds = Double.parseDouble(raw);
            if (seconds < 0) {
                return 0L;
            }
            return Math.min(Math.round(seconds * 1000.0), MAX_RETRY_AFTER_MS);
        } catch (NumberFormatException ex) {
            return DEFAULT_RETRY_AFTER_MS;
        }
    }

    private void sleepSafely(long waitMillis) {
        if (waitMillis <= 0) {
            return;
        }
        try {
            Thread.sleep(waitMillis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw aiUnavailable();
        }
    }

    private BusinessException aiUnavailable() {
        return new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "AI_UNAVAILABLE",
                "Dịch vụ AI tạm thời không phản hồi");
    }
}
