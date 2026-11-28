package com.agentoffice.service.hermes;

import com.agentoffice.client.profileytb.ProfileYtbClient;
import com.agentoffice.exception.AppException;
import com.agentoffice.exception.ErrorCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Lịch tự động theo nhóm (thư mục) của app Profile YTB: tới giờ app tự chạy lần lượt từng Chrome trong nhóm.
 * Lịch nằm trong app nên vẫn chạy khi BE tắt; BE chỉ tạo, xem, chạy ngay và xoá.
 */
@Service
public class GroupScheduleService {
    public record Request(String group, String action, String schedule, String at, Integer intervalMinutes,
                          Integer delaySeconds, Integer count, String visibility) {}

    private static final Logger log = LoggerFactory.getLogger(GroupScheduleService.class);
    private static final Set<String> ACTIONS = Set.of("publish", "upload");
    private static final Set<String> SCHEDULES = Set.of("daily", "once", "interval");
    private static final Set<String> VISIBILITY = Set.of("public", "unlisted", "private");
    static final int MAX_COUNT = 20;
    static final int MAX_DELAY = 3600;
    static final int MAX_INTERVAL = 7 * 24 * 60;

    private final ProfileYtbClient tool;

    public GroupScheduleService(ProfileYtbClient tool) { this.tool = tool; }

    /** {groups: [{group, count, profiles[]}], ungrouped: []}: các thư mục để FE cho chọn. */
    public JsonNode groups() { return tool.call("list_groups", null); }

    /** Chỉ các tác vụ có lịch của nhóm; tác vụ chạy một lần bấm tay (immediate) không phải "lịch". */
    public JsonNode schedules() {
        ArrayNode out = tool.args().arrayNode();
        for (JsonNode t : tool.call("list_tasks", null)) {
            if (!"immediate".equals(t.path("schedule").asText()) && t.path("target").asText().startsWith("group:")) out.add(t);
        }
        return out;
    }

    public JsonNode create(Request r) {
        validate(r);
        ObjectNode args = tool.args().put("group", r.group().trim()).put("action", r.action()).put("schedule", r.schedule());
        if (r.at() != null) args.put("at", r.at());
        if (r.intervalMinutes() != null) args.put("interval_minutes", r.intervalMinutes());
        if (r.delaySeconds() != null) args.put("delay_seconds", r.delaySeconds());
        if (r.count() != null) args.put("count", r.count());
        if (r.visibility() != null && !r.visibility().isBlank()) args.put("visibility", r.visibility());
        JsonNode result = tool.call("schedule_group", args);
        log.info("Tạo lịch {} {} cho nhóm '{}' -> {}", r.action(), r.schedule(), r.group(), result.path("task_id").asText());
        return result;
    }

    public JsonNode runNow(String task) { return tool.call("run_task", tool.args().put("task", requireTask(task))); }

    public JsonNode status(String task) { return tool.call("status", tool.args().put("task", requireTask(task))); }

    public JsonNode delete(String task) {
        JsonNode result = tool.call("unschedule", tool.args().put("task", requireTask(task)));
        log.warn("Xoá lịch nhóm {}", task);
        return result;
    }

    static String requireTask(String task) {
        if (task == null || task.isBlank() || task.length() > 120) throw bad("Thiếu mã lịch");
        return task.trim();
    }

    static void validate(Request r) {
        if (r.group() == null || r.group().isBlank() || r.group().length() > 120) throw bad("Chưa chọn nhóm");
        if (r.action() == null || !ACTIONS.contains(r.action())) throw bad("action phải là publish hoặc upload");
        if (r.schedule() == null || !SCHEDULES.contains(r.schedule())) throw bad("schedule phải là daily, once hoặc interval");
        switch (r.schedule()) {
            case "daily" -> {
                try { LocalTime.parse(String.valueOf(r.at())); }
                catch (DateTimeParseException e) { throw bad("Giờ chạy hằng ngày dạng HH:MM, ví dụ 08:30"); }
            }
            case "once" -> {
                try {
                    if (!LocalDateTime.parse(String.valueOf(r.at())).isAfter(LocalDateTime.now())) throw bad("Giờ chạy đã qua");
                } catch (DateTimeParseException e) { throw bad("Giờ chạy một lần dạng YYYY-MM-DDTHH:MM"); }
            }
            default -> {
                if (r.intervalMinutes() == null || r.intervalMinutes() < 1 || r.intervalMinutes() > MAX_INTERVAL)
                    throw bad("Lặp mỗi N phút, N từ 1 đến " + MAX_INTERVAL);
            }
        }
        if (r.delaySeconds() != null && (r.delaySeconds() < 0 || r.delaySeconds() > MAX_DELAY)) throw bad("Nghỉ giữa hai Chrome từ 0 đến " + MAX_DELAY + " giây");
        if (r.count() != null && (r.count() < 1 || r.count() > MAX_COUNT)) throw bad("Số video mỗi kênh từ 1 đến " + MAX_COUNT);
        if (r.visibility() != null && !r.visibility().isBlank() && !VISIBILITY.contains(r.visibility())) throw bad("visibility không hợp lệ");
    }

    private static AppException bad(String message) { return new AppException(ErrorCode.VALIDATION, message); }
}
