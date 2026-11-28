package com.agentoffice.service.task;

import com.agentoffice.client.hermes.HermesBotClient;
import com.agentoffice.domain.task.AgentRunner;
import com.agentoffice.domain.task.RunResult;
import com.agentoffice.domain.task.TaskContext;
import com.agentoffice.entity.agent.Agent;
import com.agentoffice.exception.AppException;
import com.agentoffice.exception.ErrorCode;
import com.agentoffice.exception.NotFoundException;
import com.agentoffice.repository.agent.AgentRepository;
import com.agentoffice.service.usage.HermesUsageRecorder;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Chạy task bằng đúng bot Hermes của agent (agent.hermes_profile), nên model, SOUL, skill, plugin của bot có tác dụng thật.
 * hermes_admin.py chạy một lượt `hermes -p <bot> --oneshot` rồi trả kết quả; runner hỏi trạng thái định kỳ.
 * Bật bằng agentoffice.runner.type=hermes.
 * Chế độ này bỏ qua phê duyệt của Hermes, nên hermes_admin.py chỉ cấp toolset không đụng tới máy (xem HERMES_RUN_TOOLSETS);
 * tool có rủi ro phải đi qua ToolGateway của BE, chưa nối vào runner này.
 * Chi phí: bot gọi model cloud qua 9Router, không qua MeteredLlmClient. Khi run kết thúc, HermesUsageRecorder ghi usage_record
 * (theo agent/task/goal/dự án/phòng ban) và cộng vào ngân sách. ponytail: chỉ cộng sau khi chạy xong nên chưa CHẶN trước được.
 */
@Component
@ConditionalOnProperty(name = "agentoffice.runner.type", havingValue = "hermes")
public class HermesAgentRunner implements AgentRunner {
    private static final Logger log = LoggerFactory.getLogger(HermesAgentRunner.class);
    private static final int MAX_POLL_FAILURES = 5;

    /** Bot có tên bắt đầu bằng tiền tố này đọc văn bản thành audio bằng code (hermes_admin /pipelines/tts), không chạy LLM. Để trống thì tắt. */
    @Value("${agentoffice.runner.tts-bot-prefix:long-tieng-tts}")
    private String ttsBotPrefix = "long-tieng-tts";

    private final HermesBotClient hermes;
    private final AgentRepository agents;
    private final HermesUsageRecorder usage;
    private final long pollMs;
    private final Duration maxWait;

    public HermesAgentRunner(HermesBotClient hermes, AgentRepository agents, HermesUsageRecorder usage,
                             @Value("${agentoffice.runner.poll-ms:2000}") long pollMs,
                             @Value("${agentoffice.runner.max-wait-seconds:7200}") long maxWaitSeconds) {
        this.hermes = hermes;
        this.agents = agents;
        this.usage = usage;
        this.pollMs = pollMs;
        this.maxWait = Duration.ofSeconds(maxWaitSeconds);
    }

    @Override
    public RunResult run(TaskContext ctx) {
        if (!hermes.configured()) return RunResult.failed("Chưa cấu hình HERMES_ADMIN_URL / HERMES_ADMIN_KEY");
        String bot = agents.findById(ctx.agentId()).map(Agent::getHermesProfile).orElse(null);
        if (bot == null) return RunResult.failed("Agent chưa có bot trên Hermes, hãy đồng bộ trước");
        if (ctx.cancelRequested().getAsBoolean()) return RunResult.cancelled();
        // Cùng lượt thử thì cùng runId: BE restart giữa chừng sẽ theo dõi tiếp run cũ, không chạy trùng
        String runId = ctx.taskId() + "-" + ctx.attempts();
        log.info("giao run {} cho bot Hermes '{}' (lượt thử {})", runId, bot, ctx.attempts());
        try {
            if (isTtsBot(bot)) {
                Tts t = tts(ctx.input());
                if (t.text().isEmpty()) return RunResult.failed("Task lồng tiếng cần văn bản trong input (dòng đầu có thể là \"lang: vi\")");
                hermes.startTts(runId, t.lang(), t.text());
            } else {
                hermes.startRun(bot, runId, prompt(ctx.title(), ctx.input()));
            }
        } catch (NotFoundException e) {
            return RunResult.failed("Bot '" + bot + "' không còn trên Hermes");
        } catch (AppException e) {
            if (e.code() == ErrorCode.VALIDATION) return RunResult.failed(e.getMessage());
            return RunResult.retryable(e.getMessage());
        }
        return follow(runId, ctx);
    }

    private RunResult follow(String runId, TaskContext ctx) {
        long startedAt = System.nanoTime();
        long deadline = startedAt + maxWait.toNanos();
        int failures = 0;
        String lastStatus = null;
        while (true) {
            try {
                Thread.sleep(pollMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                stop(runId);
                return RunResult.retryable("interrupted");
            }
            if (ctx.cancelRequested().getAsBoolean()) {
                stop(runId);
                return RunResult.cancelled();
            }
            if (System.nanoTime() > deadline) {
                stop(runId);
                return RunResult.retryable("Quá " + maxWait.toSeconds() + " giây chưa có kết quả từ Hermes");
            }
            JsonNode run;
            try {
                run = hermes.run(runId);
                failures = 0;
            } catch (NotFoundException e) {
                return RunResult.retryable("Máy Hermes không còn run này (dịch vụ vừa khởi động lại)");
            } catch (AppException e) {
                log.warn("hỏi trạng thái run {} lỗi ({}/{}): {}", runId, failures + 1, MAX_POLL_FAILURES, e.getMessage());
                if (++failures >= MAX_POLL_FAILURES) return RunResult.retryable(e.getMessage());
                continue;
            }
            String status = run.path("status").asText("");
            if (!status.equals(lastStatus)) {
                log.debug("run {} trạng thái {}", runId, status);   // chỉ log khi đổi, không log mỗi lần hỏi
                lastStatus = status;
            }
            RunResult done = result(run);
            if (done != null) {
                long elapsed = System.nanoTime() - startedAt;
                log.info("run {} kết thúc: {} sau {} giây", runId, status, elapsed / 1_000_000_000);
                usage.record(ctx, runId, run, elapsed / 1_000_000);      // tiền đã tiêu dù run lỗi/timeout: vẫn ghi
                return done;
            }
        }
    }

    /** @return null nếu run còn chạy. */
    private static RunResult result(JsonNode run) {
        String error = run.path("error").asText("Hermes báo lỗi");
        return switch (run.path("status").asText("")) {
            case "succeeded" -> RunResult.succeeded(run.path("output").asText(""), run.path("tokens").asLong(0));
            case "failed" -> RunResult.retryable(error);   // thường do model/Ollama tạm thời
            case "timeout" -> RunResult.failed(error);     // chạy lại sẽ lại tốn nguyên khoảng đó
            case "cancelled" -> RunResult.cancelled();
            default -> null;
        };
    }

    private void stop(String runId) {
        try {
            hermes.stopRun(runId);
        } catch (AppException e) {
            log.warn("Không dừng được run {} trên Hermes: {}", runId, e.getMessage());
        }
    }

    private boolean isTtsBot(String bot) { return !ttsBotPrefix.isBlank() && bot.startsWith(ttsBotPrefix); }

    record Tts(String lang, String text) {}

    private static final java.util.regex.Pattern LANG_LINE =
            java.util.regex.Pattern.compile("^lang:\\s*([a-z]{2,3})[ \\t]*(\\r?\\n|$)", java.util.regex.Pattern.CASE_INSENSITIVE);

    /** Đầu vào task lồng tiếng: dòng đầu có thể là "lang: vi" (mặc định vi), phần còn lại là văn bản cần đọc. */
    static Tts tts(String input) {
        String in = input == null ? "" : input.strip();
        String lang = "vi";
        java.util.regex.Matcher m = LANG_LINE.matcher(in);
        if (m.find()) {
            lang = m.group(1).toLowerCase(java.util.Locale.ROOT);
            in = in.substring(m.end()).strip();
        }
        return new Tts(lang, in);
    }

    static String prompt(String title, String input) {
        String in = input == null ? "" : input.strip();
        return in.isEmpty() ? title : title + "\n\n" + in;
    }
}
