package com.agentoffice.service.hermes;

import com.agentoffice.client.profileytb.ProfileYtbClient;
import com.agentoffice.exception.AppException;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Clock;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Ghi kết quả từng kênh của chế độ tự động đăng vào bảng thông báo (publish.done / publish.failed), cùng kiểu với đợt
 * công khai bấm tay. Báo cáo 8h/17h của bot Biên tập trưởng (DailyReportService) đọc đúng các dòng này, nên đăng tự động
 * không còn nằm ngoài báo cáo. App Profile YTB mới là bên đăng; BE chỉ đọc trạng thái và ghi lại.
 * Mỗi kênh mỗi lần xong chỉ ghi một dòng (khử trùng theo ngày, kênh, giờ xong), BE hỏi lại bao nhiêu lần cũng không trùng.
 */
@Service
public class AutoPublishReporter {
    private static final Logger log = LoggerFactory.getLogger(AutoPublishReporter.class);
    /** Còn đang chờ hoặc đang chạy: chưa có kết quả để báo. */
    private static final Set<String> PENDING = Set.of("queued", "running");

    private static final ZoneId ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final String DAY_KEY = "auto_publish_report_day";
    /** Tới giờ này mà còn kênh chưa xong thì vẫn báo, vì app xoá kết quả khi sang ngày mới. */
    private static final LocalTime LATEST = LocalTime.of(23, 55);

    private final ProfileYtbClient tool;
    private final JdbcTemplate jdbc;
    private final boolean enabled;
    private final PublishReportTask report;
    private final Clock clock;

    @Autowired
    public AutoPublishReporter(ProfileYtbClient tool, JdbcTemplate jdbc, PublishReportTask report,
                               @Value("${agentoffice.auto-publish.report:true}") boolean enabled) {
        this(tool, jdbc, report, enabled, Clock.system(ZONE));
    }

    AutoPublishReporter(ProfileYtbClient tool, JdbcTemplate jdbc, PublishReportTask report, boolean enabled, Clock clock) {
        this.tool = tool;
        this.jdbc = jdbc;
        this.report = report;
        this.enabled = enabled;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${agentoffice.auto-publish.sync-ms:60000}", initialDelayString = "${agentoffice.auto-publish.sync-ms:60000}")
    void scheduled() {
        if (enabled) sync();
    }

    /** Trả số dòng thông báo mới ghi. App chưa mở thì bỏ qua êm, lần sau hỏi lại. */
    int sync() {
        JsonNode status;
        try {
            status = tool.call("auto_publish_status", null);
        } catch (AppException e) {
            log.debug("Chưa đọc được trạng thái tự động đăng: {}", e.getMessage());
            return 0;
        }
        String day = status.path("day").asText("");
        int written = 0;
        for (JsonNode c : status.path("channels")) {
            String state = c.path("state").asText("");
            String name = c.path("name").asText("");
            String finishedAt = c.path("finishedAt").asText("");
            if (name.isEmpty() || state.isEmpty() || PENDING.contains(state) || finishedAt.isEmpty()) continue;
            ChannelPublishService.Outcome o = new ChannelPublishService.Outcome(state, c.path("ok").asInt(0), c.path("err").asInt(0),
                    c.path("remaining").isNumber() ? c.path("remaining").asInt() : null, c.path("message").isNull() ? null : c.path("message").asText(null));
            boolean ok = "done".equals(state);
            try {
                written += jdbc.update("""
                        INSERT INTO notification (type, title, body, dedupe_key, channel, status, level, sent_at)
                        VALUES (?, ?, ?, ?, 'IN_APP', 'SENT', ?, now()) ON CONFLICT DO NOTHING""",
                        ok ? "publish.done" : "publish.failed", "[Tự động] " + ChannelPublishService.resultTitle(name, o),
                        ChannelPublishService.resultBody(o), "auto-publish:" + day + ":" + name + ":" + finishedAt, ok ? "SUCCESS" : "WARNING");
            } catch (RuntimeException e) {
                log.warn("Không ghi được thông báo tự động đăng kênh {}", name, e);
            }
        }
        if (written > 0) log.info("Ghi {} kết quả tự động đăng vào thông báo", written);
        reportDay(status, day);
        return written;
    }

    /** Mỗi ngày một task tóm tắt cho Biên tập trưởng: khi mọi kênh đã có kết quả, hoặc tới 23:55 mà còn kênh chưa xong. */
    private void reportDay(JsonNode status, String day) {
        JsonNode channels = status.path("channels");
        if (day.isEmpty() || !channels.isArray() || channels.isEmpty()) return;
        List<PublishReportTask.Line> lines = new ArrayList<>();
        boolean pending = false;
        for (JsonNode c : channels) {
            String state = c.path("state").asText("");
            pending |= PENDING.contains(state);
            lines.add(new PublishReportTask.Line(c.path("name").asText(), state, c.path("ok").asInt(0), c.path("err").asInt(0),
                    c.path("message").isNull() ? null : c.path("message").asText(null)));
        }
        if (pending && LocalTime.now(clock).isBefore(LATEST)) return;
        try {
            if (!jdbc.queryForList("SELECT value FROM system_state WHERE key = ? AND value = ?", String.class, DAY_KEY, day).isEmpty()) return;
            if (report.send(null, "Tự động đăng ngày " + day + ": " + lines.size() + " kênh",
                    PublishReportTask.summary("tự động đăng ngày " + day, lines)).isPresent()) {
                jdbc.update("INSERT INTO system_state(key, value) VALUES (?, ?) ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value", DAY_KEY, day);
            }
        } catch (RuntimeException e) {
            log.warn("Không giao được task tóm tắt tự động đăng ngày {}", day, e);
        }
    }
}
