package com.agentoffice.controller.notification;

import com.agentoffice.service.notification.DailyReportService;
import java.util.Map;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Tạo báo cáo tiến độ ngay, ngoài lịch 8h và 17h. Chạy nền: kết quả hiện ở chuông. */
@RestController
@RequestMapping({"/api", "/api/fe"})
public class DailyReportController {
    private final DailyReportService service;

    public DailyReportController(DailyReportService service) { this.service = service; }

    @PostMapping("/reports/run")
    public Map<String, Boolean> run() {
        service.start();
        return Map.of("started", true);
    }
}
