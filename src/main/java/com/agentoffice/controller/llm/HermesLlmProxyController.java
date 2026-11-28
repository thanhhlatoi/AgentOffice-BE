package com.agentoffice.controller.llm;

import com.agentoffice.config.LlmProperties;
import com.agentoffice.exception.AppException;
import com.agentoffice.exception.ErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import com.agentoffice.service.redis.RedisCoordinator;

/** OpenAI-compatible proxy for Hermes. The 9Router key stays on this server. */
@RestController
@RequestMapping("/api/hermes-llm/v1")
public class HermesLlmProxyController {
    private final String upstream;
    private final String apiKey;
    private final String allowedAddress;
    private final HttpClient http;
    private final Duration timeout;
    private final RedisCoordinator redis;

    public HermesLlmProxyController(LlmProperties props,
                                    @Value("${agentoffice.hermes-llm.allowed-address:}") String allowedAddress,
                                    RedisCoordinator redis) {
        this.upstream = props.gateway().baseUrl().trim().replaceAll("/+$", "");
        this.apiKey = props.gateway().apiKey().trim();
        this.allowedAddress = allowedAddress == null ? "" : allowedAddress.trim();
        this.timeout = props.gateway().readTimeout();
        this.http = HttpClient.newBuilder().connectTimeout(props.gateway().connectTimeout()).build();
        this.redis = redis;
    }

    @PostMapping(value = "/chat/completions", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> chat(@RequestBody String body, HttpServletRequest request) {
        if (allowedAddress.isEmpty() || !allowedAddress.equals(request.getRemoteAddr()))
            throw new AppException(ErrorCode.FORBIDDEN, "Hermes LLM proxy từ chối địa chỉ gọi");
        redis.requirePermit("hermes-llm", request.getRemoteAddr(), 30, Duration.ofMinutes(1));
        if (upstream.isEmpty()) throw new AppException(ErrorCode.LLM_UNAVAILABLE, "Chưa cấu hình NINEROUTER_URL");
        try {
            HttpRequest.Builder out = HttpRequest.newBuilder(URI.create(upstream + "/v1/chat/completions"))
                    .timeout(timeout).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body));
            if (!apiKey.isEmpty()) out.header("Authorization", "Bearer " + apiKey);
            HttpResponse<String> response = http.send(out.build(), HttpResponse.BodyHandlers.ofString());
            return ResponseEntity.status(response.statusCode()).contentType(MediaType.APPLICATION_JSON).body(response.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AppException(ErrorCode.LLM_UNAVAILABLE, "Bị ngắt khi gọi 9Router", null, e);
        } catch (Exception e) {
            throw new AppException(ErrorCode.LLM_UNAVAILABLE, "Không kết nối được 9Router", null, e);
        }
    }
}
