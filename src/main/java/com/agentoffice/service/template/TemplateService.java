package com.agentoffice.service.template;

import com.agentoffice.domain.event.EventTypes;
import com.agentoffice.dto.fe.BizDto;
import com.agentoffice.dto.fe.OfficeDto;
import com.agentoffice.dto.fe.StudioDto;
import com.agentoffice.dto.fe.TemplateDto;
import com.agentoffice.entity.agent.Agent;
import com.agentoffice.exception.AppException;
import com.agentoffice.exception.ErrorCode;
import com.agentoffice.exception.NotFoundException;
import com.agentoffice.repository.agent.AgentRepository;
import com.agentoffice.service.agent.AgentService;
import com.agentoffice.service.event.EventPublisher;
import com.agentoffice.service.fe.ToolsService;
import com.agentoffice.service.fe.ViewService;
import com.agentoffice.service.studio.PromptVersionService;
import com.agentoffice.service.studio.StudioService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Mẫu agent (FE docs/BE_API_SPEC_PART3.md mục 5, 7, 12). Quy tắc an toàn BE phải tự giữ:
 *  - Mẫu KHÔNG BAO GIỜ tự cấp quyền: suggestedTools chỉ là đề xuất; agent mới chỉ có đúng các quyền trong request instantiate.
 *  - Mẫu nhập từ ngoài là dữ liệu không tin cậy: bỏ hết scope, giới hạn kích thước.
 *  - save-as-template tự gỡ phần riêng của agent khỏi scope (chỉ giữ số/boolean), không chép bộ nhớ, tài liệu, bí mật.
 *  - instantiate là MỘT giao dịch (lỗi thì không tạo gì); bot Hermes tạo SAU khi commit để không để lại bot mồ côi.
 */
@Service
public class TemplateService {
    private static final Logger log = LoggerFactory.getLogger(TemplateService.class);
    static final String IMPORTED_GROUP = "Đã nhập";
    static final String MINE_GROUP = "Của tôi";
    private static final String DEFAULT_DEPARTMENT = "Chung";
    private static final Pattern VAR_KEY = Pattern.compile("^[A-Za-z0-9_-]{1,40}$");
    private static final Set<String> TIERS = Set.of("FAST", "BALANCED", "POWER");
    private static final Set<String> SYNC_PARTS = Set.of("prompt", "model");
    private static final String COLUMNS = """
            id, title, department, kind, version, description, system_prompt, prompt_notes, variables,
            suggested_tools, model_requirement, locked, created_at, model_profile""";

    /** Cách xử lý scope của công cụ đề xuất. */
    enum ScopeMode { KEEP, DROP_ALL, HARMLESS_ONLY }

    /** Một dòng agent_template đã đọc. */
    record Row(UUID id, String title, String group, String kind, int version, String description, String systemPrompt,
               List<Map<String, Object>> promptNotes, List<Map<String, Object>> variables, List<Map<String, Object>> suggestedTools,
               Map<String, Object> modelRequirement, boolean locked, Timestamp createdAt, String modelProfile) {}

    /** Mẫu đã kiểm tra, sẵn sàng ghi. */
    record Clean(String title, String group, String description, String systemPrompt, List<Map<String, Object>> promptNotes,
                 List<Map<String, Object>> variables, List<Map<String, Object>> suggestedTools, Map<String, Object> modelRequirement) {}

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final AgentRepository agents;
    private final AgentService agentService;
    private final ToolsService tools;
    private final ViewService view;
    private final EventPublisher events;
    private final TransactionTemplate tx;
    private final PromptVersionService versions;
    private final StudioService studio;

    public TemplateService(JdbcTemplate jdbc, ObjectMapper mapper, AgentRepository agents, AgentService agentService, ToolsService tools,
                           ViewService view, EventPublisher events, PlatformTransactionManager txm,
                           PromptVersionService versions, StudioService studio) {
        this.versions = versions;
        this.studio = studio;
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.agents = agents;
        this.agentService = agentService;
        this.tools = tools;
        this.view = view;
        this.events = events;
        this.tx = new TransactionTemplate(txm);
    }

    // ------------------------------------------------------------------ đọc
    @Transactional(readOnly = true)
    public List<TemplateDto.Template> list() {
        return jdbc.query("SELECT " + COLUMNS + " FROM agent_template ORDER BY locked DESC, department, title", this::mapRow)
                .stream().map(TemplateService::toDto).toList();
    }

    @Transactional(readOnly = true)
    public TemplateDto.Template get(UUID id) { return toDto(row(id)); }

    /** Agent đang dùng mẫu (để FE báo "mẫu có bản mới"). */
    @Transactional(readOnly = true)
    public List<OfficeDto.Agent> agentsOf(UUID id) {
        row(id);
        return jdbc.queryForList("SELECT id FROM agent WHERE template_id = ? AND archived_at IS NULL ORDER BY created_at", UUID.class, id)
                .stream().map(view::agent).toList();
    }

    // ------------------------------------------------------------------ ghi mẫu
    @Transactional
    public TemplateDto.Template create(TemplateDto.TemplateInput in) {
        return toDto(row(insert(clean(in, ScopeMode.KEEP, MINE_GROUP, null), "MINE", null)));
    }

    /** Tệp JSON người khác gửi: KHÔNG tin cậy, bỏ hết scope, xếp vào nhóm "Đã nhập". */
    @Transactional
    public TemplateDto.Template importTemplate(TemplateDto.TemplateInput in) {
        return toDto(row(insert(clean(in, ScopeMode.DROP_ALL, IMPORTED_GROUP, IMPORTED_GROUP), "IMPORTED", null)));
    }

    /** Lưu agent thành mẫu: chỉ giữ tham số số/boolean trong scope; giữ model của agent làm model gợi ý. */
    @Transactional
    public TemplateDto.Template saveAsTemplate(UUID agentId, TemplateDto.TemplateInput in) {
        Agent a = activeAgent(agentId);
        return toDto(row(insert(clean(in, ScopeMode.HARMLESS_ONLY, MINE_GROUP, null), "MINE", a.getModelProfile())));
    }

    /** Bản sao "… (bản của tôi)" luôn là MINE, sửa/xoá được (kể cả khi nhân bản từ mẫu dựng sẵn). */
    @Transactional
    public TemplateDto.Template cloneTemplate(UUID id) {
        Row r = row(id);
        String title = shorten(r.title() + " (bản của tôi)", 80);
        Clean c = new Clean(title, r.group(), r.description(), r.systemPrompt(), r.promptNotes(), r.variables(), r.suggestedTools(), r.modelRequirement());
        return toDto(row(insert(c, "MINE", r.modelProfile())));
    }

    /** Mẫu dựng sẵn không xoá được (403). Agent đã tạo từ mẫu giữ nguyên (template_id -> NULL). */
    @Transactional
    public void delete(UUID id) {
        Row r = row(id);
        if (r.locked()) throw new AppException(ErrorCode.FORBIDDEN, "Mẫu dựng sẵn không xoá được, hãy nhân bản nếu muốn sửa");
        jdbc.update("DELETE FROM agent_template WHERE id = ?", id);
        log.info("đã xoá mẫu agent {} ({})", r.title(), id);
    }

    // ------------------------------------------------------------------ tạo agent từ mẫu
    public OfficeDto.Agent instantiate(UUID templateId, TemplateDto.InstantiateInput in) {
        if (in == null) throw bad("Thiếu thông tin agent");
        UUID agentId = tx.execute(s -> createFromTemplate(templateId, in));
        // sau commit: Hermes lỗi thì agent vẫn có, chỉ chưa có bot (POST /hermes/sync-all tạo lại) như khi tạo agent thường
        try {
            agentService.ensureBot(agentId);
        } catch (AppException e) {
            log.warn("Agent {} tạo từ mẫu nhưng chưa có bot Hermes: {}", agentId, e.getMessage());
        }
        return view.agent(agentId);
    }

    private UUID createFromTemplate(UUID templateId, TemplateDto.InstantiateInput in) {
        Row t = row(templateId);
        String name = required(in.name(), "Tên agent", 100);
        String role = in.role() == null || in.role().isBlank() ? shorten(t.title(), 100) : required(in.role(), "Vai trò", 100);
        String department = departmentName(in.departmentId());
        Map<String, String> values = variableValues(t.variables(), in.variables());
        String prompt = render(t.systemPrompt(), values);
        String model = resolveModel(in.model() == null ? null : in.model().primaryId(), t.modelProfile());
        if (in.dailyBudgetMicro() != null && in.dailyBudgetMicro() <= 0) throw bad("Ngân sách ngày phải lớn hơn 0");
        List<BizDto.GrantInput> grants = in.grants() == null ? List.of() : in.grants();
        requireToolsUsable(grants);

        Agent a = new Agent(name, role, department);
        a.setSystemPrompt(prompt);
        if (model != null) a.setModelProfile(model);
        a = agents.saveAndFlush(a);            // AgentCreatedListener: nối phòng + ngân sách ngày mặc định
        UUID id = a.getId();
        jdbc.update("UPDATE agent SET template_id = ?, template_version = ?, template_variables = ?::jsonb, memory_policy = ?::jsonb WHERE id = ?",
                templateId, t.version(), json(values), json(StudioService.normalize(in.memoryPolicy())), id);
        versions.record(id, prompt, "Tạo từ mẫu " + t.title() + " v" + t.version(), false);
        // đúng các quyền người dùng đã tick; ghi audit GRANT qua ToolsService
        if (!grants.isEmpty()) tools.saveGrants(id, new BizDto.PermissionChange(grants, List.of(), "Tạo từ mẫu " + t.title()));
        if (in.dailyBudgetMicro() != null)
            jdbc.update("UPDATE budget SET limit_micro_usd = ? WHERE scope_type = 'AGENT' AND scope_id = ? AND period = 'DAY'", in.dailyBudgetMicro(), id);
        if (has(in.collections()) || has(in.namespaces()))
            log.info("Mẫu {}: BE chưa có kho tài liệu/bộ nhớ nên bỏ qua quyền kho/bộ nhớ của agent {}", t.title(), id);

        Map<String, Object> p = new LinkedHashMap<>();
        p.put("templateId", templateId);
        p.put("agentId", id);
        events.publish(EventTypes.TEMPLATE_INSTANTIATED, templateId, p);
        log.info("tạo agent {} ({}) từ mẫu {} v{} với {} quyền công cụ", name, id, t.title(), t.version(), grants.size());
        return id;
    }

    /** Công cụ đang tắt khẩn cấp hoặc MONEY/DESTRUCTIVE chưa bật cờ quản trị thì không cấp được (403 + reasonCode). */
    private void requireToolsUsable(List<BizDto.GrantInput> grants) {
        for (BizDto.GrantInput g : grants) {
            UUID toolId = uuid(g.toolId(), "toolId");
            List<Map<String, Object>> t = jdbc.queryForList("SELECT name, enabled, admin_flag_on, risk_level FROM tool WHERE id = ?", toolId);
            if (t.isEmpty()) throw new NotFoundException("tool", toolId);
            Map<String, Object> r = t.get(0);
            if (!Boolean.TRUE.equals(r.get("enabled")))
                throw new AppException(ErrorCode.FORBIDDEN, "Công cụ " + r.get("name") + " đang bị tắt", Map.of("reasonCode", "TOOL_DISABLED"));
            String risk = String.valueOf(r.get("risk_level"));
            if (("MONEY".equals(risk) || "DESTRUCTIVE".equals(risk)) && !Boolean.TRUE.equals(r.get("admin_flag_on")))
                throw new AppException(ErrorCode.FORBIDDEN, "Công cụ " + r.get("name") + " cần bật cờ quản trị trước", Map.of("reasonCode", "ADMIN_FLAG_OFF"));
        }
    }

    // ------------------------------------------------------------------ đồng bộ agent với bản mẫu mới
    /**
     * parts rỗng = bỏ qua bản mới (chỉ ghi nhận đã xem). prompt: dựng lại prompt từ mẫu với biến đã điền lúc tạo.
     * model: mẫu preferLocal thì chuyển sang model local. KHÔNG BAO GIỜ đụng tới quyền công cụ.
     */
    public StudioDto.StudioConfig syncTemplate(UUID agentId, List<String> parts) {
        Agent a = activeAgent(agentId);
        List<String> want = parts == null ? List.of() : parts;
        for (String p : want) if (!SYNC_PARTS.contains(p)) throw bad("parts chỉ gồm prompt, model");
        Map<String, Object> link = jdbc.queryForMap("SELECT template_id, template_variables FROM agent WHERE id = ?", agentId);
        UUID templateId = (UUID) link.get("template_id");
        if (templateId == null) throw new AppException(ErrorCode.CONFLICT, "Agent không tạo từ mẫu nào (hoặc mẫu đã bị xoá)");
        Row t = row(templateId);

        String prompt = null;
        if (want.contains("prompt")) {
            Map<String, String> saved = read(String.valueOf(link.get("template_variables")), new TypeReference<Map<String, String>>() {});
            prompt = render(t.systemPrompt(), variableValues(t.variables(), saved));
        }
        String model = null;
        if (want.contains("model") && Boolean.TRUE.equals(t.modelRequirement().get("preferLocal"))) model = localModel(t.modelProfile());
        // AgentService.update đẩy SOUL/model sang bot Hermes trước khi lưu: Hermes lỗi thì không đổi gì
        String note = prompt == null ? null : "Áp dụng mẫu " + t.title() + " v" + t.version();
        if (prompt != null || model != null) agentService.update(agentId, null, null, null, new AgentService.Profile(prompt, model, null, null), note);
        jdbc.update("UPDATE agent SET template_version = ? WHERE id = ?", t.version(), agentId);
        log.info("agent {} đồng bộ mẫu {} lên v{} (parts={})", a.getName(), t.title(), t.version(), want);
        return studio.studio(agentId);
    }

    // ------------------------------------------------------------------ kiểm tra đầu vào
    Clean clean(TemplateDto.TemplateInput in, ScopeMode scopes, String defaultGroup, String forcedGroup) {
        if (in == null) throw bad("Thiếu nội dung mẫu");
        String title = required(in.name(), "Tên mẫu", 80);
        String group = forcedGroup != null ? forcedGroup : in.group() == null || in.group().isBlank() ? defaultGroup : required(in.group(), "Nhóm", 40);
        String description = in.description() == null ? "" : in.description().strip();
        if (description.length() > 500) throw bad("Mô tả tối đa 500 ký tự");
        String prompt = in.systemPrompt() == null ? "" : in.systemPrompt().strip();
        if (prompt.length() < 10) throw bad("Prompt tối thiểu 10 ký tự");
        if (prompt.length() > 20000) throw bad("Prompt tối đa 20000 ký tự");

        List<Map<String, Object>> notes = new ArrayList<>();
        List<TemplateDto.PromptNote> inNotes = in.promptNotes() == null ? List.of() : in.promptNotes();
        if (inNotes.size() > 20) throw bad("Tối đa 20 ghi chú prompt");
        for (TemplateDto.PromptNote n : inNotes) {
            if (n == null) continue;
            notes.add(Map.of("section", shorten(nz(n.section()), 60), "note", shorten(nz(n.note()), 1000)));
        }

        List<Map<String, Object>> vars = new ArrayList<>();
        List<TemplateDto.Variable> inVars = in.variables() == null ? List.of() : in.variables();
        if (inVars.size() > 30) throw bad("Tối đa 30 biến");
        Set<String> keys = new LinkedHashSet<>();
        for (TemplateDto.Variable v : inVars) {
            if (v == null || v.key() == null || !VAR_KEY.matcher(v.key()).matches()) throw bad("Tên biến chỉ gồm chữ, số, _ và -, tối đa 40 ký tự");
            if (!keys.add(v.key())) throw bad("Biến trùng tên: " + v.key());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", v.key());
            m.put("label", shorten(v.label() == null || v.label().isBlank() ? v.key() : v.label(), 80));
            m.put("default", shorten(nz(v.defaultValue()), 500));
            m.put("required", Boolean.TRUE.equals(v.required()));
            vars.add(m);
        }

        List<TemplateDto.SuggestedTool> inTools = in.suggestedTools() == null ? List.of() : in.suggestedTools();
        if (inTools.size() > 30) throw bad("Tối đa 30 công cụ đề xuất");
        Set<String> known = new java.util.HashSet<>(jdbc.queryForList("SELECT id::text FROM tool", String.class));
        Set<String> seen = new java.util.HashSet<>();
        List<Map<String, Object>> suggested = new ArrayList<>();
        for (TemplateDto.SuggestedTool st : inTools) {
            if (st == null || st.toolId() == null || !known.contains(st.toolId()) || !seen.add(st.toolId())) continue;   // tool lạ (mẫu từ máy khác): bỏ
            Map<String, Object> scope = scope(st.scope(), scopes);
            if (json(scope).length() > 8000) throw bad("Phạm vi công cụ quá lớn");
            suggested.add(Map.of("toolId", st.toolId(), "scope", scope));
        }

        Map<String, Object> req = new LinkedHashMap<>();
        TemplateDto.ModelRequirement mr = in.modelRequirement();
        req.put("preferLocal", mr != null && Boolean.TRUE.equals(mr.preferLocal()));
        req.put("needsToolUse", mr != null && Boolean.TRUE.equals(mr.needsToolUse()));
        if (mr != null && mr.minTier() != null) {
            if (!TIERS.contains(mr.minTier())) throw bad("minTier chỉ là FAST, BALANCED hoặc POWER");
            req.put("minTier", mr.minTier());
        }
        return new Clean(title, group, description, prompt, notes, vars, suggested, req);
    }

    /** HARMLESS_ONLY: chỉ giữ số/boolean (hạn mức...). Chuỗi, mảng, object có thể là bí mật, id tài khoản, đường dẫn, tên miền nên bỏ. */
    static Map<String, Object> scope(Map<String, Object> in, ScopeMode mode) {
        if (in == null || mode == ScopeMode.DROP_ALL) return Map.of();
        if (mode == ScopeMode.KEEP) return in;
        Map<String, Object> out = new LinkedHashMap<>();
        in.forEach((k, v) -> { if (v instanceof Number || v instanceof Boolean) out.put(k, v); });
        return out;
    }

    /** Giá trị biến: đã điền > mặc định; biến bắt buộc mà trống thì 400. */
    static Map<String, String> variableValues(List<Map<String, Object>> declared, Map<String, String> given) {
        Map<String, String> in = given == null ? Map.of() : given;
        Map<String, String> out = new LinkedHashMap<>();
        for (Map<String, Object> v : declared) {
            String key = String.valueOf(v.get("key"));
            String value = in.get(key);
            if (value == null || value.isBlank()) value = v.get("default") == null ? "" : String.valueOf(v.get("default"));
            if (Boolean.TRUE.equals(v.get("required")) && value.isBlank())
                throw bad("Thiếu biến bắt buộc: " + (v.get("label") == null ? key : v.get("label")));
            if (value.length() > 2000) throw bad("Giá trị biến " + key + " quá dài");
            out.put(key, value);
        }
        return out;
    }

    /** Thay {{khoá}} bằng giá trị. Chỉ thay biến đã khai báo, nên {{secret:TEN}} trong mẫu dựng sẵn được giữ nguyên. */
    static String render(String prompt, Map<String, String> values) {
        String out = prompt;
        for (Map.Entry<String, String> e : values.entrySet()) {
            Matcher m = Pattern.compile("\\{\\{\\s*" + Pattern.quote(e.getKey()) + "\\s*\\}\\}").matcher(out);
            out = m.replaceAll(Matcher.quoteReplacement(e.getValue()));
        }
        return out;
    }

    /**
     * model.primaryId khớp tên (local.small...) hoặc id của model_profile thì dùng; không khớp thì lấy model gợi ý của mẫu.
     * (Danh sách model trên FE hiện vẫn là mock nên id có thể không có ở BE.)
     */
    private String resolveModel(String primaryId, String templateModel) {
        if (primaryId != null && !primaryId.isBlank()) {
            List<String> hit = jdbc.queryForList("SELECT name FROM model_profile WHERE name = ? OR id::text = ?", String.class, primaryId, primaryId);
            if (!hit.isEmpty()) return hit.get(0);
            log.info("model '{}' không có trong model_profile, dùng model gợi ý của mẫu ({})", primaryId, templateModel);
        }
        return templateModel;
    }

    private String localModel(String templateModel) {
        if (templateModel != null) {
            Boolean local = jdbc.queryForList("SELECT is_local FROM model_profile WHERE name = ?", Boolean.class, templateModel).stream().findFirst().orElse(false);
            if (Boolean.TRUE.equals(local)) return templateModel;
        }
        return jdbc.queryForList("SELECT name FROM model_profile WHERE is_local ORDER BY name LIMIT 1", String.class).stream().findFirst().orElse(null);
    }

    private String departmentName(String departmentId) {
        if (departmentId == null || departmentId.isBlank()) return DEFAULT_DEPARTMENT;
        UUID id = uuid(departmentId, "departmentId");
        return jdbc.queryForList("SELECT name FROM department WHERE id = ?", String.class, id).stream().findFirst()
                .orElseThrow(() -> new NotFoundException("department", id));
    }

    // ------------------------------------------------------------------ DB
    private UUID insert(Clean c, String kind, String modelProfile) {
        String code = kind.toLowerCase() + "-" + UUID.randomUUID().toString().substring(0, 8);   // agent_template.name là mã duy nhất
        return jdbc.queryForObject("""
                INSERT INTO agent_template (name, title, role, department, system_prompt, model_profile, kind, description,
                                            prompt_notes, variables, suggested_tools, model_requirement)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?::jsonb, ?::jsonb) RETURNING id""", UUID.class,
                code, c.title(), c.title(), c.group(), c.systemPrompt(), modelProfile, kind, c.description(),
                json(c.promptNotes()), json(c.variables()), json(c.suggestedTools()), json(c.modelRequirement()));
    }

    private Row row(UUID id) {
        List<Row> r = jdbc.query("SELECT " + COLUMNS + " FROM agent_template WHERE id = ?", this::mapRow, id);
        if (r.isEmpty()) throw new NotFoundException("template", id);
        return r.get(0);
    }

    private Row mapRow(ResultSet rs, int i) throws SQLException {
        TypeReference<List<Map<String, Object>>> list = new TypeReference<>() {};
        return new Row(rs.getObject("id", UUID.class), rs.getString("title"), rs.getString("department"), rs.getString("kind"),
                rs.getInt("version"), rs.getString("description"), rs.getString("system_prompt"),
                read(rs.getString("prompt_notes"), list), read(rs.getString("variables"), list), read(rs.getString("suggested_tools"), list),
                read(rs.getString("model_requirement"), new TypeReference<Map<String, Object>>() {}), rs.getBoolean("locked"),
                rs.getTimestamp("created_at"), rs.getString("model_profile"));
    }

    private static TemplateDto.Template toDto(Row r) {
        return new TemplateDto.Template(r.id().toString(), r.title(), r.group(), r.kind(), r.version(), r.description(), r.systemPrompt(),
                r.promptNotes(), r.variables(), r.suggestedTools(), r.modelRequirement(), r.locked(), r.createdAt().toInstant());
    }

    private Agent activeAgent(UUID id) {
        return agents.findById(id).filter(a -> a.getArchivedAt() == null).orElseThrow(() -> new NotFoundException("agent", id));
    }

    private String json(Object o) {
        try {
            return mapper.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw bad("Dữ liệu mẫu không hợp lệ");
        }
    }

    /** Cột JSONB đều NOT NULL có mặc định ('[]' / '{}'), nên không cần xử lý null. */
    private <T> T read(String s, TypeReference<T> type) {
        try {
            return mapper.readValue(s, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("JSON hỏng trong agent_template", e);
        }
    }

    // ------------------------------------------------------------------ tiện ích
    private static boolean has(List<?> l) { return l != null && !l.isEmpty(); }

    private static String nz(String s) { return s == null ? "" : s; }

    private static String required(String s, String field, int max) {
        String v = s == null ? "" : s.strip();
        if (v.isEmpty()) throw bad(field + " là bắt buộc");
        if (v.length() > max) throw bad(field + " tối đa " + max + " ký tự");
        return v;
    }

    static String shorten(String s, int max) { return s.length() <= max ? s : s.substring(0, max - 1) + "…"; }

    private static UUID uuid(String s, String field) {
        try {
            return UUID.fromString(s.trim());
        } catch (RuntimeException e) {
            throw bad(field + " không hợp lệ");
        }
    }

    private static AppException bad(String message) { return new AppException(ErrorCode.VALIDATION, message); }
}
