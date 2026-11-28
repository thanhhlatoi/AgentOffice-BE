package com.agentoffice.controller.hermes;

import com.agentoffice.exception.AppException;
import com.agentoffice.exception.ErrorCode;
import com.agentoffice.service.hermes.ChannelOverviewService;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.web.bind.annotation.*;

/** Trang Kênh: tình trạng mọi Profile riêng trên các máy. Không qua AI. */
@RestController
@RequestMapping({"/api", "/api/fe"})
public class ChannelOverviewController {
    private final ChannelOverviewService service;

    public ChannelOverviewController(ChannelOverviewService service) { this.service = service; }

    @GetMapping("/hermes/channels/overview")
    public JsonNode overview() { return service.overview(); }

    /** Đọc số nháp lần lượt từng kênh, không đăng. Body: {names?: [...]}; bỏ trống = tất cả. Theo dõi ở overview.check. */
    @PostMapping("/hermes/channels/check")
    public JsonNode check(@RequestBody(required = false) JsonNode body) {
        JsonNode names = body == null ? null : body.get("names");
        if (names != null && !names.isArray()) throw new AppException(ErrorCode.VALIDATION, "names phải là danh sách");
        return service.check(body);
    }
}
