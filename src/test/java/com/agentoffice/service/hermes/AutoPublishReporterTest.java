package com.agentoffice.service.hermes;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.agentoffice.client.profileytb.ProfileYtbClient;
import com.agentoffice.exception.AppException;
import com.agentoffice.exception.ErrorCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

class AutoPublishReporterTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final ProfileYtbClient tool = mock(ProfileYtbClient.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PublishReportTask report = mock(PublishReportTask.class);
    private final java.time.ZoneId zone = java.time.ZoneId.of("Asia/Ho_Chi_Minh");
    private final AutoPublishReporter reporter = new AutoPublishReporter(tool, jdbc, report, true,
            java.time.Clock.fixed(java.time.LocalDateTime.of(2026, 11, 20, 12, 0).atZone(zone).toInstant(), zone));

    private void app(String json) throws Exception {
        JsonNode node = mapper.readTree(json);
        when(tool.call(eq("auto_publish_status"), any())).thenReturn(node);
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);
    }

    @Test void ghiKetQuaKenhDaXongVaLoiNhungBoQuaKenhDangCho() throws Exception {
        app("{\"day\":\"2026-11-20\",\"channels\":["
                + "{\"name\":\"A\",\"state\":\"done\",\"ok\":2,\"err\":0,\"finishedAt\":\"2026-11-20T03:00:00\"},"
                + "{\"name\":\"B\",\"state\":\"failed\",\"ok\":0,\"err\":0,\"message\":\"Mất mạng\",\"finishedAt\":\"2026-11-20T04:00:00\"},"
                + "{\"name\":\"C\",\"state\":\"queued\",\"scheduledAt\":\"2026-11-20T20:00:00\"},"
                + "{\"name\":\"D\",\"state\":\"running\"}]}");
        assertEquals(2, reporter.sync());
        ArgumentCaptor<Object> args = ArgumentCaptor.forClass(Object.class);
        verify(jdbc, atLeastOnce()).update(anyString(), args.capture(), args.capture(), args.capture(), args.capture(), args.capture());
        var all = args.getAllValues().stream().map(String::valueOf).toList();
        assertTrue(all.contains("publish.done"));
        assertTrue(all.contains("publish.failed"));
        assertTrue(all.stream().anyMatch(s -> s.startsWith("[Tự động] Đã công khai 2 video: A")));
        assertTrue(all.contains("auto-publish:2026-11-20:A:2026-11-20T03:00:00"));
        assertTrue(all.stream().noneMatch(s -> s.contains("auto-publish:2026-11-20:C")));
    }

    @Test void appChuaMoThiBoQuaEm() {
        when(tool.call(eq("auto_publish_status"), any())).thenThrow(new AppException(ErrorCode.HERMES_UNAVAILABLE, "app chưa mở"));
        assertEquals(0, reporter.sync());
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    @Test void khongCoKenhNaoXongThiKhongGhiGi() throws Exception {
        app("{\"day\":\"2026-11-20\",\"channels\":[{\"name\":\"C\",\"state\":\"queued\"}]}");
        assertEquals(0, reporter.sync());
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    private static final String ALL_DONE = "{\"day\":\"2026-11-20\",\"channels\":["
            + "{\"name\":\"A\",\"state\":\"done\",\"ok\":1,\"finishedAt\":\"2026-11-20T03:00:00\"},"
            + "{\"name\":\"B\",\"state\":\"failed\",\"message\":\"Mất mạng\",\"finishedAt\":\"2026-11-20T04:00:00\"}]}";

    @Test void xongHetThiGiaoMotTaskTomTatChoBienTapTruong() throws Exception {
        app(ALL_DONE);
        when(report.send(any(), anyString(), anyString())).thenReturn(java.util.Optional.of(java.util.UUID.randomUUID()));
        reporter.sync();
        ArgumentCaptor<String> input = ArgumentCaptor.forClass(String.class);
        verify(report).send(eq(null), eq("Tự động đăng ngày 2026-11-20: 2 kênh"), input.capture());
        assertTrue(input.getValue().contains("- A: done, đăng 1 video"));
        assertTrue(input.getValue().contains("- B: failed | Mất mạng"));
        verify(jdbc).update(anyString(), eq("auto_publish_report_day"), eq("2026-11-20"));
    }

    @Test void conKenhChuaXongGiuaNgayThiChuaBao() throws Exception {
        app("{\"day\":\"2026-11-20\",\"channels\":[{\"name\":\"A\",\"state\":\"done\",\"finishedAt\":\"x\"},{\"name\":\"B\",\"state\":\"queued\"}]}");
        reporter.sync();
        verify(report, never()).send(any(), anyString(), anyString());
    }

    @Test void daBaoTrongNgayThiKhongBaoLai() throws Exception {
        app(ALL_DONE);
        when(jdbc.queryForList(anyString(), eq(String.class), any(Object[].class))).thenReturn(java.util.List.of("2026-11-20"));
        reporter.sync();
        verify(report, never()).send(any(), anyString(), anyString());
    }
}
