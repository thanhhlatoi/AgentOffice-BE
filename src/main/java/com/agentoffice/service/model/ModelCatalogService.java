package com.agentoffice.service.model;

import com.agentoffice.config.LocalLlmProperties;
import com.agentoffice.domain.event.EventTypes;
import com.agentoffice.dto.fe.ModelsDto;
import com.agentoffice.dto.usage.ModelPriceDto;
import com.agentoffice.exception.AppException;
import com.agentoffice.exception.ErrorCode;
import com.agentoffice.exception.NotFoundException;
import com.agentoffice.service.event.EventPublisher;
import com.agentoffice.service.llm.LlmModelService;
import com.agentoffice.service.usage.PriceService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.text.Normalizer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Hồ sơ model (bảng model_profile; id với FE = name, cũng là chuỗi agent.model_profile lưu).
 * Giá không nằm ở đây: đọc / thêm bản ghi vào model_price (chỉ thêm) qua PriceService, nên usage cũ vẫn tính theo giá cũ.
 * Kiểm tra kết nối không tốn token: chỉ hỏi danh sách model (máy local hoặc gateway).
 */
@Service
public class ModelCatalogService {
    private static final Logger log = LoggerFactory.getLogger(ModelCatalogService.class);
    static final Set<String> TIERS = Set.of("FAST", "BALANCED", "POWER");
    static final Set<String> DATA_CLASSES = Set.of("LOCAL", "CLOUD");
    static final String OWNER = "Chủ";
    private static final Duration CHECK_TIMEOUT = Duration.ofSeconds(5);

    /** Một dòng model_profile, đủ để giải chính sách và tính giá */
    public record Profile(UUID uuid, String name, String label, String provider, String model, boolean local, String baseUrl,
                          UUID secretId, String tier, Map<String, Object> capabilities, int contextTokens, int maxConcurrent,
                          String deviceId, String healthStatus, Instant checkedAt, int consecutiveErrors, String escalateTo) {
        public String dataClass() { return local ? "LOCAL" : "CLOUD"; }
    }

    private static final String SELECT = """
            SELECT p.id, p.name, p.label, p.provider, p.model, p.is_local, p.base_url, p.secret_id, p.tier, p.capabilities::text AS caps,
                   p.context_tokens, p.max_concurrent, p.device_id, p.health_status, p.health_checked_at, p.consecutive_errors,
                   e.name AS escalate_to
            FROM model_profile p LEFT JOIN model_profile e ON e.id = p.escalate_to""";

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final PriceService prices;
    private final LlmModelService gateway;
    private final LocalLlmProperties local;
    private final EventPublisher events;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(CHECK_TIMEOUT).build();

    public ModelCatalogService(JdbcTemplate jdbc, ObjectMapper mapper, PriceService prices, LlmModelService gateway,
                               LocalLlmProperties local, EventPublisher events, TransactionTemplate tx, Clock clock) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.prices = prices;
        this.gateway = gateway;
        this.local = local;
        this.events = events;
        this.tx = tx;
        this.clock = clock;
    }

    // ------------------------------------------------------------------ đọc
    @Transactional(readOnly = true)
    public List<ModelsDto.ModelProfile> list() {
        Map<String, Integer> running = inUse();
        return profiles().stream().map(p -> view(p, running)).toList();
    }

    @Transactional(readOnly = true)
    public ModelsDto.ModelProfile get(String id) { return view(profile(id), inUse()); }

    @Transactional(readOnly = true)
    public List<Profile> profiles() { return jdbc.query(SELECT + " ORDER BY p.is_local DESC, p.label", this::map); }

    @Transactional(readOnly = true)
    public Optional<Profile> find(String id) {
        if (id == null) return Optional.empty();
        // Bot Hermes lưu model ID thật (vd gemini/gemini-3.8-flash), còn FE dùng tên hồ sơ ổn định.
        return jdbc.query(SELECT + " WHERE p.name = ? OR p.model = ? ORDER BY CASE WHEN p.name = ? THEN 0 ELSE 1 END",
                this::map, id, id, id).stream().findFirst();
    }

    public Profile profile(String id) { return find(id).orElseThrow(() -> new NotFoundException("model", id)); }

    /** Giá hiện hành (micro USD / 1 triệu token); chưa có giá = 0 / 0 và priced = false */
    public record Price(long input, long output, boolean priced) {}

    public Price price(Profile p) {
        return prices.priceAt(p.provider(), p.model(), clock.instant())
                .map(x -> new Price(x.getInputMicroPerMtok(), x.getOutputMicroPerMtok(), true))
                .orElse(new Price(0, 0, false));
    }

    // ------------------------------------------------------------------ ghi
    public ModelsDto.ModelProfile create(ModelsDto.ModelProfileInput in) {
        Clean c = clean(in);
        String name = tx.execute(s -> {
            String id = uniqueName(c.provider(), c.model());
            jdbc.update("""
                    INSERT INTO model_profile (name, label, provider, model, is_local, base_url, secret_id, tier, capabilities,
                                               context_tokens, max_concurrent, device_id)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?)""",
                    id, c.label(), c.provider(), c.model(), c.local(), c.baseUrl(), c.secretId(), c.tier(), json(c.capabilities()),
                    c.contextTokens(), c.maxConcurrent(), c.deviceId());
            savePrice(c);
            return id;
        });
        log.info("thêm hồ sơ model {} ({} {}, {})", name, c.provider(), c.model(), c.local() ? "LOCAL" : "CLOUD");
        return get(name);
    }

    /** Sửa hồ sơ; id (name) không đổi vì agent và luật định tuyến tham chiếu tới nó. Đổi giá = thêm bản giá mới. */
    public ModelsDto.ModelProfile update(String id, ModelsDto.ModelProfileInput in) {
        profile(id);
        Clean c = clean(in);
        tx.executeWithoutResult(s -> {
            jdbc.update("""
                    UPDATE model_profile SET label = ?, provider = ?, model = ?, is_local = ?, base_url = ?, secret_id = ?, tier = ?,
                           capabilities = ?::jsonb, context_tokens = ?, max_concurrent = ?, device_id = ?, updated_at = now()
                    WHERE name = ?""",
                    c.label(), c.provider(), c.model(), c.local(), c.baseUrl(), c.secretId(), c.tier(), json(c.capabilities()),
                    c.contextTokens(), c.maxConcurrent(), c.deviceId(), id);
            savePrice(c);
        });
        log.info("sửa hồ sơ model {}", id);
        return get(id);
    }

    /** Giá gửi lên khác giá hiện hành thì thêm bản giá mới hiệu lực từ bây giờ (giá cũ giữ nguyên cho usage đã ghi). */
    private void savePrice(Clean c) {
        if (c.input() == null && c.output() == null) return;
        Optional<com.agentoffice.entity.usage.ModelPrice> cur = prices.priceAt(c.provider(), c.model(), clock.instant());
        long in = c.input() != null ? c.input() : cur.map(com.agentoffice.entity.usage.ModelPrice::getInputMicroPerMtok).orElse(0L);
        long out = c.output() != null ? c.output() : cur.map(com.agentoffice.entity.usage.ModelPrice::getOutputMicroPerMtok).orElse(0L);
        if (cur.isPresent() && cur.get().getInputMicroPerMtok() == in && cur.get().getOutputMicroPerMtok() == out) return;
        prices.add(new ModelPriceDto.Put(c.provider(), c.model(), in, out, null, clock.instant(), c.local(), "Sửa từ hồ sơ model"), OWNER);
    }

    // ------------------------------------------------------------------ kiểm tra kết nối
    /**
     * LOCAL: hỏi danh sách model của máy chạy (Ollama /api/tags, còn lại /v1/models) rồi tìm model của hồ sơ.
     * CLOUD: hỏi danh sách model của gateway. Không gửi prompt nào nên không tốn token.
     * Lưu sức khoẻ mới và phát model.health_changed.
     */
    public ModelsDto.ConnectionCheck check(String id) {
        Profile p = profile(id);
        long start = System.nanoTime();
        String error = p.local() ? checkLocal(p) : checkGateway(p);
        long ms = (System.nanoTime() - start) / 1_000_000;
        boolean ok = error == null;
        Instant now = clock.instant();
        ModelsDto.Health health = tx.execute(s -> {
            jdbc.update("UPDATE model_profile SET health_status = ?, health_checked_at = ?, consecutive_errors = "
                    + (ok ? "0" : "consecutive_errors + 1") + " WHERE name = ?", ok ? "UP" : "DOWN", Timestamp.from(now), id);
            ModelsDto.Health h = health(profile(id));
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("modelId", id);
            payload.put("health", h);
            events.publish(EventTypes.MODEL_HEALTH_CHANGED, p.uuid(), payload);
            return h;
        });
        log.info("kiểm tra model {}: {} ({} ms){}", id, ok ? "UP" : "DOWN", ms, ok ? "" : " - " + error);
        return new ModelsDto.ConnectionCheck(ok, ok ? ms : 0, error, health);
    }

    /** Model thật mà máy local chạy cho hồ sơ này: bí danh trong cấu hình (local.small -> ...) thắng cột model. */
    public String localModel(Profile p) {
        String alias = local.modelAliases() == null ? null : local.modelAliases().get(p.name());
        return alias != null && !alias.isBlank() ? alias : p.model();
    }

    private String checkLocal(Profile p) {
        String base = (p.baseUrl() != null && !p.baseUrl().isBlank() ? p.baseUrl() : local.baseUrl()).replaceAll("/+$", "");
        String root = base.endsWith("/v1") ? base.substring(0, base.length() - 3) : base;
        boolean ollama = "ollama".equalsIgnoreCase(p.provider());
        String url = ollama ? root + "/api/tags" : root + "/v1/models";
        String want = localModel(p);
        try {
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(url)).timeout(CHECK_TIMEOUT).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() / 100 != 2) return "Máy chạy model trả HTTP " + r.statusCode() + " (" + url + ")";
            JsonNode list = mapper.readTree(r.body()).path(ollama ? "models" : "data");
            for (JsonNode m : list) if (want.equals(m.path(ollama ? "name" : "id").asText())) return null;
            return "Máy chạy model trả lời nhưng không có model " + want;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "Bị ngắt khi kiểm tra";
        } catch (java.io.IOException | IllegalArgumentException e) {
            return "Không kết nối được tới " + url + ": " + e.getClass().getSimpleName();
        }
    }

    private String checkGateway(Profile p) {
        Set<String> ids;
        try {
            ids = gateway.modelIds();
        } catch (AppException e) {
            return e.getMessage();
        }
        if (ids.isEmpty()) return "Gateway không trả danh sách model (LLM_PROVIDER đang là fake?)";
        return ids.contains(p.name()) || ids.contains(p.model()) ? null : "Gateway không phục vụ model " + p.name() + " / " + p.model();
    }

    // ------------------------------------------------------------------ hiển thị
    public ModelsDto.Health health(Profile p) {
        return new ModelsDto.Health(p.healthStatus(), p.checkedAt() == null ? null : p.checkedAt().toString(), p.consecutiveErrors());
    }

    private ModelsDto.ModelProfile view(Profile p, Map<String, Integer> running) {
        Map<String, Object> caps = p.capabilities();
        Price price = price(p);
        return new ModelsDto.ModelProfile(p.name(), p.label(), p.provider(), p.model(), p.baseUrl(),
                p.secretId() == null ? null : p.secretId().toString(), p.dataClass(), p.tier(),
                new ModelsDto.Capabilities(bool(caps.get("toolUse")), bool(caps.get("json")), bool(caps.get("vision"))),
                p.contextTokens(), p.maxConcurrent(), running.getOrDefault(p.name(), 0), price.input(), price.output(), health(p), p.deviceId());
    }

    /** Số task đang chạy theo model của agent nhận việc */
    private Map<String, Integer> inUse() {
        Map<String, Integer> out = new LinkedHashMap<>();
        jdbc.query("""
                SELECT a.model_profile, count(*) FROM task t JOIN agent a ON a.id = t.assignee_agent_id
                WHERE t.status = 'RUNNING' AND a.model_profile IS NOT NULL GROUP BY a.model_profile""",
                rs -> { out.put(rs.getString(1), rs.getInt(2)); });
        return out;
    }

    private Profile map(ResultSet rs, int i) throws SQLException {
        Timestamp checked = rs.getTimestamp("health_checked_at");
        return new Profile(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("label"), rs.getString("provider"),
                rs.getString("model"), rs.getBoolean("is_local"), rs.getString("base_url"), rs.getObject("secret_id", UUID.class),
                rs.getString("tier"), readMap(rs.getString("caps")), rs.getInt("context_tokens"), rs.getInt("max_concurrent"),
                rs.getString("device_id"), rs.getString("health_status"), checked == null ? null : checked.toInstant(),
                rs.getInt("consecutive_errors"), rs.getString("escalate_to"));
    }

    // ------------------------------------------------------------------ kiểm tra đầu vào
    record Clean(String label, String provider, String model, boolean local, String baseUrl, UUID secretId, String tier,
                 Map<String, Boolean> capabilities, int contextTokens, int maxConcurrent, String deviceId, Long input, Long output) {}

    /**
     * LOCAL cần baseUrl. CLOUD gọi thẳng nhà cung cấp (có baseUrl) cần secretId; CLOUD đi qua gateway (không baseUrl) thì
     * khoá nằm ở gateway nên không bắt chọn bí mật. secretId chỉ là tham chiếu, phải có thật trong bảng secret.
     */
    Clean clean(ModelsDto.ModelProfileInput in) {
        if (in == null) throw bad("Thiếu thông tin model");
        String label = text(in.label(), "Tên hiển thị", 100);
        String provider = text(in.provider(), "Nhà cung cấp", 50).toLowerCase(Locale.ROOT);
        String model = text(in.modelId(), "Mã model", 100);
        String dataClass = in.dataClass() == null ? "" : in.dataClass();
        if (!DATA_CLASSES.contains(dataClass)) throw bad("dataClass phải là LOCAL hoặc CLOUD");
        String tier = in.tier() == null ? "" : in.tier();
        if (!TIERS.contains(tier)) throw bad("tier phải là FAST, BALANCED hoặc POWER");
        boolean isLocal = "LOCAL".equals(dataClass);
        String baseUrl = blankToNull(in.baseUrl());
        if (baseUrl != null) {
            if (baseUrl.length() > 300 || !baseUrl.matches("(?i)https?://[^\\s]+")) throw bad("baseUrl phải là địa chỉ http(s)");
        }
        if (isLocal && baseUrl == null) throw bad("Model LOCAL cần địa chỉ máy chạy (baseUrl)");
        UUID secretId = null;
        if (blankToNull(in.secretId()) != null) {
            try {
                secretId = UUID.fromString(in.secretId().strip());
            } catch (IllegalArgumentException e) {
                throw bad("secretId không hợp lệ");
            }
            Integer n = jdbc.queryForObject("SELECT count(*) FROM secret WHERE id = ?", Integer.class, secretId);
            if (n == null || n == 0) throw bad("Không có bí mật " + secretId);
        }
        if (!isLocal && baseUrl != null && secretId == null) throw bad("Model CLOUD gọi thẳng nhà cung cấp cần chọn một bí mật (khoá API)");
        int ctx = in.contextTokens() == null ? 8192 : in.contextTokens();
        int max = in.maxConcurrent() == null ? 1 : in.maxConcurrent();
        if (ctx < 1 || ctx > 10_000_000) throw bad("contextTokens phải trong khoảng 1–10.000.000");
        if (max < 1 || max > 1000) throw bad("maxConcurrent phải trong khoảng 1–1000");
        if ((in.inputPerMTokMicro() != null && in.inputPerMTokMicro() < 0) || (in.outputPerMTokMicro() != null && in.outputPerMTokMicro() < 0))
            throw bad("Giá không được âm");
        ModelsDto.Capabilities cap = in.capabilities() == null ? new ModelsDto.Capabilities(false, false, false) : in.capabilities();
        Map<String, Boolean> caps = new LinkedHashMap<>();
        caps.put("toolUse", bool(cap.toolUse()));
        caps.put("json", bool(cap.json()));
        caps.put("vision", bool(cap.vision()));
        String device = blankToNull(in.deviceId());
        if (device != null && device.length() > 100) throw bad("deviceId tối đa 100 ký tự");
        return new Clean(label, provider, model, isLocal, baseUrl, secretId, tier, caps, ctx, max, device,
                in.inputPerMTokMicro(), in.outputPerMTokMicro());
    }

    /** id dễ đọc: ollama.qwen3-32b; trùng thì thêm -2, -3... (tối đa 50 ký tự như cột name) */
    private String uniqueName(String provider, String model) {
        String base = slug(provider) + "." + slug(model);
        if (base.length() > 44) base = base.substring(0, 44);
        String name = base;
        for (int n = 2; jdbc.queryForObject("SELECT count(*) FROM model_profile WHERE name = ?", Integer.class, name) > 0; n++) name = base + "-" + n;
        return name;
    }

    static String slug(String s) {
        String a = Normalizer.normalize(s, Normalizer.Form.NFD).replaceAll("\\p{M}", "").replace('đ', 'd').replace('Đ', 'D');
        String out = a.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
        return out.isEmpty() ? "model" : out;
    }

    private Map<String, Object> readMap(String s) {
        try {
            return s == null ? Map.of() : mapper.readValue(s, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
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

    private static boolean bool(Object o) { return Boolean.TRUE.equals(o); }

    private static String blankToNull(String s) { return s == null || s.isBlank() ? null : s.strip(); }

    private static String text(String s, String field, int max) {
        if (s == null || s.isBlank()) throw bad("Cần " + field.toLowerCase(Locale.ROOT));
        String v = s.strip();
        if (v.length() > max) throw bad(field + " tối đa " + max + " ký tự");
        return v;
    }

    static AppException bad(String message) { return new AppException(ErrorCode.VALIDATION, message); }
}
