package com.agentoffice.service.hermes;

import com.agentoffice.domain.task.NewTask;
import com.agentoffice.domain.task.Priority;
import com.agentoffice.entity.agent.Agent;
import com.agentoffice.repository.agent.AgentRepository;
import com.agentoffice.service.task.TaskService;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Giao task "báo cáo kết quả đăng" cho Biên tập trưởng (bot đặt ở agentoffice.report.bot) với tư cách agent Lên Lịch YouTube,
 * để Biên tập trưởng tổng hợp và báo lại cho chủ. Task đi qua hàng đợi như mọi task nên có trong danh sách và lịch sử.
 * Lỗi ở đây không bao giờ được làm hỏng việc đăng: chỉ ghi log.
 */
@Service
public class PublishReportTask {
    public record Line(String name, String state, int ok, int err, String message) {}

    private static final Logger log = LoggerFactory.getLogger(PublishReportTask.class);
    private static final String LENLICH_BOT_PREFIX = "len-lich-youtube";
    private static final int MAX_MESSAGE = 200;

    private final AgentRepository agents;
    private final TaskService tasks;
    private final String bot;

    public PublishReportTask(AgentRepository agents, TaskService tasks, @Value("${agentoffice.report.bot:}") String bot) {
        this.agents = agents;
        this.tasks = tasks;
        this.bot = bot == null ? "" : bot.trim();
    }

    /**
     * Tạo và xếp hàng task cho Biên tập trưởng. fromAgent: id agent giao (Lên Lịch YouTube); null thì tự tìm theo bot len-lich-youtube-*.
     * Trả id task, rỗng nếu chưa cấu hình bot, không thấy agent, hoặc tạo lỗi.
     */
    public Optional<UUID> send(String fromAgent, String title, String input) {
        if (bot.isEmpty()) return Optional.empty();
        try {
            Optional<Agent> head = agents.findFirstByHermesProfileAndArchivedAtIsNull(bot);
            if (head.isEmpty()) {
                log.warn("Không thấy agent Biên tập trưởng (bot {}), bỏ qua task báo cáo đăng", bot);
                return Optional.empty();
            }
            String from = fromAgent != null ? fromAgent
                    : agents.findFirstByHermesProfileStartingWithAndArchivedAtIsNull(LENLICH_BOT_PREFIX).map(a -> a.getId().toString()).orElse("SYSTEM");
            var task = tasks.create(new NewTask(null, null, head.get().getId(), from, title, input, Priority.NORMAL, 0));
            return Optional.of(tasks.settle(task.getId()).getId());
        } catch (RuntimeException e) {
            log.warn("Không giao được task báo cáo đăng cho Biên tập trưởng", e);
            return Optional.empty();
        }
    }

    /** Nội dung task: số liệu thật từng kênh + yêu cầu báo lại cho chủ. Chỉ dùng số liệu này, không suy đoán. */
    static String summary(String source, List<Line> lines) {
        long done = lines.stream().filter(l -> "done".equals(l.state())).count();
        StringBuilder out = new StringBuilder("Agent Lên Lịch YouTube báo kết quả đăng video (" + source + ").\n")
                .append("Có ").append(lines.size()).append(" kênh: ").append(done).append(" xong, ").append(lines.size() - done).append(" chưa xong hoặc lỗi.\n\n");
        for (Line l : lines) {
            out.append("- ").append(l.name()).append(": ").append(l.state());
            if (l.ok() > 0) out.append(", đăng ").append(l.ok()).append(" video");
            if (l.err() > 0) out.append(", lỗi/bỏ qua ").append(l.err());
            if (l.message() != null && !l.message().isBlank())
                out.append(" | ").append(l.message().length() > MAX_MESSAGE ? l.message().substring(0, MAX_MESSAGE) : l.message());
            out.append('\n');
        }
        return out.append("\nHãy tóm tắt ngắn gọn cho chủ công ty bằng tiếng Việt: kênh nào đã đăng, kênh nào lỗi và lý do, việc cần chủ quyết định. ")
                .append("Chỉ dùng số liệu trên, không suy đoán, không dùng công cụ nào.").toString();
    }
}
