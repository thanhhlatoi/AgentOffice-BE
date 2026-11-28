package com.agentoffice.service.hermes;

import com.agentoffice.client.hermes.HermesBotClient;
import com.agentoffice.client.profileytb.ProfileYtbClient;
import com.agentoffice.entity.agent.Agent;
import com.agentoffice.exception.AppException;
import com.agentoffice.exception.ErrorCode;
import com.agentoffice.repository.agent.AgentRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.HashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;

/**
 * Trang Kênh dùng bot quản lý kênh (HERMES_CHANNEL_BOT) và trả kèm agentId để FE gọi các lệnh theo agent.
 * Kênh trên máy Windows được ghép thêm dấu đặt trong app Profile YTB: aiPublish (được AI công khai),
 * changeThumbnail, changeTitle. App chưa mở thì bỏ qua, trang vẫn hiện bình thường.
 */
@Service
public class ChannelOverviewService {
    private static final Logger log = LoggerFactory.getLogger(ChannelOverviewService.class);
    private static final String WINDOWS = "win";

    private final HermesBotClient hermes;
    private final AgentRepository agents;
    private final ObjectMapper mapper;
    private final String bot;
    private final ProfileYtbClient ytb;

    public ChannelOverviewService(HermesBotClient hermes, AgentRepository agents, ObjectMapper mapper, String bot) {
        this(hermes, agents, mapper, bot, null);
    }

    @Autowired
    public ChannelOverviewService(HermesBotClient hermes, AgentRepository agents, ObjectMapper mapper,
                                  @Value("${agentoffice.publish.channel-bot:}") String bot, ProfileYtbClient ytb) {
        this.hermes = hermes;
        this.agents = agents;
        this.mapper = mapper;
        this.bot = bot.trim();
        this.ytb = ytb;
    }

    public JsonNode overview() {
        Agent agent = agent();
        ObjectNode out = hermes.channelsOverview(bot).deepCopy();
        out.put("agentId", agent.getId().toString());
        if (ytb != null) {
            try {
                annotate(out.path("channels"), ytb.call("list_profiles", null));
            } catch (AppException e) {
                log.debug("Không đọc được dấu của Profile YTB: {}", e.getMessage());
            }
        }
        return out;
    }

    /** Ghép dấu của app Profile YTB vào kênh cùng tên trên máy Windows. */
    static void annotate(JsonNode channels, JsonNode profiles) {
        if (!channels.isArray() || !profiles.isArray()) return;
        Map<String, JsonNode> byName = new HashMap<>();
        for (JsonNode p : profiles) byName.put(p.path("name").asText(), p);
        for (JsonNode c : channels) {
            JsonNode p = byName.get(c.path("name").asText());
            if (p == null || !WINDOWS.equals(c.path("machine").asText()) || !(c instanceof ObjectNode row)) continue;
            row.put("aiPublish", p.path("ai_publish").asBoolean(false));
            row.put("changeThumbnail", p.path("change_thumbnail").asBoolean(false));
            row.put("changeTitle", p.path("change_title").asBoolean(false));
        }
    }

    public JsonNode check(JsonNode body) {
        agent();
        return hermes.checkChannels(bot, body != null ? body : mapper.createObjectNode());
    }

    private Agent agent() {
        if (bot.isEmpty()) throw new AppException(ErrorCode.HERMES_NOT_CONFIGURED, "Chưa đặt HERMES_CHANNEL_BOT");
        return agents.findByArchivedAtIsNull(Sort.by("createdAt")).stream()
                .filter(a -> bot.equals(a.getHermesProfile())).findFirst()
                .orElseThrow(() -> new AppException(ErrorCode.CONFLICT, "Không có agent nào gắn với bot '" + bot + "'"));
    }
}
