package com.agentoffice.controller.hermes;

import com.agentoffice.exception.AppException;
import com.agentoffice.exception.ErrorCode;
import com.agentoffice.service.hermes.ChromeFolderService;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.web.bind.annotation.*;

/** Cột "Kênh trên máy Windows": thư mục Chrome trong app Profile YTB. Công khai đi đường extension (ChannelPublishController) với danh sách kênh FE lọc từ ô "AI công khai". */
@RestController
@RequestMapping({"/api/hermes/folders", "/api/fe/hermes/folders"})
public class ChromeFolderController {
    private final ChromeFolderService service;

    public ChromeFolderController(ChromeFolderService service) { this.service = service; }

    @GetMapping
    public JsonNode folders() { return service.folders(); }

    /** Body: {group: "Kênh nhạc"}. Mở từng Chrome chưa có Link Studio nên có thể mất vài phút; không đăng gì. */
    @PostMapping("/link")
    public JsonNode link(@RequestBody JsonNode body) {
        if (!body.path("group").isTextual()) throw new AppException(ErrorCode.VALIDATION, "Cần group (chuỗi)");
        return service.link(body.get("group").asText());
    }
}
