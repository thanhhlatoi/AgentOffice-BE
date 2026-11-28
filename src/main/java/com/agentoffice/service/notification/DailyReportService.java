package com.agentoffice.service.notification;

import com.agentoffice.client.hermes.HermesBotClient;
import com.agentoffice.client.profileytb.ProfileYtbClient;
import com.agentoffice.exception.AppException;
import com.agentoffice.exception.ErrorCode;
import com.agentoffice.util.LogContext;
import com.agentoffice.service.redis.RedisCoordinator;
import com.fasterxml.jackson.databind.JsonNode;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Báo cáo tiến độ 8h và 17h: BE gom số liệu thật từ DB, bot báo cáo (Biên tập trưởng) chỉ viết lại cho dễ đọc, rồi lưu vào
 * chuông dashboard. AI lỗi thì lưu số liệu thô để không mất báo cáo. Không có hoạt động thì lưu một dòng, không gọi AI.
 * Chạy ở virtual thread: gọi AI mất vài phút, không được chặn luồng @Scheduled dùng chung.
 */
@Service
public class DailyReportService {
    public record AgentRow(String agent, int done, int failed, int open) {}

    public record TaskRow(String agent, String title, String status, String error) {}

    public record Facts(List<AgentRow> agents, List<TaskRow> tasks) {
        boolean isEmpty() { return agents.isEmpty(); }
    }

    static final String TYPE = "report.daily";
    private static final String PUBLISH = "Công khai video";
    private static final Logger log = LoggerFactory.getLogger(DailyReportService.class);
    private static final ZoneId ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("HH'h' dd/MM").withZone(ZONE);
    private static final String LAST_KEY = "report_last_at";
    private static final int MAX_TASKS = 40;
    private static final int MAX_PUBLISH = 60;
    private static final Duration MAX_WAIT = Duration.ofMinutes(20);

    private final JdbcTemplate jdbc;
    private final HermesBotClient hermes;
    private final boolean enabled;
    private final String bot;
    private final long pollMs;
    private final AtomicBoolean running = new AtomicBoolean();
    private final RedisCoordinator redis;
    private final ProfileYtbClient ytb;

    @Autowired
    public DailyReportService(JdbcTemplate jdbc, HermesBotClient hermes,
                               @Value("${agentoffice.report.enabled:false}") boolean enabled,
                               @Value("${agentoffice.report.bot:}") String bot,
                               @Value("${agentoffice.report.poll-ms:5000}") long pollMs,
                               RedisCoordinator redis, ProfileYtbClient ytb) {
        this.jdbc = jdbc;
        this.hermes = hermes;
        this.enabled = enabled;
        this.bot = bot.trim();
        this.pollMs = pollMs;
        this.redis = redis;
        this.ytb = ytb;
    }

    DailyReportService(JdbcTemplate jdbc, HermesBotClient hermes, boolean enabled, String bot, long pollMs) {
        this(jdbc, hermes, enabled, bot, pollMs, null, null);
    }

    @Scheduled(cron = "${agentoffice.report.cron:0 0 8,17 * * *}", zone = "Asia/Ho_Chi_Minh")
    void scheduled() {
        if (enabled) start();
    }

    /** Chạy nền. Đang có báo cáo chạy thì báo xung đột, không tạo báo cáo trùng. */
    public void start() {
        if (bot.isEmpty() || !hermes.configured()) throw new AppException(ErrorCode.HERMES_NOT_CONFIGURED, "Chưa đặt HERMES_REPORT_BOT");
        if (!running.compareAndSet(false, true)) throw new AppException(ErrorCode.CONFLICT, "Đang viết báo cáo, đợi xong rồi thử lại");
        RedisCoordinator.Lease lease = null;
        if (redis != null && redis.enabled()) {
            lease = redis.tryLock("daily-report", MAX_WAIT.plusMinutes(5)).orElse(null);
            if (lease == null) {
                running.set(false);
                throw new AppException(ErrorCode.CONFLICT, "Một instance khác đang viết báo cáo");
            }
        }
        RedisCoordinator.Lease held = lease;
        Thread.startVirtualThread(() -> {
            try (LogContext ignored = LogContext.with("requestId", "report-" + Instant.now().getEpochSecond())) {
                log.info("bắt đầu viết báo cáo tiến độ bằng bot {}", bot);
                generate(Instant.now());
                log.info("đã lưu báo cáo tiến độ vào chuông");
            } catch (RuntimeException e) {
                log.error("Không tạo được báo cáo tiến độ", e);
            } finally {
                if (held != null) redis.unlock(held);
                running.set(false);
            }
        });
    }

    void generate(Instant now) {
        Instant since = lastReportAt(now);
        Facts facts = load(since);
        String title = "Báo cáo tiến độ " + STAMP.format(now);
        String text;
        if (facts.isEmpty()) text = "📊 " + title + "\nKhông có hoạt động mới từ lần báo cáo trước.";
        else text = write(title, facts, now);
        deliver(title, text, now);
    }

    private String write(String title, Facts facts, Instant now) {
        String data = renderFacts(facts);
        String runId = "report-" + now.getEpochSecond();
        try {
            hermes.startRun(bot, runId, prompt(title, data));
            long deadline = System.nanoTime() + MAX_WAIT.toNanos();
            while (System.nanoTime() < deadline) {
                Thread.sleep(pollMs);
                JsonNode run = hermes.run(runId);
                String status = run.path("status").asText("");
                if ("succeeded".equals(status) && !run.path("output").asText("").isBlank()) return clean(run.path("output").asText());
                if (List.of("failed", "timeout", "cancelled").contains(status)) break;
            }
        } catch (AppException e) {
            log.warn("Bot báo cáo lỗi, gửi số liệu thô: {}", e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return "📊 " + title + " (AI chưa viết được, đây là số liệu thô)\n" + data;
    }

    private void deliver(String title, String text, Instant now) {
        jdbc.update("""
                INSERT INTO notification (type, title, body, dedupe_key, channel, status, level, sent_at)
                VALUES (?, ?, ?, ?, 'IN_APP', 'SENT', 'INFO', now()) ON CONFLICT DO NOTHING""",
                TYPE, title, text, "report:" + now.getEpochSecond());
        jdbc.update("INSERT INTO system_state(key, value) VALUES (?, ?) ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value", LAST_KEY, now.toString());
    }

    private Instant lastReportAt(Instant now) {
        List<String> last = jdbc.queryForList("SELECT value FROM system_state WHERE key = ?", String.class, LAST_KEY);
        return last.isEmpty() ? now.minus(Duration.ofHours(24)) : Instant.parse(last.get(0));
    }

    /** Task xong trong kỳ và mọi task còn mở. Protected để test thay dữ liệu. */
    protected Facts load(Instant since) {
        Timestamp from = Timestamp.from(since);
        List<AgentRow> agents = jdbc.query("""
                SELECT coalesce(a.name, 'Chưa giao') AS agent,
                       count(*) FILTER (WHERE t.status = 'SUCCEEDED' AND t.finished_at >= ?) AS done,
                       count(*) FILTER (WHERE t.status = 'FAILED' AND t.finished_at >= ?) AS failed,
                       count(*) FILTER (WHERE t.status NOT IN ('SUCCEEDED', 'FAILED', 'CANCELLED')) AS open
                FROM task t LEFT JOIN agent a ON a.id = t.assignee_agent_id
                WHERE t.finished_at >= ? OR t.status NOT IN ('SUCCEEDED', 'FAILED', 'CANCELLED')
                GROUP BY 1 HAVING count(*) FILTER (WHERE t.status <> 'CANCELLED') > 0 ORDER BY 1""",
                (r, i) -> new AgentRow(r.getString("agent"), r.getInt("done"), r.getInt("failed"), r.getInt("open")), from, from, from);
        List<TaskRow> tasks = jdbc.query("""
                SELECT coalesce(a.name, 'Chưa giao') AS agent, t.title, t.status, t.error
                FROM task t LEFT JOIN agent a ON a.id = t.assignee_agent_id
                WHERE t.finished_at >= ? OR t.status NOT IN ('SUCCEEDED', 'FAILED', 'CANCELLED')
                ORDER BY (t.status = 'FAILED') DESC, t.updated_at DESC LIMIT ?""",
                (r, i) -> new TaskRow(r.getString("agent"), r.getString("title"), r.getString("status"), r.getString("error")), from, MAX_TASKS);
        // Công khai video không phải task của BE: lấy từ app Profile YTB, app chưa mở thì dùng thông báo kết quả
        List<TaskRow> published = fromProfileYtb(since);
        if (published == null) published = jdbc.query("""
                SELECT title, level, coalesce(body, '') AS body FROM notification
                WHERE type LIKE 'publish.%' AND created_at >= ? ORDER BY created_at DESC LIMIT 30""",
                (r, i) -> new TaskRow(PUBLISH, r.getString("title"), "SUCCESS".equals(r.getString("level")) ? "SUCCEEDED" : "FAILED", r.getString("body")), from);
        return merge(agents, tasks, published);
    }

    /** Lần chạy công khai trong kỳ, đọc thẳng từ app Profile YTB. Trả null khi app chưa mở để dùng nguồn dự phòng. */
    private List<TaskRow> fromProfileYtb(Instant since) {
        if (ytb == null) return null;
        try {
            List<TaskRow> rows = new ArrayList<>();
            for (JsonNode task : ytb.call("list_tasks", null)) {
                if (!"PUBLISH_YOUTUBE".equals(task.path("action").asText())) continue;
                for (JsonNode run : ytb.call("history", ytb.args().put("task", task.path("id").asText()).put("limit", 100))) {
                    TaskRow row = runRow(run, since);
                    if (row != null) rows.add(row);
                }
            }
            rows.sort((a, b) -> Boolean.compare("FAILED".equals(b.status()), "FAILED".equals(a.status())));
            return rows.size() > MAX_PUBLISH ? new ArrayList<>(rows.subList(0, MAX_PUBLISH)) : rows;
        } catch (AppException | java.time.format.DateTimeParseException e) {
            log.warn("Không đọc được số liệu từ Profile YTB, dùng thông báo kết quả: {}", e.getMessage());
            return null;
        }
    }

    /** Một lần chạy của app: chỉ lấy SUCCESS/FAILED đã kết thúc trong kỳ (bỏ CANCELLED = profile chưa tích AI công khai). */
    static TaskRow runRow(JsonNode run, Instant since) {
        String status = run.path("status").asText("");
        if (!"SUCCESS".equals(status) && !"FAILED".equals(status)) return null;
        String at = run.path("finished_at").asText(run.path("started_at").asText(""));
        if (at.isEmpty() || LocalDateTime.parse(at).atZone(ZoneId.systemDefault()).toInstant().isBefore(since)) return null;
        String result = run.path("result").asText("");
        String error = run.path("error").asText("");
        return new TaskRow(PUBLISH, run.path("profile").asText("?") + (result.isBlank() ? "" : ": " + result),
                "SUCCESS".equals(status) ? "SUCCEEDED" : "FAILED", error);
    }

    static Facts merge(List<AgentRow> agents, List<TaskRow> tasks, List<TaskRow> published) {
        if (published.isEmpty()) return new Facts(agents, tasks);
        int done = (int) published.stream().filter(t -> "SUCCEEDED".equals(t.status())).count();
        List<AgentRow> allAgents = new ArrayList<>(agents);
        allAgents.add(new AgentRow(PUBLISH, done, published.size() - done, 0));
        List<TaskRow> allTasks = new ArrayList<>(published);
        allTasks.addAll(tasks);
        return new Facts(allAgents, allTasks);
    }

    static String renderFacts(Facts f) {
        StringBuilder out = new StringBuilder("Theo agent (xong / lỗi / đang mở):\n");
        for (AgentRow a : f.agents()) out.append("- ").append(a.agent()).append(": ").append(a.done()).append(" / ").append(a.failed()).append(" / ").append(a.open()).append('\n');
        out.append("Danh sách task:\n");
        for (TaskRow t : f.tasks()) {
            out.append("- [").append(t.status()).append("] ").append(t.agent()).append(": ").append(t.title());
            if (t.error() != null && !t.error().isBlank()) out.append(" | lỗi: ").append(t.error().length() > 150 ? t.error().substring(0, 150) : t.error());
            out.append('\n');
        }
        return out.toString();
    }

    /** Model hay bọc khung ``` và giữ mục trống dù đã dặn: xử lý bằng code cho chắc. */
    static String clean(String output) {
        String text = output.strip().replaceAll("(?m)^```.*$", "").replaceAll("\\s*\\(1\\s*[-–]\\s*2 câu\\)", "").strip();
        StringBuilder out = new StringBuilder();
        for (String block : text.split("\\R\\s*\\R")) {
            if (block.contains("Không có dữ liệu")) continue;
            if (out.length() > 0) out.append("\n\n");
            out.append(block.strip());
        }
        return out.toString();
    }

    static String prompt(String title, String data) {
        return """
                Viết %s gửi chủ công ty, tiếng Việt, ngắn gọn, dễ đọc trên điện thoại. Không dùng công cụ nào.
                CHỈ dùng số liệu dưới đây. Không suy đoán, không đánh giá ngoài số liệu (không viết "đúng kế hoạch", "ổn định").
                Dòng Tổng quan chỉ nêu số việc xong, đang mở, lỗi, tối đa 2 câu. Không bọc trong ```, không dùng bảng, không dùng dấu **.
                Đúng khung sau, phần nào không có dữ liệu thì bỏ hẳn phần đó:

                📊 %s
                Tổng quan: ...

                ✅ Đã hoàn thành
                • Agent: việc đã xong

                ⏳ Đang làm và đang chờ
                • Agent: việc đang làm

                ❌ Lỗi cần xử lý
                • Agent: việc lỗi, lý do

                👉 Cần bạn quyết định
                • Việc lỗi hoặc đang chờ duyệt cần xử lý

                Số liệu:
                %s""".formatted(title, title, data);
    }
}
