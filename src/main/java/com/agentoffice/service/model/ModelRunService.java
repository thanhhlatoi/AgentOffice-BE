package com.agentoffice.service.model;

import com.agentoffice.domain.usage.LlmCallException;
import com.agentoffice.client.llm.LlmRequest;
import com.agentoffice.client.llm.LlmResponse;
import com.agentoffice.domain.usage.BudgetExceededException;
import com.agentoffice.domain.usage.CallContext;
import com.agentoffice.domain.usage.CostCalculator;
import com.agentoffice.dto.fe.ModelsDto;
import com.agentoffice.service.llm.MeteredLlmClient;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Gọi thử model và so sánh nhiều model trên cùng prompt. Đây là lần gọi THẬT qua MeteredLlmClient:
 * tốn token với model CLOUD, ghi usage (purpose MODEL_TEST) và bị ngân sách chặn như mọi lần gọi khác.
 * BE tự giới hạn chi phí một lần so sánh (agentoffice.models.comparison-max-micro) chứ không chỉ dựa vào FE hỏi xác nhận.
 */
@Service
public class ModelRunService {
    private static final Logger log = LoggerFactory.getLogger(ModelRunService.class);
    private static final CallContext CONTEXT = new CallContext(null, null, null, null, null, CallContext.Purpose.MODEL_TEST, null);
    static final int MAX_PROMPT = 20_000;
    static final int MAX_OUTPUT_TOKENS = 512;
    /** Ước tính giả định đầu ra ~400 token (như FE) */
    static final int ASSUMED_OUTPUT_TOKENS = 400;
    /** Nhãn dữ liệu mật trong prompt: không được gửi sang model CLOUD */
    private static final Pattern CONFIDENTIAL = Pattern.compile("\\bCONFIDENTIAL\\b|\\[\\s*MẬT\\s*]|TUYỆT MẬT", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    private final MeteredLlmClient llm;
    private final ModelCatalogService catalog;
    private final CostCalculator calculator;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final long maxComparisonMicro;

    public ModelRunService(MeteredLlmClient llm, ModelCatalogService catalog, CostCalculator calculator, JdbcTemplate jdbc,
                           ObjectMapper mapper, Clock clock, @Value("${agentoffice.models.comparison-max-micro:200000}") long maxComparisonMicro) {
        this.llm = llm;
        this.catalog = catalog;
        this.calculator = calculator;
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.clock = clock;
        this.maxComparisonMicro = maxComparisonMicro;
    }

    // ------------------------------------------------------------------ thử một model
    /** Model DOWN thì không gọi, trả error (HTTP 200) như FE mong đợi. Hết ngân sách thì ném 422 (không phải "model hỏng"). */
    public ModelsDto.TestResult test(String modelId, ModelsDto.TestInput in) {
        ModelCatalogService.Profile p = catalog.profile(modelId);
        String prompt = prompt(in == null ? null : in.prompt());
        if (!p.local() && CONFIDENTIAL.matcher(prompt).find())
            throw ModelCatalogService.bad("Prompt có nhãn dữ liệu mật, không gửi sang model CLOUD");
        return call(p, prompt);
    }

    private ModelsDto.TestResult call(ModelCatalogService.Profile p, String prompt) {
        if ("DOWN".equals(p.healthStatus()))
            return new ModelsDto.TestResult(p.name(), "", 0, 0, 0, 0, "Model đang ngừng hoạt động (lần kiểm tra kết nối gần nhất lỗi)");
        long start = System.nanoTime();
        try {
            LlmResponse r = llm.complete(new LlmRequest(p.name(), List.of(new LlmRequest.Msg("user", prompt)), MAX_OUTPUT_TOKENS, CONTEXT));
            ModelCatalogService.Price price = catalog.price(p);
            long cost = calculator.costMicroUsd(r.inputTokens(), r.outputTokens(), price.input(), price.output());
            return new ModelsDto.TestResult(p.name(), r.text() == null ? "" : r.text(), r.inputTokens(), r.outputTokens(), cost, ms(start), null);
        } catch (BudgetExceededException e) {
            throw e;
        } catch (LlmCallException e) {
            return new ModelsDto.TestResult(p.name(), "", 0, 0, 0, ms(start), e.getMessage());
        } catch (RuntimeException e) {
            log.warn("Thử model {} lỗi ngoài dự kiến", p.name(), e);
            return new ModelsDto.TestResult(p.name(), "", 0, 0, 0, ms(start), "Lỗi không phân loại: " + e.getClass().getSimpleName());
        }
    }

    // ------------------------------------------------------------------ so sánh
    /** Ước tính theo giá hiện hành. Model CLOUD chưa có giá thì 400: ước tính 0 sẽ làm FE bỏ qua bước hỏi xác nhận. */
    public ModelsDto.Estimate estimate(ModelsDto.CompareInput in) {
        String prompt = prompt(in == null ? null : in.prompt());
        List<ModelCatalogService.Profile> models = models(in.modelIds(), 1);
        return estimate(prompt, models);
    }

    private ModelsDto.Estimate estimate(String prompt, List<ModelCatalogService.Profile> models) {
        long in = (long) Math.ceil(prompt.length() / 3.5);
        List<ModelsDto.PerModel> per = new ArrayList<>();
        long total = 0;
        for (ModelCatalogService.Profile p : models) {
            ModelCatalogService.Price price = catalog.price(p);
            if (!price.priced() && !p.local()) throw ModelCatalogService.bad("Model " + p.label() + " chưa có giá, không ước tính được chi phí");
            long micro = calculator.costMicroUsd(in, ASSUMED_OUTPUT_TOKENS, price.input(), price.output());
            per.add(new ModelsDto.PerModel(p.name(), micro));
            total = Math.addExact(total, micro);
        }
        return new ModelsDto.Estimate(total, per);
    }

    /** Chạy song song 2–4 model. Kết quả CHƯA lưu (lưu bằng POST /comparisons). Lỗi một model không làm hỏng cả lần so sánh. */
    public ModelsDto.Comparison run(ModelsDto.CompareInput in) {
        String prompt = prompt(in == null ? null : in.prompt());
        List<ModelCatalogService.Profile> models = models(in.modelIds(), 2);
        if (CONFIDENTIAL.matcher(prompt).find() && models.stream().anyMatch(p -> !p.local()))
            throw ModelCatalogService.bad("Prompt có nhãn dữ liệu mật: bỏ model CLOUD khỏi so sánh hoặc bỏ dữ liệu mật");
        ModelsDto.Estimate est = estimate(prompt, models);
        if (est.estimateMicro() > maxComparisonMicro)
            throw ModelCatalogService.bad("Ước tính " + est.estimateMicro() + " micro USD vượt giới hạn một lần so sánh (" + maxComparisonMicro + ")");
        List<ModelsDto.TestResult> results = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<ModelsDto.TestResult>> futures = new ArrayList<>();
            for (ModelCatalogService.Profile p : models) futures.add(pool.submit(() -> callForComparison(p, prompt)));
            for (Future<ModelsDto.TestResult> f : futures) results.add(f.get());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw ModelCatalogService.bad("Bị ngắt khi so sánh");
        } catch (ExecutionException e) {
            throw new IllegalStateException(e.getCause());
        }
        log.info("so sánh {} model, ước tính {} micro USD", models.size(), est.estimateMicro());
        return new ModelsDto.Comparison("run-" + UUID.randomUUID(), prompt, clock.instant().toString(), est.estimateMicro(), results);
    }

    /** Trong so sánh, hết ngân sách chỉ làm model đó lỗi chứ không huỷ kết quả của các model khác */
    private ModelsDto.TestResult callForComparison(ModelCatalogService.Profile p, String prompt) {
        try {
            return call(p, prompt);
        } catch (BudgetExceededException e) {
            return new ModelsDto.TestResult(p.name(), "", 0, 0, 0, 0, "Hết ngân sách: " + e.getMessage());
        }
    }

    @Transactional
    public ModelsDto.Comparison save(ModelsDto.Comparison c) {
        if (c == null) throw ModelCatalogService.bad("Thiếu kết quả so sánh");
        String prompt = prompt(c.prompt());
        List<ModelsDto.TestResult> results = c.results() == null ? List.of() : c.results();
        if (results.isEmpty() || results.size() > 4) throw ModelCatalogService.bad("Kết quả so sánh phải có 1–4 model");
        String json = json(results);
        if (json.length() > 200_000) throw ModelCatalogService.bad("Kết quả so sánh quá lớn");
        UUID id = UUID.randomUUID();
        Timestamp runAt = null;
        try {
            if (c.createdAt() != null) runAt = Timestamp.from(java.time.Instant.parse(c.createdAt()));
        } catch (java.time.format.DateTimeParseException ignored) {
            // thời điểm chạy do FE gửi chỉ để hiển thị; sai định dạng thì bỏ
        }
        jdbc.update("INSERT INTO model_comparison (id, prompt, estimate_micro, results, run_at) VALUES (?, ?, ?, ?::jsonb, ?)",
                id, prompt, Math.max(0, c.estimateMicro()), json, runAt);
        return get(id);
    }

    /** Mới nhất trước, tối đa 50 */
    @Transactional(readOnly = true)
    public List<ModelsDto.Comparison> list() {
        return jdbc.query("SELECT id FROM model_comparison ORDER BY created_at DESC, id LIMIT 50", (rs, i) -> rs.getObject(1, UUID.class))
                .stream().map(this::get).toList();
    }

    private ModelsDto.Comparison get(UUID id) {
        return jdbc.queryForObject("SELECT id, prompt, estimate_micro, results::text AS results, created_at FROM model_comparison WHERE id = ?",
                (rs, i) -> new ModelsDto.Comparison(rs.getString("id"), rs.getString("prompt"), rs.getTimestamp("created_at").toInstant().toString(),
                        rs.getLong("estimate_micro"), readResults(rs.getString("results"))), id);
    }

    // ------------------------------------------------------------------ tiện ích
    private List<ModelCatalogService.Profile> models(List<String> ids, int min) {
        List<String> list = ids == null ? List.of() : ids;
        if (list.size() < min || list.size() > 4) throw ModelCatalogService.bad("Chọn từ " + min + " đến 4 model");
        if (new LinkedHashSet<>(list).size() != list.size()) throw ModelCatalogService.bad("Model bị chọn lặp");
        return list.stream().map(catalog::profile).toList();
    }

    private static String prompt(String p) {
        if (p == null || p.isBlank()) throw ModelCatalogService.bad("Cần prompt");
        if (p.length() > MAX_PROMPT) throw ModelCatalogService.bad("Prompt tối đa " + MAX_PROMPT + " ký tự");
        return p;
    }

    private List<ModelsDto.TestResult> readResults(String s) {
        try {
            return mapper.readValue(s, new TypeReference<List<ModelsDto.TestResult>>() {});
        } catch (JsonProcessingException e) {
            return List.of();
        }
    }

    private String json(Object o) {
        try {
            return mapper.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static long ms(long start) { return (System.nanoTime() - start) / 1_000_000; }
}
