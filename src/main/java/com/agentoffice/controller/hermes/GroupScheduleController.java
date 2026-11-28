package com.agentoffice.controller.hermes;

import com.agentoffice.service.hermes.GroupScheduleService;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.web.bind.annotation.*;

/** Trang Nhóm & Lịch: chọn thư mục (nhóm) trong app Profile YTB rồi cho cả nhóm tự chạy lần lượt từng Chrome theo giờ. */
@RestController
@RequestMapping({"/api/hermes/groups", "/api/fe/hermes/groups"})
public class GroupScheduleController {
    private final GroupScheduleService service;

    public GroupScheduleController(GroupScheduleService service) { this.service = service; }

    @GetMapping
    public JsonNode groups() { return service.groups(); }

    @GetMapping("/schedules")
    public JsonNode schedules() { return service.schedules(); }

    @PostMapping("/schedules")
    public JsonNode create(@RequestBody GroupScheduleService.Request body) { return service.create(body); }

    @PostMapping("/schedules/{task}/run")
    public JsonNode run(@PathVariable String task) { return service.runNow(task); }

    @GetMapping("/schedules/{task}/status")
    public JsonNode status(@PathVariable String task) { return service.status(task); }

    @DeleteMapping("/schedules/{task}")
    public JsonNode delete(@PathVariable String task) { return service.delete(task); }
}
