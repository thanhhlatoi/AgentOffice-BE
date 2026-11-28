package com.agentoffice.service.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.agentoffice.client.hermes.HermesBotClient;
import com.agentoffice.exception.AppException;
import com.agentoffice.exception.ErrorCode;
import com.agentoffice.service.notification.DailyReportService.AgentRow;
import com.agentoffice.service.notification.DailyReportService.Facts;
import com.agentoffice.service.notification.DailyReportService.TaskRow;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

class DailyReportServiceTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Instant NOW = Instant.parse("2026-11-07T01:00:00Z");   // 8h sáng giờ Việt Nam
    private static final Facts SOME = new Facts(List.of(new AgentRow("Biên kịch", 2, 1, 1)),
            List.of(new TaskRow("Biên kịch", "Viết kịch bản", "FAILED", "hết model")));
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final HermesBotClient hermes = mock(HermesBotClient.class);
    private Facts facts = SOME;
    private final DailyReportService service = new DailyReportService(jdbc, hermes, true, "bot-1", 1) {
        @Override protected Facts load(Instant since) { return facts; }
    };

    @BeforeEach
    void setUp() { when(hermes.configured()).thenReturn(true); }

    /** Nội dung báo cáo đã lưu vào chuông (cột body của notification). */
    private String sent() {
        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(contains("INSERT INTO notification"), eq(DailyReportService.TYPE), anyString(), text.capture(), anyString());
        return text.getValue();
    }

    @Test void khongCoHoatDongThiKhongGoiAi() {
        facts = new Facts(List.of(), List.of());
        service.generate(NOW);
        verify(hermes, never()).startRun(anyString(), anyString(), anyString());
        assertThat(sent()).contains("Không có hoạt động mới", "08h 07/11");
    }

    @Test void aiVietXongThiGuiBanCuaAi() throws Exception {
        when(hermes.run(anyString())).thenReturn(JSON.readTree("{\"status\":\"running\"}"), JSON.readTree("{\"status\":\"succeeded\",\"output\":\" 📊 Bản đẹp \"}"));
        service.generate(NOW);
        verify(hermes).startRun(eq("bot-1"), anyString(), contains("Viết kịch bản"));
        assertThat(sent()).isEqualTo("📊 Bản đẹp");
    }

    @Test void aiLoiThiVanGuiSoLieuTho() throws Exception {
        when(hermes.run(anyString())).thenReturn(JSON.readTree("{\"status\":\"failed\"}"));
        service.generate(NOW);
        assertThat(sent()).contains("số liệu thô", "Viết kịch bản", "hết model");
    }

    @Test void maySauKhongNhanViecThiVanGuiSoLieuTho() {
        when(hermes.startRun(anyString(), anyString(), anyString())).thenThrow(new AppException(ErrorCode.HERMES_UNAVAILABLE, "mất mạng"));
        service.generate(NOW);
        assertThat(sent()).contains("số liệu thô");
    }

    @Test void chuaCauHinhBotThiBaoRo() {
        var off = new DailyReportService(jdbc, hermes, true, "", 1);
        assertThatThrownBy(off::start).isInstanceOf(AppException.class).hasMessageContaining("HERMES_REPORT_BOT");
    }

    @Test void donBanCuaAiTruocKhiGui() {
        String raw = "```\n📊 Báo cáo\n\nTổng quan: Xong 3 việc. (1-2 câu)\n\n✅ Đã hoàn thành\n• A: x\n\n⏳ Đang làm và đang chờ\nKhông có dữ liệu.\n\n❌ Lỗi cần xử lý\nKhông có dữ liệu.\n```";
        assertThat(DailyReportService.clean(raw)).isEqualTo("📊 Báo cáo\n\nTổng quan: Xong 3 việc.\n\n✅ Đã hoàn thành\n• A: x");
    }

    @Test void promptDanChiDungSoLieu() {
        String p = DailyReportService.prompt("Báo cáo", DailyReportService.renderFacts(SOME));
        assertThat(p).contains("CHỈ dùng số liệu", "Biên kịch: 2 / 1 / 1", "[FAILED] Biên kịch: Viết kịch bản | lỗi: hết model");
    }
}
