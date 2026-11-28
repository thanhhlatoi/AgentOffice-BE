package com.agentoffice.service.hermes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.agentoffice.client.profileytb.ProfileYtbClient;
import com.agentoffice.exception.AppException;
import com.agentoffice.exception.ErrorCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class ChannelPublishServiceTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final UUID agent = UUID.randomUUID();
    private final HermesSyncService hermes = mock(HermesSyncService.class);
    private final ProfileYtbClient ytb = mock(ProfileYtbClient.class);
    private final org.springframework.jdbc.core.JdbcTemplate jdbc = mock(org.springframework.jdbc.core.JdbcTemplate.class);
    private final List<String> ran = new ArrayList<>();
    private ChannelPublishService service;

    @BeforeEach
    void setUp() throws Exception {
        when(ytb.args()).thenAnswer(i -> JSON.createObjectNode());
        when(hermes.channels(agent)).thenReturn(JSON.readTree("""
            {"channels":[
              {"name":"A (riêng)","machine":"win","imported":false,"hasLink":true,"channelUrl":"u"},
              {"name":"B (riêng)","machine":"win","imported":false,"hasLink":true,"channelUrl":"v"},
              {"name":"Gốc","machine":"win","imported":true,"hasLink":true,"channelUrl":"w"},
              {"name":"Chưa link","machine":"win","imported":false,"hasLink":false},
              {"name":"Ubuntu","machine":"ubu","imported":false,"hasLink":true,"channelUrl":"x"}]}"""));
        service = new ChannelPublishService(hermes, ytb, jdbc, Duration.ZERO) {
            @Override protected Outcome run(String channel, int count) {
                ran.add(channel + ":" + count);
                return new Outcome("done", count, 0, null, null);
            }
        };
    }

    private void waitFinished(ChannelPublishService s) throws Exception {
        for (int i = 0; i < 200 && "running".equals(s.status().state()); i++) Thread.sleep(10);
    }

    private static JsonNode json(String text) throws Exception { return JSON.readTree(text); }

    @Test void chiNhanProfileRiengCoLinkTrenWindows() {
        for (String name : List.of("Gốc", "Chưa link", "Ubuntu", "Không có")) {
            assertThatThrownBy(() -> service.start(agent, List.of(name), 2)).isInstanceOf(AppException.class).hasMessageContaining(name);
        }
        assertThat(ran).isEmpty();
    }

    @Test void chayLanLuotTungKenh() throws Exception {
        service.start(agent, List.of("A (riêng)", "B (riêng)"), 3);
        waitFinished(service);
        assertThat(ran).containsExactly("A (riêng):3", "B (riêng):3");
        assertThat(service.status().state()).isEqualTo("finished");
        assertThat(service.status().items()).extracting(ChannelPublishService.Item::state).containsOnly("done");
    }

    @Test void moiKenhXongDeuGhiThongBao() throws Exception {
        service.start(agent, List.of("A (riêng)", "B (riêng)"), 2);
        waitFinished(service);
        verify(jdbc, org.mockito.Mockito.times(2)).update(org.mockito.ArgumentMatchers.contains("INSERT INTO notification"), any(Object[].class));
    }

    @Test void xongDotThiGiaoMotTaskChoBienTapTruongDoAgentLenLichDungTen() throws Exception {
        var report = mock(PublishReportTask.class);
        service.setReport(report);
        service.start(agent, List.of("A (riêng)", "B (riêng)"), 2);
        waitFinished(service);
        ArgumentCaptor<String> input = ArgumentCaptor.forClass(String.class);
        // Một task cho cả đợt (không phải mỗi kênh); báo cáo chạy sau khi job đánh dấu xong nên chờ tối đa 2 giây
        verify(report, org.mockito.Mockito.timeout(2000).times(1)).send(eq(agent.toString()), eq("Kết quả công khai 2 kênh"), input.capture());
        assertThat(input.getValue()).contains("- A (riêng): done, đăng 2 video").contains("- B (riêng): done, đăng 2 video");
    }

    @Test void goiProfileYtbVoiAgentTrueRoiChoTacVuXong() throws Exception {
        var real = new ChannelPublishService(hermes, ytb, jdbc, Duration.ZERO);
        when(ytb.call(eq("publish"), any(ObjectNode.class), eq(true)))
                .thenReturn(json("{\"task_id\":\"t1\",\"finished\":false}"));
        when(ytb.call(eq("status"), any(ObjectNode.class)))
                .thenReturn(json("{\"finished\":false}"))
                .thenReturn(json("""
                    {"finished":true,"status":"SUCCESS","runs":[{"profile":"A (riêng)","status":"SUCCESS",
                     "result":"Xong 2/2 video; Tạo mới trước khi công khai: 2/2 title mới","error":""}]}"""));
        real.start(agent, List.of("A (riêng)"), 2);
        waitFinished(real);
        ArgumentCaptor<ObjectNode> args = ArgumentCaptor.forClass(ObjectNode.class);
        verify(ytb).call(eq("publish"), args.capture(), eq(true));
        assertThat(args.getValue().path("profile").asText()).isEqualTo("A (riêng)");
        assertThat(args.getValue().path("max_videos").asInt()).isEqualTo(2);
        var item = real.status().items().get(0);
        assertThat(item.state()).isEqualTo("done");
        assertThat(item.ok()).isEqualTo(2);
        assertThat(item.message()).contains("Tạo mới trước khi công khai");
    }

    @Test void appTuChoiThiKhongCongKhai() throws Exception {
        var real = new ChannelPublishService(hermes, ytb, jdbc, Duration.ZERO);
        when(ytb.call(eq("publish"), any(ObjectNode.class), anyBoolean()))
                .thenThrow(new AppException(ErrorCode.VALIDATION, "Không được công khai: chưa tích 'AI công khai'"));
        real.start(agent, List.of("B (riêng)"), 1);
        waitFinished(real);
        var item = real.status().items().get(0);
        assertThat(item.state()).isEqualTo("blocked");
        assertThat(item.message()).contains("AI công khai");
    }

    @Test void docKetQuaCuaApp() throws Exception {
        var partial = ChannelPublishService.outcome(json("""
            {"runs":[{"status":"SUCCESS","result":"Xong 1/3 video, bỏ qua 2; Thiếu thumbnail cho #12, #13","error":""}]}"""));
        assertThat(partial.state()).isEqualTo("partial");
        assertThat(partial.ok()).isEqualTo(1);
        assertThat(partial.err()).isEqualTo(2);

        var spam = ChannelPublishService.outcome(json("""
            {"runs":[{"status":"FAILED","result":"","error":"Chống spam: giờ này trùng giờ đã công khai 2026-11-13 lúc 20:05"}]}"""));
        assertThat(spam.state()).isEqualTo("blocked");
        assertThat(spam.message()).contains("20:05");

        var notTicked = ChannelPublishService.outcome(json("""
            {"runs":[{"status":"CANCELLED","result":"Bỏ qua: profile chưa được tích 'AI công khai' trong app","error":""}]}"""));
        assertThat(notTicked.state()).isEqualTo("blocked");

        assertThat(ChannelPublishService.outcome(json("""
            {"runs":[{"status":"SUCCESS","result":"Xong 0/0 video","error":""}]}""")).state()).isEqualTo("no-drafts");

        var failed = ChannelPublishService.outcome(json("""
            {"runs":[{"status":"FAILED","result":"","error":"Profile chưa đăng nhập YouTube"}]}"""));
        assertThat(failed.state()).isEqualTo("failed");
        assertThat(failed.message()).isEqualTo("Profile chưa đăng nhập YouTube");

        var errors = ChannelPublishService.outcome(json("""
            {"runs":[{"status":"FAILED","result":"","error":"Xong 1/2 video, lỗi 1; #12: Dialog mở sai video"}]}"""));
        assertThat(errors.state()).isEqualTo("partial");
        assertThat(errors.ok()).isEqualTo(1);
    }

    @Test void tieuDeThongBaoTheoKetQua() {
        var ok = new ChannelPublishService.Outcome("done", 2, 0, 5, null);
        assertThat(ChannelPublishService.resultTitle("A", ok)).isEqualTo("Đã công khai 2 video: A");
        assertThat(ChannelPublishService.resultBody(ok)).isEqualTo("Còn 5 nháp.");
        var blocked = new ChannelPublishService.Outcome("blocked", 0, 0, null, "Trùng giờ");
        assertThat(ChannelPublishService.resultTitle("A", blocked)).isEqualTo("Chưa công khai được: A");
        assertThat(ChannelPublishService.resultBody(blocked)).isEqualTo("Trùng giờ");
    }
}
