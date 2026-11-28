package com.agentoffice.service.usage;

import com.agentoffice.domain.task.TaskContext;
import com.agentoffice.domain.usage.CallContext;
import com.agentoffice.domain.usage.CostCalculator;
import com.agentoffice.dto.usage.UsageEntry;
import com.agentoffice.entity.usage.ModelPrice;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Ghi chi phí của MỘT lượt chạy bot Hermes (bot gọi model cloud qua 9Router, BE không thấy từng request).
 * Đọc từ JSON của run: inputTokens / outputTokens / cachedTokens / model (hermes_admin.py nên trả), còn không thì chỉ có
 * `tokens` (tổng) => tính theo giá CAO hơn trong (input, output) và đánh dấu estimated, vì quy ước của hệ thống là không bao giờ báo thấp hơn thực tế.
 * requestId suy từ runId nên ghi lại lần hai (poll lại, BE restart) không nhân đôi tiền. Lỗi ghi usage không được làm hỏng kết quả task.
 */
@Service
public class HermesUsageRecorder {
    /** Khớp model_price.provider của 9Router (xem OpenAiCompatibleLlmClient.PROVIDER). */
    static final String PROVIDER = "9router";
    private static final Logger log = LoggerFactory.getLogger(HermesUsageRecorder.class);

    private final PriceService prices;
    private final CostCalculator calculator;
    private final UsageRecorder recorder;
    private final BudgetGuard guard;
    private final CallContextEnricher enricher;
    private final Clock clock;

    public HermesUsageRecorder(PriceService prices, CostCalculator calculator, UsageRecorder recorder, BudgetGuard guard,
                               CallContextEnricher enricher, Clock clock) {
        this.prices = prices;
        this.calculator = calculator;
        this.recorder = recorder;
        this.guard = guard;
        this.enricher = enricher;
        this.clock = clock;
    }

    /** Gọi khi run đã ở trạng thái cuối (succeeded|failed|timeout|cancelled); run không tốn token thì không ghi gì. */
    public void record(TaskContext task, String runId, JsonNode run, long latencyMs) {
        try {
            doRecord(task, runId, run, latencyMs);
        } catch (RuntimeException e) {
            log.error("KHÔNG ghi được usage của run {}", runId, e);
        }
    }

    private void doRecord(TaskContext task, String runId, JsonNode run, long latencyMs) {
        long total = Math.max(run.path("tokens").asLong(0), 0);
        long in = Math.max(run.path("inputTokens").asLong(0), 0);
        long out = Math.max(run.path("outputTokens").asLong(0), 0);
        long cached = Math.min(Math.max(run.path("cachedTokens").asLong(0), 0), in);
        boolean split = in + out > 0;
        if (!split && total == 0) return;

        String requested = run.path("model").asText("");
        if (requested.isBlank()) requested = task.agentModelProfile() == null ? "" : task.agentModelProfile();
        if (requested.isBlank()) requested = "unknown";
        PriceService.Resolved m = prices.resolve(requested, PROVIDER);

        Instant at = clock.instant().truncatedTo(ChronoUnit.MICROS);
        Optional<ModelPrice> price = prices.priceAt(m.provider(), m.model(), at);
        long cost = price.isEmpty() ? 0 : split ? splitCost(price.get(), in, out, cached) : upperBoundCost(price.get(), total);
        if (!split) { in = total; out = 0; cached = 0; }

        boolean failed = !"succeeded".equals(run.path("status").asText(""));
        CallContext ctx = enricher.enrich(new CallContext(task.agentId(), task.taskId(), task.goalId(), null, null,
                CallContext.Purpose.AGENT_RUN, UUID.nameUUIDFromBytes(("hermes-run:" + runId).getBytes(StandardCharsets.UTF_8))));
        UsageEntry entry = new UsageEntry(ctx.requestId(), at, ctx.agentId(), ctx.taskId(), ctx.goalId(), ctx.projectId(), ctx.departmentId(),
                m.provider(), m.model(), ctx.purpose().name(), in, out, cached, !split, cost,
                price.map(ModelPrice::getId).orElse(null), price.isPresent(), latencyMs, failed ? "ERROR" : "OK",
                failed ? "HERMES_" + run.path("status").asText("UNKNOWN").toUpperCase() : null);
        if (!recorder.record(entry)) return;      // runId này đã ghi rồi: không cộng ngân sách lần hai
        // Hermes chạy xong mới biết tiền: chưa chặn trước được, nhưng cộng vào ngân sách để hạn mức/cảnh báo phản ánh đúng.
        var reservations = guard.reserve(ctx, 0);
        guard.settle(reservations, cost, in + out);
    }

    /** inputTokens đã gồm cả token cache: phần cache tính giá cache, phần còn lại tính giá input (giống MeteredLlmClient). */
    private long splitCost(ModelPrice p, long in, long out, long cached) {
        long cachedRate = p.getCachedInputMicroPerMtok() != null ? p.getCachedInputMicroPerMtok() : p.getInputMicroPerMtok();
        return Math.addExact(calculator.costMicroUsd(in - cached, out, p.getInputMicroPerMtok(), p.getOutputMicroPerMtok()),
                calculator.costMicroUsd(cached, 0, cachedRate, 0));
    }

    private long upperBoundCost(ModelPrice p, long total) {
        return calculator.costMicroUsd(total, 0, Math.max(p.getInputMicroPerMtok(), p.getOutputMicroPerMtok()), 0);
    }
}
