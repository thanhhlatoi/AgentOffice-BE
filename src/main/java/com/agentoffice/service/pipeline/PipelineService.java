package com.agentoffice.service.pipeline;

import com.agentoffice.domain.task.NewTask;
import com.agentoffice.domain.task.Priority;
import com.agentoffice.domain.task.TaskFinished;
import com.agentoffice.domain.task.TaskStatus;
import com.agentoffice.entity.task.Task;
import com.agentoffice.exception.UnprocessableException;
import com.agentoffice.repository.agent.AgentRepository;
import com.agentoffice.repository.task.TaskRepository;
import com.agentoffice.service.task.TaskService;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Chuỗi agent tự nối. Task xong thì BE tạo task kế tiếp và chuyển kết quả làm đầu vào:
 * Biên kịch -> Kiểm duyệt Claude -> Dịch thuật (EN, ES, DE song song) -> Lồng tiếng TTS (mỗi ngôn ngữ một task).
 * Kiểm duyệt từ chối thì trả về Biên kịch sửa (Biên kịch vừa viết vừa sửa, không còn Biên tập riêng), tối đa agentoffice.pipeline.max-revisions lần rồi dừng và báo vào chuông.
 * Listener chạy cùng transaction với việc kết thúc task gốc nên lỗi ở đây không được ném ra: chỉ ghi log và báo chuông.
 */
@Service
public class PipelineService {
    static final int WRITE = 0, REVIEW = 1, TRANSLATE = 2, VOICE = 3;
    static final Map<String, String> LANGS = new LinkedHashMap<>();

    static {
        LANGS.put("EN", "tiếng Anh");
        LANGS.put("ES", "tiếng Tây Ban Nha");
        LANGS.put("DE", "tiếng Đức");
    }

    private static final Logger log = LoggerFactory.getLogger(PipelineService.class);
    private static final String SELECT = "SELECT run_id, step, lang, revision, source_task_id, title FROM pipeline_task WHERE task_id = ?";

    record Step(UUID runId, int step, String lang, int revision, UUID sourceTaskId, String title) {}

    private final JdbcTemplate jdbc;
    private final TaskService tasks;
    private final TaskRepository taskRepo;
    private final AgentRepository agents;
    private final boolean enabled;
    private final int maxRevisions;
    private final String writer, reviewer, translator, voice;

    public PipelineService(JdbcTemplate jdbc, TaskService tasks, TaskRepository taskRepo, AgentRepository agents,
                           @Value("${agentoffice.pipeline.enabled:true}") boolean enabled,
                           @Value("${agentoffice.pipeline.max-revisions:2}") int maxRevisions,
                           @Value("${agentoffice.pipeline.writer:Biên kịch}") String writer,
                           @Value("${agentoffice.pipeline.reviewer:Kiểm duyệt Claude}") String reviewer,
                           @Value("${agentoffice.pipeline.translator:Dịch thuật}") String translator,
                           @Value("${agentoffice.pipeline.voice:Lồng tiếng TTS}") String voice) {
        this.jdbc = jdbc;
        this.tasks = tasks;
        this.taskRepo = taskRepo;
        this.agents = agents;
        this.enabled = enabled;
        this.maxRevisions = maxRevisions;
        this.writer = writer;
        this.reviewer = reviewer;
        this.translator = translator;
        this.voice = voice;
    }

    /** Bắt đầu một chuỗi: giao việc đầu tiên cho Biên kịch. Trả runId để theo dõi các task của chuỗi. */
    public UUID start(String title, String brief) {
        if (!enabled) throw new UnprocessableException("Pipeline đang tắt (PIPELINE=false)");
        UUID runId = UUID.randomUUID();
        create(new Step(runId, WRITE, null, 0, null, title), writer, writePrompt(title, brief));
        return runId;
    }

    @EventListener
    @Order(3)
    public void onFinished(TaskFinished e) {
        if (!enabled || (e.status() != TaskStatus.SUCCEEDED && e.status() != TaskStatus.FAILED)) return;
        Step s = step(e.taskId());
        if (s == null) return;
        try {
            if (e.status() == TaskStatus.FAILED) {
                notify(s.runId(), "pipeline.failed", "WARN", "Chuỗi dừng: " + label(s) + " lỗi",
                        s.title() + "\nBước \"" + label(s) + "\" bị lỗi, chuỗi dừng ở đây.", "fail:" + e.taskId());
                return;
            }
            String result = taskRepo.findById(e.taskId()).map(Task::getResult).orElse("");
            switch (s.step()) {
                case WRITE -> create(new Step(s.runId(), REVIEW, null, s.revision(), e.taskId(), s.title()), reviewer, reviewPrompt(result));
                case REVIEW -> afterReview(s, e.taskId(), result);
                case TRANSLATE -> create(new Step(s.runId(), VOICE, s.lang(), s.revision(), e.taskId(), s.title()), voice, voicePrompt(s.lang(), result));
                default -> afterVoice(s);
            }
        } catch (RuntimeException ex) {
            log.error("Pipeline {} không nối được bước sau {}", s.runId(), label(s), ex);
            notify(s.runId(), "pipeline.failed", "WARN", "Chuỗi dừng sau bước " + label(s),
                    s.title() + "\nKhông tạo được task kế tiếp: " + ex.getMessage(), "link:" + e.taskId());
        }
    }

    private void afterReview(Step review, UUID reviewTask, String verdict) {
        Step write = step(review.sourceTaskId());
        String script = taskRepo.findById(review.sourceTaskId()).map(Task::getResult).orElse("");
        if (approved(verdict)) {
            for (String lang : LANGS.keySet())
                create(new Step(review.runId(), TRANSLATE, lang, review.revision(), review.sourceTaskId(), review.title()), translator, translatePrompt(lang, script));
            return;
        }
        int revision = write == null ? review.revision() : write.revision();
        if (revision >= maxRevisions) {
            notify(review.runId(), "pipeline.rejected", "WARN", "Kiểm duyệt từ chối sau " + maxRevisions + " lần sửa",
                    review.title() + "\nCần chủ quyết định.\nÝ kiến kiểm duyệt:\n" + verdict, "rejected:" + reviewTask);
            return;
        }
        create(new Step(review.runId(), WRITE, null, revision + 1, reviewTask, review.title()), writer, rewritePrompt(script, verdict));
    }

    private void afterVoice(Step s) {
        List<UUID> voices = jdbc.queryForList("SELECT task_id FROM pipeline_task WHERE run_id = ? AND step = ?", UUID.class, s.runId(), VOICE);
        boolean allDone = voices.size() == LANGS.size() && voices.stream()
                .allMatch(id -> taskRepo.findById(id).map(t -> t.getStatus() == TaskStatus.SUCCEEDED).orElse(false));
        if (allDone) notify(s.runId(), "pipeline.done", "SUCCESS", "Xong: " + s.title(),
                "Đã biên tập, kiểm duyệt, dịch " + String.join("/", LANGS.keySet()) + " và lồng tiếng xong.", "done");
    }

    private Step step(UUID taskId) {
        if (taskId == null) return null;
        List<Step> rows = jdbc.query(SELECT, (r, i) -> new Step(r.getObject("run_id", UUID.class), r.getInt("step"), r.getString("lang"),
                r.getInt("revision"), r.getObject("source_task_id", UUID.class), r.getString("title")), taskId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private void create(Step s, String agentName, String input) {
        UUID agentId = agents.findFirstByNameAndArchivedAtIsNull(agentName).orElseThrow(
                () -> new UnprocessableException("Không thấy agent \"" + agentName + "\"")).getId();
        Task t = tasks.create(new NewTask(null, null, agentId, "pipeline", label(s) + ": " + s.title(), input, Priority.NORMAL, 0));
        jdbc.update("INSERT INTO pipeline_task(task_id, run_id, step, lang, revision, source_task_id, title) VALUES (?, ?, ?, ?, ?, ?, ?)",
                t.getId(), s.runId(), s.step(), s.lang(), s.revision(), s.sourceTaskId(), s.title());
        tasks.settle(t.getId());
    }

    private void notify(UUID runId, String type, String level, String title, String body, String key) {
        jdbc.update("""
                INSERT INTO notification (type, title, body, dedupe_key, channel, status, level, sent_at)
                VALUES (?, ?, ?, ?, 'IN_APP', 'SENT', ?, now()) ON CONFLICT DO NOTHING""", type, title, body, "pipeline:" + runId + ":" + key, level);
    }

    static String label(Step s) {
        return switch (s.step()) {
            case WRITE -> s.revision() == 0 ? "Biên kịch" : "Biên kịch (sửa lần " + s.revision() + ")";
            case REVIEW -> "Kiểm duyệt";
            case TRANSLATE -> "Dịch " + s.lang();
            default -> "Lồng tiếng " + s.lang();
        };
    }

    /** Chỉ duyệt khi dòng đầu nêu rõ DUYỆT; mơ hồ hoặc trống coi là từ chối để cổng kiểm duyệt không bị lọt. */
    static boolean approved(String review) {
        if (review == null) return false;
        String first = review.strip().lines().findFirst().orElse("").toUpperCase();
        if (first.contains("TỪ CHỐI") || first.contains("TU CHOI") || first.contains("KHÔNG DUYỆT") || first.contains("REJECT")) return false;
        return first.contains("DUYỆT") || first.contains("DUYET") || first.contains("APPROVE");
    }

    static String writePrompt(String title, String brief) {
        return "Viết kịch bản cho chủ đề: " + title + (brief == null || brief.isBlank() ? "" : "\n\nYêu cầu:\n" + brief.strip())
                + "\n\nChỉ trả về nội dung kịch bản, không giải thích thêm.";
    }

    static String rewritePrompt(String script, String review) {
        return "Kiểm duyệt đã từ chối kịch bản dưới đây. Hãy sửa theo đúng ý kiến, chỉ trả về kịch bản mới.\n\nKịch bản hiện tại:\n"
                + script + "\n\nÝ kiến kiểm duyệt:\n" + review;
    }

    static String reviewPrompt(String script) {
        // Tiêu chí và định dạng trả lời nằm trong SOUL của Kiểm duyệt (checklist C1-C7): ở đây không đặt thêm tiêu chí.
        return "Kiểm duyệt kịch bản dưới đây theo checklist của bạn.\n\nKịch bản:\n" + script;
    }

    static String translatePrompt(String lang, String script) {
        return "Dịch kịch bản sau sang " + LANGS.get(lang) + ", giữ nguyên ý, giọng điệu và bố cục. GIỮ NGUYÊN từng dòng thẻ như [pause 1.5], [tên_giọng] và [sfx tên ...] "
                + "(không dịch, không bỏ, không đổi tên) cùng các chú thích <!-- -->. Chỉ trả về bản dịch.\n\n" + script;
    }

    static String voicePrompt(String lang, String text) {
        // Định dạng máy đọc: dòng đầu "lang: <mã>", phần còn lại là văn bản đọc nguyên văn (HermesAgentRunner.tts bóc dòng này, KHÔNG đọc lời hướng dẫn)
        return "lang: " + lang.toLowerCase(java.util.Locale.ROOT) + "\n" + text;
    }
}
