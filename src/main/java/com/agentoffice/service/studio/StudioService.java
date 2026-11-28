package com.agentoffice.service.studio;

import com.agentoffice.dto.fe.StudioDto;
import com.agentoffice.exception.AppException;
import com.agentoffice.exception.ErrorCode;
import com.agentoffice.exception.NotFoundException;
import com.agentoffice.service.agent.AgentService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Agent Studio (FE docs/BE_API_SPEC_PART3.md mục 5, 7, 10): cấu hình ngoài hồ sơ, lịch sử prompt, kiểm tra prompt.
 * Đổi prompt luôn đi qua AgentService.update: đẩy SOUL sang bot Hermes trước, rồi lưu agent + phiên bản trong một giao dịch.
 */
@Service
public class StudioService {
    private static final Logger log = LoggerFactory.getLogger(StudioService.class);
    static final int MIN_PROMPT = 10;
    static final int MAX_AUTO_LOAD = 50;

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final AgentService agents;
    private final PromptVersionService versions;
    private final PromptLinter linter;

    public StudioService(JdbcTemplate jdbc, ObjectMapper mapper, AgentService agents, PromptVersionService versions, PromptLinter linter) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.agents = agents;
        this.versions = versions;
        this.linter = linter;
    }

    // ------------------------------------------------------------------ cấu hình Studio
    /** Liên kết mẫu, ngân sách ngày, chính sách bộ nhớ. Quyền kho tài liệu / bộ nhớ: BE chưa có nên luôn rỗng. */
    @Transactional(readOnly = true)
    public StudioDto.StudioConfig studio(UUID agentId) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT a.template_id, a.template_version, t.version AS latest, a.memory_policy::text AS memory_policy,
                       (SELECT limit_micro_usd FROM budget b WHERE b.scope_type = 'AGENT' AND b.scope_id = a.id AND b.period = 'DAY') AS daily
                FROM agent a LEFT JOIN agent_template t ON t.id = a.template_id
                WHERE a.id = ? AND a.archived_at IS NULL""", agentId);
        if (rows.isEmpty()) throw new NotFoundException("agent", agentId);
        Map<String, Object> r = rows.get(0);
        return new StudioDto.StudioConfig(agentId.toString(), r.get("template_id") == null ? null : r.get("template_id").toString(),
                (Integer) r.get("template_version"), (Integer) r.get("latest"), memoryPolicy((String) r.get("memory_policy")),
                List.of(), List.of(), r.get("daily") == null ? null : ((Number) r.get("daily")).longValue());
    }

    /**
     * Lưu chính sách bộ nhớ. Cấp quyền kho tài liệu / bộ nhớ cho agent thì trả 501: BE chưa có kho nên không có ACL để ghi,
     * nhận rồi bỏ qua sẽ khiến FE tưởng agent đã có quyền. Mục access = NONE (không cấp gì) thì cho qua.
     */
    @Transactional
    public StudioDto.StudioConfig update(UUID agentId, StudioDto.StudioInput in) {
        if (in == null) throw bad("Thiếu cấu hình");
        studio(agentId);                                                   // 404 nếu không có agent
        requireNoAccess(in.collections(), "collectionId", "kho tài liệu");
        requireNoAccess(in.namespaces(), "namespaceId", "bộ nhớ");
        StudioDto.MemoryPolicy p = normalize(in.memoryPolicy());
        jdbc.update("UPDATE agent SET memory_policy = ?::jsonb WHERE id = ?", json(p), agentId);
        log.info("agent {}: chính sách bộ nhớ {}", agentId, p);
        return studio(agentId);
    }

    /** Thiếu trường thì lấy mặc định; autoLoad trong 0..50. */
    public static StudioDto.MemoryPolicy normalize(StudioDto.MemoryPolicy in) {
        StudioDto.MemoryPolicy d = StudioDto.MemoryPolicy.DEFAULT;
        if (in == null) return d;
        int autoLoad = in.autoLoad() == null ? d.autoLoad() : in.autoLoad();
        if (autoLoad < 0 || autoLoad > MAX_AUTO_LOAD) throw bad("Số mục nạp đầu task phải trong khoảng 0–" + MAX_AUTO_LOAD);
        return new StudioDto.MemoryPolicy(or(in.enabled(), d.enabled()), autoLoad, or(in.autoSummarize(), d.autoSummarize()),
                or(in.requireReview(), d.requireReview()));
    }

    private static void requireNoAccess(List<Map<String, Object>> entries, String idKey, String what) {
        if (entries == null) return;
        for (Map<String, Object> e : entries) {
            Object access = e == null ? null : e.get("access");
            if (access == null || "NONE".equals(access)) continue;
            throw new AppException(ErrorCode.NOT_IMPLEMENTED, "BE chưa có " + what + " nên chưa cấp được quyền " + access + " cho " + e.get(idKey),
                    Map.of("reasonCode", "KNOWLEDGE_NOT_AVAILABLE"));
        }
    }

    // ------------------------------------------------------------------ lịch sử prompt
    public List<StudioDto.PromptVersion> versions(UUID agentId) {
        studio(agentId);
        return versions.list(agentId);
    }

    /** Prompt mới = phiên bản mới (kể cả khi nội dung trùng bản trước, vì người dùng chủ động lưu kèm ghi chú). */
    public StudioDto.PromptVersion savePrompt(UUID agentId, StudioDto.PromptInput in) {
        String prompt = in == null || in.prompt() == null ? "" : in.prompt();
        if (prompt.strip().length() < MIN_PROMPT) throw bad("System prompt tối thiểu " + MIN_PROMPT + " ký tự");
        if (prompt.length() > PromptLinter.MAX_LENGTH) throw bad("System prompt tối đa " + PromptLinter.MAX_LENGTH + " ký tự");
        String note = in.note() == null ? "" : in.note().strip();
        if (note.length() > 200) throw bad("Ghi chú tối đa 200 ký tự");
        return write(agentId, prompt, note);
    }

    /** Khôi phục = tạo phiên bản MỚI có nội dung bản cũ; bản cũ giữ nguyên. */
    public StudioDto.PromptVersion restore(UUID agentId, UUID versionId) {
        StudioDto.PromptVersion old = versions.get(agentId, versionId);
        return write(agentId, old.prompt(), "Khôi phục từ v" + old.version());
    }

    private StudioDto.PromptVersion write(UUID agentId, String prompt, String note) {
        agents.update(agentId, null, null, null, new AgentService.Profile(prompt, null, null, null), note);
        StudioDto.PromptVersion v = versions.latest(agentId);
        log.info("agent {}: prompt v{} ({})", agentId, v.version(), note.isEmpty() ? "không ghi chú" : note);
        return v;
    }

    public StudioDto.LintResult lint(StudioDto.LintInput in) { return linter.lint(in == null ? null : in.prompt()); }

    // ------------------------------------------------------------------ tiện ích
    private StudioDto.MemoryPolicy memoryPolicy(String json) {
        if (json == null) return StudioDto.MemoryPolicy.DEFAULT;
        try {
            return normalize(mapper.readValue(json, StudioDto.MemoryPolicy.class));
        } catch (JsonProcessingException | AppException e) {
            log.warn("memory_policy hỏng ({}), dùng mặc định", e.getMessage());
            return StudioDto.MemoryPolicy.DEFAULT;
        }
    }

    private String json(Object o) {
        try {
            return mapper.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean or(Boolean v, boolean d) { return v == null ? d : v; }

    private static AppException bad(String message) { return new AppException(ErrorCode.VALIDATION, message); }
}
