package com.agentoffice.service.hermes;

import com.agentoffice.client.profileytb.ProfileYtbClient;
import com.agentoffice.exception.AppException;
import com.agentoffice.exception.ErrorCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Bật/tắt "tự động đăng" của app Profile YTB. App tự rải giờ ngẫu nhiên trong 00:00-23:59 và tự đăng từng kênh
 * (đã tích "AI công khai"); BE KHÔNG rải giờ hay đăng, chỉ chuyển lệnh sang app và đọc trạng thái về cho FE.
 * Lệnh app: auto_publish_on {count, start_date} | auto_publish_off | auto_publish_status.
 */
@Service
public class AutoPublishService {
    public record Request(Integer count, String startDate) {}

    private static final Logger log = LoggerFactory.getLogger(AutoPublishService.class);
    static final int MAX_COUNT = 20;

    private final ProfileYtbClient tool;

    public AutoPublishService(ProfileYtbClient tool) { this.tool = tool; }

    public JsonNode status() { return shape(tool.call("auto_publish_status", null)); }

    public JsonNode on(Request r) {
        int count = r.count() == null ? 1 : r.count();
        if (count < 1 || count > MAX_COUNT) throw bad("Số video mỗi kênh mỗi ngày từ 1 đến " + MAX_COUNT);
        LocalDate start = parseStart(r.startDate());
        ObjectNode args = tool.args().put("count", count).put("start_date", start.toString());
        // agent=true: app áp chính sách của AI (chỉ profile đã tích "AI công khai", giới hạn video, chống spam).
        JsonNode result = tool.call("auto_publish_on", args, true);
        log.info("Bật tự động đăng từ {}, {} video/kênh/ngày", start, count);
        return shape(result);
    }

    public JsonNode off() {
        JsonNode result = tool.call("auto_publish_off", null);
        log.warn("Tắt tự động đăng");
        return shape(result);
    }

    /** Thiếu ngày thì chạy từ hôm nay; không cho ngày đã qua. */
    static LocalDate parseStart(String s) {
        if (s == null || s.isBlank()) return LocalDate.now();
        LocalDate d;
        try { d = LocalDate.parse(s.trim()); }
        catch (DateTimeParseException e) { throw bad("Ngày bắt đầu dạng YYYY-MM-DD"); }
        if (d.isBefore(LocalDate.now())) throw bad("Ngày bắt đầu đã qua");
        return d;
    }

    /** Đưa kết quả của app về đúng dạng FE đọc: {enabled, startDate, count, channels, nextRunAt, lastRunAt}. */
    JsonNode shape(JsonNode app) {
        ObjectNode out = tool.args();
        out.put("enabled", app.path("enabled").asBoolean(false));
        copy(out, "startDate", app, "start_date");
        copy(out, "count", app, "count");
        // App trả danh sách từng kênh (name, state, ok, err, message, scheduledAt...); FE chỉ cần số kênh, danh sách để ở "items".
        JsonNode channels = app.path("channels");
        if (channels.isArray()) {
            out.put("channels", channels.size());
            out.set("items", channels);
        } else copy(out, "channels", app, "channels");
        copy(out, "nextRunAt", app, "next_run_at");
        copy(out, "lastRunAt", app, "last_run_at");
        out.put("offline", app.path("offline").asBoolean(false));   // app đang chờ mạng, có mạng lại sẽ tự đăng tiếp
        return out;
    }

    private static void copy(ObjectNode out, String to, JsonNode app, String from) {
        JsonNode v = app.path(from);
        if (v.isMissingNode() || v.isNull()) out.putNull(to);
        else out.set(to, v);
    }

    private static AppException bad(String message) { return new AppException(ErrorCode.VALIDATION, message); }
}
