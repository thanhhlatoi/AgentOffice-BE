package com.agentoffice.controller.hermes;

import com.agentoffice.exception.AppException;
import com.agentoffice.exception.ErrorCode;
import com.agentoffice.service.hermes.ChannelPublishService;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.*;
import com.agentoffice.service.redis.RedisCoordinator;
import java.time.Duration;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

/** Công khai video nháp trên máy Windows (tab Kênh). Video công khai không thu hồi trọn vẹn được: FE bắt xác nhận trước khi gọi. */
@RestController
@RequestMapping({"/api", "/api/fe"})
public class ChannelPublishController {
    private static final int MAX_VIDEOS = 20;
    private static final int MAX_CHANNELS = 100;

    private final ChannelPublishService service;
    private final RedisCoordinator redis;

    public ChannelPublishController(ChannelPublishService service, RedisCoordinator redis) { this.service = service; this.redis = redis; }

    /** Body: {names: ["Kênh A", ...], count: 2}. Trả job; theo dõi bằng GET /hermes/publish. */
    @PostMapping("/agents/{id}/hermes/channels/publish")
    public ChannelPublishService.Job publish(@PathVariable UUID id, @RequestHeader(value = "Idempotency-Key", required = false) String idem,
                                             @RequestBody JsonNode body) {
        JsonNode raw = body.path("names");
        if (!raw.isArray() || raw.isEmpty() || raw.size() > MAX_CHANNELS) throw bad("names phải có từ 1 đến " + MAX_CHANNELS + " kênh");
        List<String> names = new ArrayList<>();
        for (JsonNode n : raw) {
            if (!n.isTextual() || n.asText().isBlank() || n.asText().length() > 120) throw bad("Tên kênh không hợp lệ");
            names.add(n.asText());
        }
        JsonNode count = body.path("count");
        if (!count.isInt() || count.asInt() < 1 || count.asInt() > MAX_VIDEOS) throw bad("count từ 1 đến " + MAX_VIDEOS);
        names = new ArrayList<>(new LinkedHashSet<>(names));
        redis.requirePermit("channel-publish", "global", 2, Duration.ofMinutes(1));
        String fingerprint = sha256(id + "|" + count.asInt() + "|" + String.join("\n", names));
        if (!redis.claim("channel-publish", idem, fingerprint, Duration.ofDays(7))) {
            throw new AppException(ErrorCode.CONFLICT, "Yêu cầu công khai này đã được nhận trước đó; xem trạng thái tại /hermes/publish");
        }
        try {
            return service.start(id, names, count.asInt());
        } catch (RuntimeException e) {
            redis.forgetClaim("channel-publish", idem, fingerprint);
            throw e;
        }
    }

    /** Đợt công khai gần nhất; chưa có thì id = null. */
    @GetMapping("/hermes/publish")
    public ChannelPublishService.Job status() {
        ChannelPublishService.Job job = service.status();
        return job != null ? job : new ChannelPublishService.Job(null, "idle", 0, null, List.of());
    }

    private static AppException bad(String msg) { return new AppException(ErrorCode.VALIDATION, msg); }

    private static String sha256(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
