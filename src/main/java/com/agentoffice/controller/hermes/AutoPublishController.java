package com.agentoffice.controller.hermes;

import com.agentoffice.service.hermes.AutoPublishService;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.web.bind.annotation.*;

/** Nút "Bật/Tắt đăng kênh tự động" trong Thư mục trên máy Windows: chuyển lệnh sang app Profile YTB. */
@RestController
@RequestMapping({"/api/hermes/auto-publish", "/api/fe/hermes/auto-publish"})
public class AutoPublishController {
    private final AutoPublishService service;

    public AutoPublishController(AutoPublishService service) { this.service = service; }

    @GetMapping
    public JsonNode status() { return service.status(); }

    /** Body: {count, startDate "YYYY-MM-DD"}. */
    @PostMapping("/on")
    public JsonNode on(@RequestBody AutoPublishService.Request body) { return service.on(body); }

    @PostMapping("/off")
    public JsonNode off() { return service.off(); }
}
