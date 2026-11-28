package com.agentoffice.service.model;

import com.agentoffice.dto.fe.ModelsDto;
import com.agentoffice.exception.NotFoundException;
import com.agentoffice.service.agent.AgentService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Chính sách model của agent + luật định tuyến (FE docs/BE_API_SPEC_PART3.md mục 2, 7, 9).
 * Model chính = agent.model_profile (đổi qua AgentService để bot Hermes đổi theo). Dự phòng / leo thang / định tuyến / riêng tư
 * lưu ở agent_model_policy và dùng để GIẢI `resolved` + mô phỏng; bot Hermes hiện chỉ chạy model chính.
 * Quy tắc riêng tư: LOCAL_ONLY không bao giờ chọn model CLOUD; TRUSTED = model LOCAL hoặc nhà cung cấp trong danh sách tin cậy.
 */
@Service
public class ModelPolicyService {
    private static final Logger log = LoggerFactory.getLogger(ModelPolicyService.class);
    static final Set<String> ROUTING = Set.of("FIXED", "RULES", "TIERED");
    static final Set<String> PRIVACY = Set.of("ANY", "TRUSTED", "LOCAL_ONLY");
    static final Set<String> PRIORITIES = Set.of("HIGH", "NORMAL", "LOW");
    static final Set<String> DATA_CLASSES = Set.of("PUBLIC", "INTERNAL", "CONFIDENTIAL");
    static final int MAX_FALLBACKS = 5;
    static final int MAX_RULES = 50;

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final ModelCatalogService catalog;
    private final AgentService agents;
    private final Set<String> trusted;

    public ModelPolicyService(JdbcTemplate jdbc, ObjectMapper mapper, ModelCatalogService catalog, AgentService agents,
                              @Value("${agentoffice.models.trusted-providers:anthropic,openai}") List<String> trusted) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.catalog = catalog;
        this.agents = agents;
        this.trusted = trusted.stream().map(s -> s.strip().toLowerCase(Locale.ROOT)).filter(s -> !s.isEmpty()).collect(Collectors.toSet());
    }

    /** Chính sách chưa giải */
    record Policy(String agentId, String primaryId, List<String> fallbackIds, String escalationId, String routing, String privacy) {}

    // ------------------------------------------------------------------ chính sách
    @Transactional(readOnly = true)
    public ModelsDto.ModelPolicy get(UUID agentId) { return resolve(policy(agentId)); }

    @Transactional(readOnly = true)
    public List<ModelsDto.ModelPolicy> all() {
        List<UUID> ids = jdbc.queryForList("SELECT id FROM agent WHERE archived_at IS NULL ORDER BY created_at, id", UUID.class);
        List<ModelsDto.ModelPolicy> out = new ArrayList<>(ids.size());
        for (UUID id : ids) out.add(resolve(policy(id)));
        return out;
    }

    /**
     * Đổi model chính đi qua AgentService.update: đẩy model sang bot Hermes trước (bot không chạy được model đó thì 400, không đổi gì),
     * rồi mới lưu phần còn lại của chính sách.
     */
    public ModelsDto.ModelPolicy put(UUID agentId, ModelsDto.ModelPolicyInput in) {
        Policy cur = policy(agentId);
        if (in == null) throw ModelCatalogService.bad("Thiếu chính sách model");
        String primary = in.primaryId() == null ? "" : in.primaryId().strip();
        if (catalog.find(primary).isEmpty()) throw ModelCatalogService.bad("Model chính không tồn tại");
        List<String> fallbacks = in.fallbackIds() == null ? List.of() : in.fallbackIds().stream().map(String::strip).toList();
        if (fallbacks.contains(primary)) throw ModelCatalogService.bad("Model dự phòng không được trùng model chính");
        if (new LinkedHashSet<>(fallbacks).size() != fallbacks.size()) throw ModelCatalogService.bad("Model dự phòng bị lặp");
        if (fallbacks.size() > MAX_FALLBACKS) throw ModelCatalogService.bad("Tối đa " + MAX_FALLBACKS + " model dự phòng");
        for (String f : fallbacks) if (catalog.find(f).isEmpty()) throw ModelCatalogService.bad("Model dự phòng " + f + " không tồn tại");
        String escalation = in.escalationId() == null || in.escalationId().isBlank() ? null : in.escalationId().strip();
        if (escalation != null && catalog.find(escalation).isEmpty()) throw ModelCatalogService.bad("Model leo thang không tồn tại");
        if (primary.equals(escalation)) throw ModelCatalogService.bad("Model leo thang không được trùng model chính");
        String routing = in.routing() == null ? "FIXED" : in.routing();
        if (!ROUTING.contains(routing)) throw ModelCatalogService.bad("routing phải là FIXED, RULES hoặc TIERED");
        String privacy = in.privacy() == null ? "ANY" : in.privacy();
        if (!PRIVACY.contains(privacy)) throw ModelCatalogService.bad("privacy phải là ANY, TRUSTED hoặc LOCAL_ONLY");

        if (!primary.equals(cur.primaryId())) agents.update(agentId, null, null, null, new AgentService.Profile(null, primary, null, null));
        jdbc.update("""
                INSERT INTO agent_model_policy (agent_id, fallback_ids, escalation_id, routing, privacy) VALUES (?, ?::jsonb, ?, ?, ?)
                ON CONFLICT (agent_id) DO UPDATE SET fallback_ids = EXCLUDED.fallback_ids, escalation_id = EXCLUDED.escalation_id,
                    routing = EXCLUDED.routing, privacy = EXCLUDED.privacy, updated_at = now()""",
                agentId, json(fallbacks), escalation, routing, privacy);
        ModelsDto.ModelPolicy out = get(agentId);
        log.info("agent {}: model {} (dự phòng {}, leo thang {}, {}, {}) -> đang dùng {}", agentId, primary, fallbacks, escalation,
                routing, privacy, out.resolved().modelId() == null ? "KHÔNG CÓ (" + out.resolved().blockedBy() + ")" : out.resolved().modelId());
        return out;
    }

    Policy policy(UUID agentId) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT a.model_profile, p.fallback_ids::text AS fallbacks, p.escalation_id, p.routing, p.privacy,
                       (p.agent_id IS NOT NULL) AS saved
                FROM agent a LEFT JOIN agent_model_policy p ON p.agent_id = a.id WHERE a.id = ? AND a.archived_at IS NULL""", agentId);
        if (rows.isEmpty()) throw new NotFoundException("agent", agentId);
        Map<String, Object> r = rows.get(0);
        String primary = (String) r.get("model_profile");
        if (!Boolean.TRUE.equals(r.get("saved"))) {        // chưa từng lưu: leo thang theo chuỗi escalate_to của hồ sơ model
            String esc = catalog.find(primary).map(ModelCatalogService.Profile::escalateTo).orElse(null);
            return new Policy(agentId.toString(), primary, List.of(), esc, "FIXED", "ANY");
        }
        return new Policy(agentId.toString(), primary, readList((String) r.get("fallbacks")), (String) r.get("escalation_id"),
                (String) r.get("routing"), (String) r.get("privacy"));
    }

    /** Lần lượt chính -> dự phòng -> leo thang; bỏ model không có hồ sơ, vi phạm riêng tư, hoặc đang DOWN. */
    ModelsDto.ModelPolicy resolve(Policy p) {
        List<String> chain = new ArrayList<>();
        if (p.primaryId() != null) chain.add(p.primaryId());
        chain.addAll(p.fallbackIds());
        if (p.escalationId() != null) chain.add(p.escalationId());
        ModelsDto.Resolved resolved = firstUsable(new LinkedHashSet<>(chain), p.privacy());
        return new ModelsDto.ModelPolicy(p.agentId(), p.primaryId(), p.fallbackIds(), p.escalationId(), p.routing(), p.privacy(), resolved);
    }

    /** Giải riêng một model (model do luật chọn) với cùng ràng buộc riêng tư / sức khoẻ */
    private ModelsDto.ModelPolicy resolve(Policy p, String onlyModel) {
        return resolve(new Policy(p.agentId(), onlyModel, List.of(), null, p.routing(), p.privacy()));
    }

    /** Model đầu tiên dùng được; không có thì modelId = null và blockedBy liệt kê lý do từng model bị bỏ. */
    private ModelsDto.Resolved firstUsable(Set<String> chain, String privacy) {
        List<String> why = new ArrayList<>();
        for (String id : chain) {
            var found = catalog.find(id);
            if (found.isEmpty()) { why.add(id + ": chưa có hồ sơ model (thêm ở trang Model)"); continue; }
            ModelCatalogService.Profile m = found.get();
            if ("LOCAL_ONLY".equals(privacy) && !m.local()) { why.add(m.label() + ": là CLOUD, chế độ \"Chỉ local\" không cho dùng"); continue; }
            if ("TRUSTED".equals(privacy) && !m.local() && !trusted.contains(m.provider().toLowerCase(Locale.ROOT))) {
                why.add(m.label() + ": nhà cung cấp " + m.provider() + " không nằm trong danh sách đáng tin");
                continue;
            }
            if ("DOWN".equals(m.healthStatus())) { why.add(m.label() + ": đang ngừng hoạt động (lần kiểm tra gần nhất lỗi)"); continue; }
            // Luôn trả tên hồ sơ chuẩn để FE ghép được với GET /models, kể cả policy đang lưu model ID thật từ Hermes.
            return new ModelsDto.Resolved(m.name(), null);
        }
        return new ModelsDto.Resolved(null, why.isEmpty() ? "Chưa chọn model nào" : String.join(" · ", why));
    }

    // ------------------------------------------------------------------ luật định tuyến
    @Transactional(readOnly = true)
    public List<ModelsDto.RoutingRule> rules() {
        return jdbc.query("SELECT id, ord, name, cond::text AS cond, model_name FROM routing_rule ORDER BY ord",
                (rs, i) -> new ModelsDto.RoutingRule(rs.getString("id"), rs.getInt("ord"), rs.getString("name"),
                        readMap(rs.getString("cond")), rs.getString("model_name")));
    }

    /** Thay TOÀN BỘ; thứ tự mảng = thứ tự ưu tiên (order 1..n do BE đánh). */
    @Transactional
    public List<ModelsDto.RoutingRule> putRules(ModelsDto.RoutingRulesInput in) {
        List<ModelsDto.RoutingRuleInput> list = in == null || in.rules() == null ? List.of() : in.rules();
        if (list.size() > MAX_RULES) throw ModelCatalogService.bad("Tối đa " + MAX_RULES + " luật");
        List<Object[]> rows = new ArrayList<>();
        Set<UUID> seen = new java.util.HashSet<>();
        for (int i = 0; i < list.size(); i++) {
            ModelsDto.RoutingRuleInput r = list.get(i);
            if (r == null) throw ModelCatalogService.bad("Luật " + (i + 1) + " trống");
            String name = r.name() == null ? "" : r.name().strip();
            if (name.isEmpty() || name.length() > 100) throw ModelCatalogService.bad("Luật " + (i + 1) + ": tên từ 1 đến 100 ký tự");
            if (r.modelId() == null || catalog.find(r.modelId()).isEmpty()) throw ModelCatalogService.bad("Luật \"" + name + "\" trỏ tới model không tồn tại");
            UUID id = parseId(r.id());
            if (id == null || !seen.add(id)) id = UUID.randomUUID();
            rows.add(new Object[]{id, i + 1, name, json(cleanWhen(r.when(), name)), r.modelId()});
        }
        jdbc.update("DELETE FROM routing_rule");
        jdbc.batchUpdate("INSERT INTO routing_rule (id, ord, name, cond, model_name) VALUES (?, ?, ?, ?::jsonb, ?)", rows);
        log.info("đặt lại {} luật định tuyến", rows.size());
        return rules();
    }

    /** Chỉ giữ các khoá đã biết, kiểm kiểu; giá trị null = không ràng buộc */
    private Map<String, Object> cleanWhen(Map<String, Object> when, String rule) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (when == null) return out;
        for (Map.Entry<String, Object> e : when.entrySet()) {
            Object v = e.getValue();
            if (v == null) continue;
            switch (e.getKey()) {
                case "priority" -> out.put("priority", oneOf(v, PRIORITIES, rule, "priority"));
                case "dataClass" -> out.put("dataClass", oneOf(v, DATA_CLASSES, rule, "dataClass"));
                case "minTokens", "maxTokens" -> {
                    if (!(v instanceof Number n) || n.longValue() < 0) throw ModelCatalogService.bad("Luật \"" + rule + "\": " + e.getKey() + " phải là số ≥ 0");
                    out.put(e.getKey(), n.longValue());
                }
                case "agentId", "departmentId" -> {
                    if (parseId(String.valueOf(v)) == null) throw ModelCatalogService.bad("Luật \"" + rule + "\": " + e.getKey() + " không hợp lệ");
                    out.put(e.getKey(), String.valueOf(v));
                }
                default -> throw ModelCatalogService.bad("Luật \"" + rule + "\": điều kiện lạ " + e.getKey());
            }
        }
        if (out.get("minTokens") instanceof Long min && out.get("maxTokens") instanceof Long max && min > max)
            throw ModelCatalogService.bad("Luật \"" + rule + "\": minTokens lớn hơn maxTokens");
        return out;
    }

    // ------------------------------------------------------------------ mô phỏng
    /** Chọn model cho một task giả định. Luật khớp nhưng model bị riêng tư / sức khoẻ chặn thì modelId = null kèm lý do. */
    @Transactional(readOnly = true)
    public ModelsDto.Simulation simulate(ModelsDto.SimulateInput in) {
        UUID agentId = in == null ? null : parseId(in.agentId());
        if (agentId == null) throw ModelCatalogService.bad("Cần agentId");
        Policy p = policy(agentId);
        ModelsDto.ModelPolicy resolved = resolve(p);
        if (!"RULES".equals(p.routing())) {
            String how = "FIXED".equals(p.routing()) ? "Chế độ Cố định: luôn dùng model chính, lần lượt thử dự phòng khi lỗi."
                    : "Chế độ Thang bậc: bắt đầu từ model nhẹ, leo thang khi kết quả không đạt.";
            String why = resolved.resolved().modelId() == null ? " Không có model dùng được: " + resolved.resolved().blockedBy() : "";
            return new ModelsDto.Simulation(resolved.resolved().modelId(), null, how + why);
        }
        UUID department = jdbc.queryForObject("SELECT department_id FROM agent WHERE id = ?", UUID.class, agentId);
        long tokens = in.tokens() == null ? 0 : in.tokens();
        for (ModelsDto.RoutingRule r : rules()) {
            if (!matches(r.when(), agentId, department, in.priority(), tokens, in.dataClass())) continue;
            ModelsDto.Resolved ok = resolve(p, r.modelId()).resolved();
            return ok.modelId() != null
                    ? new ModelsDto.Simulation(r.modelId(), r.id(), "Khớp luật " + r.order() + " \"" + r.name() + "\".")
                    : new ModelsDto.Simulation(null, r.id(), "Khớp luật " + r.order() + " \"" + r.name() + "\" nhưng model bị chặn: " + ok.blockedBy());
        }
        return new ModelsDto.Simulation(null, null, "Không luật nào khớp.");
    }

    static boolean matches(Map<String, Object> w, UUID agentId, UUID department, String priority, long tokens, String dataClass) {
        if (w.get("priority") != null && !w.get("priority").equals(priority)) return false;
        if (w.get("dataClass") != null && !w.get("dataClass").equals(dataClass)) return false;
        if (w.get("minTokens") instanceof Number min && tokens < min.longValue()) return false;
        if (w.get("maxTokens") instanceof Number max && tokens > max.longValue()) return false;
        if (w.get("agentId") != null && !w.get("agentId").equals(agentId.toString())) return false;
        return w.get("departmentId") == null || Objects.equals(w.get("departmentId"), department == null ? null : department.toString());
    }

    // ------------------------------------------------------------------ tiện ích
    private static String oneOf(Object v, Set<String> allowed, String rule, String key) {
        String s = String.valueOf(v);
        if (!allowed.contains(s)) throw ModelCatalogService.bad("Luật \"" + rule + "\": " + key + " phải là một trong " + allowed);
        return s;
    }

    private static UUID parseId(String s) {
        if (s == null || s.isBlank()) return null;
        try {
            return UUID.fromString(s.strip());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private List<String> readList(String s) {
        try {
            return s == null ? List.of() : mapper.readValue(s, new TypeReference<List<String>>() {});
        } catch (JsonProcessingException e) {
            return List.of();
        }
    }

    private Map<String, Object> readMap(String s) {
        try {
            return s == null ? Map.of() : mapper.readValue(s, new TypeReference<Map<String, Object>>() {});
        } catch (JsonProcessingException e) {
            return Map.of();
        }
    }

    private String json(Object o) {
        try {
            return mapper.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
