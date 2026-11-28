package com.agentoffice.service.studio;

import com.agentoffice.dto.fe.StudioDto;
import com.agentoffice.exception.NotFoundException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Lịch sử prompt của agent (bảng prompt_version, chỉ thêm). AgentService gọi record() trong CÙNG giao dịch lưu agent,
 * nên prompt của agent và phiên bản mới nhất không bao giờ lệch nhau.
 */
@Service
public class PromptVersionService {
    /** Không có đăng nhập: mọi thay đổi từ giao diện là của chủ */
    public static final String OWNER = "Chủ";

    private final JdbcTemplate jdbc;

    public PromptVersionService(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    /**
     * Thêm phiên bản mới. always = false thì bỏ qua khi prompt trùng bản mới nhất (sửa hồ sơ mà không đổi prompt).
     * Khoá dòng agent để hai lần lưu cùng lúc không lấy trùng số phiên bản.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void record(UUID agentId, String prompt, String note, boolean always) {
        if (prompt == null || prompt.isBlank()) return;
        jdbc.queryForObject("SELECT 1 FROM agent WHERE id = ? FOR UPDATE", Integer.class, agentId);
        List<String> latest = jdbc.queryForList("SELECT prompt FROM prompt_version WHERE agent_id = ? ORDER BY version DESC LIMIT 1", String.class, agentId);
        if (!always && !latest.isEmpty() && latest.get(0).equals(prompt)) return;
        jdbc.update("""
                INSERT INTO prompt_version (agent_id, version, prompt, note, author)
                VALUES (?, (SELECT COALESCE(MAX(version), 0) + 1 FROM prompt_version WHERE agent_id = ?), ?, ?, ?)""",
                agentId, agentId, prompt, note == null ? "" : note, OWNER);
    }

    /** Mới nhất trước */
    @Transactional(readOnly = true)
    public List<StudioDto.PromptVersion> list(UUID agentId) {
        return jdbc.query("SELECT * FROM prompt_version WHERE agent_id = ? ORDER BY version DESC", this::map, agentId);
    }

    @Transactional(readOnly = true)
    public StudioDto.PromptVersion latest(UUID agentId) {
        return jdbc.query("SELECT * FROM prompt_version WHERE agent_id = ? ORDER BY version DESC LIMIT 1", this::map, agentId)
                .stream().findFirst().orElseThrow(() -> new NotFoundException("prompt_version của agent", agentId));
    }

    /** Phiên bản phải thuộc đúng agent: id phiên bản của agent khác coi như không có. */
    @Transactional(readOnly = true)
    public StudioDto.PromptVersion get(UUID agentId, UUID versionId) {
        return jdbc.query("SELECT * FROM prompt_version WHERE id = ? AND agent_id = ?", this::map, versionId, agentId)
                .stream().findFirst().orElseThrow(() -> new NotFoundException("prompt_version", versionId));
    }

    private StudioDto.PromptVersion map(ResultSet rs, int i) throws SQLException {
        return new StudioDto.PromptVersion(rs.getString("id"), rs.getString("agent_id"), rs.getInt("version"), rs.getString("prompt"),
                rs.getString("note"), rs.getString("author"), rs.getTimestamp("created_at").toInstant().toString());
    }
}
