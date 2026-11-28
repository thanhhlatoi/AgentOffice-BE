package com.agentoffice.service.hermes;

import com.agentoffice.client.profileytb.ProfileYtbClient;
import com.agentoffice.exception.AppException;
import com.agentoffice.exception.ErrorCode;
import com.agentoffice.util.LogContext;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Công khai video nháp trên máy Windows qua app Profile YTB (cổng điều khiển loopback, agent=true).
 * App tự áp luật: chỉ profile đã tích "AI công khai"; profile tích Đổi thumbnail/Đổi title được tạo title &
 * thumbnail mới trước rồi mới công khai, profile không tích thì giữ nguyên; chống spam (giờ đăng phải lệch
 * ít nhất 60 phút so với 2 ngày trước). Mỗi lần một job, các kênh chạy lần lượt.
 * ponytail: job chỉ nằm trong RAM, restart BE thì mất trạng thái (app Profile YTB vẫn chạy nốt tác vụ của nó).
 */
@Service
public class ChannelPublishService {
    public record Item(String name, String state, int ok, int err, Integer remaining, String message) {}

    public record Job(String id, String state, int count, Instant startedAt, List<Item> items) {}

    public record Outcome(String state, int ok, int err, Integer remaining, String message) {}

    private static final Logger log = LoggerFactory.getLogger(ChannelPublishService.class);
    private static final String WINDOWS = "win";
    /** Mỗi video tối đa 6 phút, cộng thời gian app chờ máy tạo ảnh (tối đa 30 phút) và mở Chrome. */
    private static final int MINUTES_PER_VIDEO = 6;
    private static final int EXTRA_MINUTES = 35;
    private static final int STATUS_FAILURES_ALLOWED = 6;
    private static final Pattern DONE = Pattern.compile("Xong (\\d+)/(\\d+) video");
    private static final Pattern ERRORS = Pattern.compile(", lỗi (\\d+)");
    private static final Pattern SKIPPED = Pattern.compile(", bỏ qua (\\d+)");
    private static final String SPAM = "Chống spam";

    private final HermesSyncService hermes;
    private final ProfileYtbClient ytb;
    private final JdbcTemplate jdbc;
    private final Duration poll;
    private volatile Job current;
    private volatile PublishReportTask report;

    @Autowired
    public ChannelPublishService(HermesSyncService hermes, ProfileYtbClient ytb, JdbcTemplate jdbc) {
        this(hermes, ytb, jdbc, Duration.ofSeconds(10));
    }

    ChannelPublishService(HermesSyncService hermes, ProfileYtbClient ytb, JdbcTemplate jdbc, Duration poll) {
        this.hermes = hermes;
        this.ytb = ytb;
        this.jdbc = jdbc;
        this.poll = poll;
    }

    /** Không bắt buộc (test không cần): có thì mỗi đợt xong sẽ giao task báo cáo cho Biên tập trưởng. */
    @Autowired(required = false)
    void setReport(PublishReportTask report) { this.report = report; }

    public Job status() { return current; }

    public synchronized Job start(UUID agentId, List<String> names, int count) {
        if (current != null && "running".equals(current.state()))
            throw new AppException(ErrorCode.CONFLICT, "Đang có đợt công khai khác chạy, đợi xong rồi thử lại");
        Map<String, String> links = eligible(hermes.channels(agentId));
        for (String name : names)
            if (!links.containsKey(name))
                throw new AppException(ErrorCode.VALIDATION, "Kênh '" + name + "' không phải Profile riêng có Link Studio trên máy Windows");
        List<Item> items = new ArrayList<>();
        for (String name : names) items.add(new Item(name, "queued", 0, 0, null, null));
        Job job = new Job(UUID.randomUUID().toString(), "running", count, Instant.now(), items);
        current = job;
        Thread.startVirtualThread(() -> runAll(job, agentId));
        return job;
    }

    /** Tên kênh -> Link Studio của các kênh công khai được. */
    static Map<String, String> eligible(JsonNode list) {
        Map<String, String> out = new HashMap<>();
        for (JsonNode c : list.path("channels")) {
            boolean ready = WINDOWS.equals(c.path("machine").asText()) && !c.path("imported").asBoolean(true) && c.path("hasLink").asBoolean();
            if (ready) out.put(c.path("name").asText(), c.path("channelUrl").asText());
        }
        return out;
    }

    private void runAll(Job job, UUID agentId) {
        try (LogContext ignored = LogContext.with("requestId", "publish-" + job.id().substring(0, 8))) {
            log.info("bắt đầu công khai {} kênh, {} video/kênh (qua Profile YTB)", job.items().size(), job.count());
            runItems(job);
            log.info("xong đợt công khai: {}", job.items().stream().map(it -> it.name() + "=" + it.state()).toList());
            reportToEditor(job, agentId);
        }
    }

    /** Giao Biên tập trưởng một task tổng hợp cả đợt (một task mỗi đợt, không phải mỗi kênh). */
    private void reportToEditor(Job job, UUID agentId) {
        PublishReportTask r = report;
        if (r == null) return;
        List<PublishReportTask.Line> lines;
        synchronized (job) {
            lines = job.items().stream().map(i -> new PublishReportTask.Line(i.name(), i.state(), i.ok(), i.err(), i.message())).toList();
        }
        r.send(agentId.toString(), "Kết quả công khai " + lines.size() + " kênh", PublishReportTask.summary("đợt công khai bấm tay", lines));
    }

    private void runItems(Job job) {
        for (int i = 0; i < job.items().size(); i++) {
            String name = job.items().get(i).name();
            log.info("công khai kênh {} ({}/{})", name, i + 1, job.items().size());
            replace(job, i, new Item(name, "running", 0, 0, null, null));
            Outcome o;
            try {
                o = run(name, job.count());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                o = new Outcome("failed", 0, 0, null, "Bị ngắt");
            } catch (RuntimeException e) {
                log.warn("Công khai kênh {} lỗi", name, e);
                o = new Outcome("failed", 0, 0, null, e.getMessage());
            }
            log.info("kênh {} -> {} (ok={}, lỗi={}){}", name, o.state(), o.ok(), o.err(),
                    o.message() == null ? "" : ": " + o.message());
            replace(job, i, new Item(name, o.state(), o.ok(), o.err(), o.remaining(), o.message()));
            notifyResult(job.id(), name, o);
        }
        current = new Job(job.id(), "finished", job.count(), job.startedAt(), job.items());
    }

    /** Công khai không đi qua task nên không có sự kiện: ghi thẳng vào chuông, báo cáo định kỳ đọc từ đây. */
    private void notifyResult(String jobId, String name, Outcome o) {
        boolean ok = "done".equals(o.state());
        try {
            jdbc.update("""
                    INSERT INTO notification (type, title, body, dedupe_key, channel, status, level, sent_at)
                    VALUES (?, ?, ?, ?, 'IN_APP', 'SENT', ?, now()) ON CONFLICT DO NOTHING""",
                    ok ? "publish.done" : "publish.failed", resultTitle(name, o), resultBody(o), "publish:" + jobId + ":" + name, ok ? "SUCCESS" : "WARNING");
        } catch (RuntimeException e) {
            log.warn("Không ghi được thông báo công khai kênh {}", name, e);
        }
    }

    static String resultTitle(String name, Outcome o) {
        return switch (o.state()) {
            case "done" -> "Đã công khai " + o.ok() + " video: " + name;
            case "partial" -> "Công khai một phần: " + name + " (" + o.ok() + " xong, " + o.err() + " lỗi/bỏ qua)";
            case "no-drafts" -> "Hết nháp: " + name;
            default -> "Chưa công khai được: " + name;
        };
    }

    static String resultBody(Outcome o) {
        String left = o.remaining() == null ? "" : "Còn " + o.remaining() + " nháp. ";
        return (left + (o.message() == null ? "" : o.message())).strip();
    }

    private static void replace(Job job, int index, Item item) {
        synchronized (job) { job.items().set(index, item); }
    }

    /** Gửi lệnh publish sang Profile YTB rồi chờ tác vụ của app xong. Protected để test thay kết quả. */
    protected Outcome run(String channel, int count) throws InterruptedException {
        JsonNode started;
        try {
            started = ytb.call("publish", ytb.args().put("profile", channel).put("max_videos", count), true);
        } catch (AppException e) {
            // App từ chối ngay (chưa tích "AI công khai", không tìm thấy profile, app chưa mở...).
            return new Outcome("blocked", 0, 0, null, e.getMessage());
        }
        String taskId = started.path("task_id").asText("");
        if (taskId.isEmpty()) return new Outcome("failed", 0, 0, null, "Profile YTB không trả mã tác vụ");
        Instant deadline = Instant.now().plus(Duration.ofMinutes((long) MINUTES_PER_VIDEO * count + EXTRA_MINUTES));
        int failures = 0;
        JsonNode status = started;
        while (!status.path("finished").asBoolean(false)) {
            if (Instant.now().isAfter(deadline))
                return new Outcome("failed", 0, 0, null, "Quá thời gian chờ, hãy kiểm tra kênh trên YouTube Studio trước khi chạy lại");
            Thread.sleep(poll.toMillis());
            try {
                status = ytb.call("status", ytb.args().put("task", taskId));
                failures = 0;
            } catch (AppException e) {
                if (++failures > STATUS_FAILURES_ALLOWED)
                    return new Outcome("failed", 0, 0, null, "Mất kết nối app Profile YTB: " + e.getMessage());
            }
        }
        return outcome(status);
    }

    /**
     * Đọc kết quả tác vụ của app (một profile = một lần chạy). Kết quả thành công dạng
     * "Xong 2/3 video, bỏ qua 1; Tạo mới trước khi công khai: ...", lỗi nằm ở "error".
     */
    static Outcome outcome(JsonNode status) {
        JsonNode runs = status.path("runs");
        JsonNode run = runs.isArray() && !runs.isEmpty() ? runs.get(runs.size() - 1) : null;
        String result = run == null ? "" : run.path("result").asText("");
        String error = run == null ? status.path("last_error").asText("") : run.path("error").asText("");
        String runStatus = run == null ? status.path("status").asText("") : run.path("status").asText("");
        String text = (result + (error.isBlank() || result.isBlank() ? "" : "; ") + error).strip();
        String message = text.isBlank() ? null : text;
        // CANCELLED: app bỏ qua vì chưa tích "AI công khai"; Chống spam: trùng giờ đăng 2 ngày trước.
        if ("CANCELLED".equals(runStatus) || error.contains(SPAM))
            return new Outcome("blocked", 0, 0, null, message);
        Matcher done = DONE.matcher(text);
        if (!done.find()) return new Outcome("failed", 0, 0, null, message == null ? "Profile YTB không báo kết quả" : message);
        int ok = Integer.parseInt(done.group(1));
        int total = Integer.parseInt(done.group(2));
        int bad = count(ERRORS, text) + count(SKIPPED, text);
        if (total == 0) return new Outcome("no-drafts", 0, 0, null, message);
        if (ok == 0) return new Outcome("failed", 0, bad, null, message);
        return new Outcome(bad > 0 || "FAILED".equals(runStatus) ? "partial" : "done", ok, bad, null, message);
    }

    private static int count(Pattern pattern, String text) {
        Matcher m = pattern.matcher(text);
        return m.find() ? Integer.parseInt(m.group(1)) : 0;
    }
}
