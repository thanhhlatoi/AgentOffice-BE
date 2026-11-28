package com.agentoffice.service.hermes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.agentoffice.client.hermes.HermesBotClient;
import com.agentoffice.entity.agent.Agent;
import com.agentoffice.exception.AppException;
import com.agentoffice.repository.agent.AgentRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class ChannelOverviewServiceTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final HermesBotClient hermes = mock(HermesBotClient.class);
    private final AgentRepository agents = mock(AgentRepository.class);
    private final UUID id = UUID.randomUUID();
    private final ChannelOverviewService service = new ChannelOverviewService(hermes, agents, JSON, "bot-1");

    @BeforeEach
    void setUp() {
        Agent a = new Agent("Lịch", "Vai trò", "Phòng");
        ReflectionTestUtils.setField(a, "id", id);
        a.setHermesProfile("bot-1");
        when(agents.findByArchivedAtIsNull(any())).thenReturn(List.of(a));
    }

    @Test void traKemAgentId() throws Exception {
        when(hermes.channelsOverview("bot-1")).thenReturn(JSON.readTree("{\"channels\":[]}"));
        assertThat(service.overview().path("agentId").asText()).isEqualTo(id.toString());
    }

    @Test void kiemTraKhongGuiBodyThiGuiObjectRong() throws Exception {
        service.check(null);
        verify(hermes).checkChannels(eq("bot-1"), eq(JSON.createObjectNode()));
    }

    @Test void khongCoAgentGanVoiBotThiBaoRo() {
        when(agents.findByArchivedAtIsNull(any())).thenReturn(List.of());
        assertThatThrownBy(service::overview).isInstanceOf(AppException.class).hasMessageContaining("bot-1");
        verify(hermes, never()).channelsOverview(any());
    }

    @Test void ghepDauCuaProfileYtbVaoKenhWindows() throws Exception {
        var channels = JSON.readTree("""
            [{"name":"A (riêng)","machine":"win"},{"name":"A (riêng)","machine":"ubu"},{"name":"B (riêng)","machine":"win"}]""");
        var profiles = JSON.readTree("""
            [{"name":"A (riêng)","ai_publish":true,"change_thumbnail":true,"change_title":false}]""");
        ChannelOverviewService.annotate(channels, profiles);
        assertThat(channels.get(0).path("aiPublish").asBoolean()).isTrue();
        assertThat(channels.get(0).path("changeThumbnail").asBoolean()).isTrue();
        assertThat(channels.get(0).path("changeTitle").asBoolean()).isFalse();
        assertThat(channels.get(1).has("aiPublish")).isFalse();  // máy khác: không phải profile của app này
        assertThat(channels.get(2).has("aiPublish")).isFalse();  // app không có profile này
    }

    @Test void appProfileYtbTatThiVanTraTongQuan() throws Exception {
        var ytb = mock(com.agentoffice.client.profileytb.ProfileYtbClient.class);
        when(ytb.call(eq("list_profiles"), any())).thenThrow(new AppException(com.agentoffice.exception.ErrorCode.HERMES_UNAVAILABLE, "tắt"));
        when(hermes.channelsOverview("bot-1")).thenReturn(JSON.readTree("{\"channels\":[{\"name\":\"A\",\"machine\":\"win\"}]}"));
        var withApp = new ChannelOverviewService(hermes, agents, JSON, "bot-1", ytb);
        assertThat(withApp.overview().path("channels").get(0).has("aiPublish")).isFalse();
    }

    @Test void chuaCauHinhBotThiBaoRo() {
        var off = new ChannelOverviewService(hermes, agents, JSON, "");
        assertThatThrownBy(off::overview).isInstanceOf(AppException.class).hasMessageContaining("HERMES_CHANNEL_BOT");
    }
}
