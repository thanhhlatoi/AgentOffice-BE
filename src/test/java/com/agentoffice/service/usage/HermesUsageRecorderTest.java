package com.agentoffice.service.usage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.agentoffice.domain.task.TaskContext;
import com.agentoffice.domain.usage.CallContext;
import com.agentoffice.domain.usage.CostCalculator;
import com.agentoffice.dto.usage.UsageEntry;
import com.agentoffice.entity.usage.ModelPrice;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class HermesUsageRecorderTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final PriceService prices = mock(PriceService.class);
    private final UsageRecorder recorder = mock(UsageRecorder.class);
    private final BudgetGuard guard = mock(BudgetGuard.class);
    private final CallContextEnricher enricher = mock(CallContextEnricher.class);
    private final HermesUsageRecorder usage = new HermesUsageRecorder(prices, new CostCalculator(), recorder, guard, enricher,
            Clock.fixed(Instant.parse("2026-11-11T00:00:00Z"), ZoneOffset.UTC));
    private final TaskContext task = new TaskContext(UUID.randomUUID(), UUID.randomUUID(), "cloud.mid", UUID.randomUUID(), "t", "i", 0, 0, () -> false);

    HermesUsageRecorderTest() {
        when(enricher.enrich(any())).thenAnswer(i -> i.getArgument(0));
        when(prices.resolve("cloud.mid", "9router")).thenReturn(new PriceService.Resolved("9router", "mid-combo"));
        when(recorder.record(any())).thenReturn(true);
        when(guard.reserve(any(), anyLong())).thenReturn(List.of());
        // 3 USD / 15 USD mỗi triệu token vào/ra, cache 0.3 USD
        when(prices.priceAt(any(), any(), any())).thenReturn(Optional.of(
                new ModelPrice("9router", "mid-combo", 3_000_000L, 15_000_000L, 300_000L, Instant.EPOCH, false, null)));
    }

    private UsageEntry recorded(String runJson) throws Exception {
        usage.record(task, "run-1", JSON.readTree(runJson), 1234);
        ArgumentCaptor<UsageEntry> c = ArgumentCaptor.forClass(UsageEntry.class);
        verify(recorder).record(c.capture());
        return c.getValue();
    }

    @Test void coTachVaoRaThiTinhDungGiaTungPhan() throws Exception {
        // 1M vào (400k cache) + 100k ra: 600k*3 + 400k*0.3 + 100k*15 = 1.8 + 0.12 + 1.5 = 3.42 USD
        UsageEntry e = recorded("{\"status\":\"succeeded\",\"inputTokens\":1000000,\"cachedTokens\":400000,\"outputTokens\":100000}");
        assertThat(e.costMicroUsd()).isEqualTo(3_420_000L);
        assertThat(e.estimated()).isFalse();
        assertThat(e.priced()).isTrue();
        assertThat(e.provider()).isEqualTo("9router");
        assertThat(e.model()).isEqualTo("mid-combo");
        assertThat(e.status()).isEqualTo("OK");
        assertThat(e.agentId()).isEqualTo(task.agentId());
    }

    @Test void chiCoTongTokenThiTinhTheoGiaCaoVaDanhDauUocLuong() throws Exception {
        UsageEntry e = recorded("{\"status\":\"succeeded\",\"tokens\":1000000}");
        assertThat(e.costMicroUsd()).isEqualTo(15_000_000L);      // giá ra (cao hơn) x 1M, không bao giờ thấp hơn thực tế
        assertThat(e.estimated()).isTrue();
        assertThat(e.promptTokens()).isEqualTo(1_000_000L);
    }

    @Test void runLoiVanGhiTienDaTieu() throws Exception {
        UsageEntry e = recorded("{\"status\":\"timeout\",\"tokens\":1000}");
        assertThat(e.status()).isEqualTo("ERROR");
        assertThat(e.errorCode()).isEqualTo("HERMES_TIMEOUT");
        assertThat(e.costMicroUsd()).isPositive();
    }

    @Test void chuaCoGiaThiGhiChuaTinhGia() throws Exception {
        when(prices.priceAt(any(), any(), any())).thenReturn(Optional.empty());
        UsageEntry e = recorded("{\"status\":\"succeeded\",\"tokens\":500}");
        assertThat(e.priced()).isFalse();
        assertThat(e.costMicroUsd()).isZero();
    }

    @Test void runKhongTonTokenThiKhongGhiGi() throws Exception {
        usage.record(task, "run-1", JSON.readTree("{\"status\":\"cancelled\"}"), 1);
        verify(recorder, never()).record(any());
    }

    @Test void ghiTrungRunIdThiKhongCongNganSachLanHai() throws Exception {
        when(recorder.record(any())).thenReturn(false);
        usage.record(task, "run-1", JSON.readTree("{\"status\":\"succeeded\",\"tokens\":500}"), 1);
        verify(guard, never()).settle(any(), anyLong(), anyLong());
    }

    @Test void loiGhiUsageKhongLamHongKetQuaTask() throws Exception {
        when(recorder.record(any())).thenThrow(new IllegalStateException("db"));
        usage.record(task, "run-1", JSON.readTree("{\"status\":\"succeeded\",\"tokens\":500}"), 1);   // không ném
    }

    @Test void requestIdOnDinhTheoRunId() throws Exception {
        UsageEntry a = recorded("{\"status\":\"succeeded\",\"tokens\":10}");
        assertThat(a.requestId()).isEqualTo(java.util.UUID.nameUUIDFromBytes("hermes-run:run-1".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertThat(CallContext.Purpose.valueOf(a.purpose())).isEqualTo(CallContext.Purpose.AGENT_RUN);
    }
}
