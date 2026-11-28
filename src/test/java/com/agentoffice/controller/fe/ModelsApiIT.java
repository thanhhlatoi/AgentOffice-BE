package com.agentoffice.controller.fe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.agentoffice.domain.event.EventTypes;
import com.agentoffice.entity.agent.Agent;
import com.agentoffice.support.PostgresIT;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

/**
 * Model và định tuyến trên Postgres thật, LLM giả (provider=fake), Hermes tắt.
 * model_profile / model_price không bị dọn giữa các test nên mỗi test tự tạo hồ sơ với mã model riêng.
 */
@AutoConfigureMockMvc
class ModelsApiIT extends PostgresIT {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    private ResultActions send(String method, String path, String body) throws Exception {
        return mvc.perform(MockMvcRequestBuilders.request(method, java.net.URI.create(path))
                .contentType(MediaType.APPLICATION_JSON).content(body == null ? "" : body));
    }

    private JsonNode body(ResultActions r) throws Exception {
        return json.readTree(r.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    // BE không ghi trường null vào JSON (FE coi thiếu = null)
    private static String unique() { return UUID.randomUUID().toString().substring(0, 8); }

    /** Hồ sơ LOCAL trỏ vào cổng không có ai nghe: kiểm tra kết nối chắc chắn lỗi */
    private String localModel(String baseUrl) throws Exception {
        String in = """
                {"label":"Local %1$s","provider":"ollama","modelId":"test-%1$s:7b","baseUrl":"%2$s","secretId":null,"dataClass":"LOCAL",
                 "tier":"FAST","capabilities":{"toolUse":true,"json":true,"vision":false},"contextTokens":8000,"maxConcurrent":2,
                 "inputPerMTokMicro":0,"outputPerMTokMicro":0,"deviceId":"ai-pc"}""".formatted(unique(), baseUrl);
        return body(send("POST", "/api/fe/models", in).andExpect(status().isCreated())).path("id").asText();
    }

    private Agent agentWithModel(String model) {
        Agent a = agent("Agent " + unique());
        a.setModelProfile(model);
        return agentRepo.saveAndFlush(a);
    }

    @Test void seedProfilesHaveTiersPricesAndHealth() throws Exception {
        JsonNode list = body(mvc.perform(get("/api/fe/models")).andExpect(status().isOk()));
        JsonNode mid = null, small = null;
        for (JsonNode m : list) {
            if ("cloud.mid".equals(m.path("id").asText())) mid = m;
            if ("local.small".equals(m.path("id").asText())) small = m;
        }
        assertThat(mid).isNotNull();
        assertThat(mid.path("dataClass").asText()).isEqualTo("CLOUD");
        assertThat(mid.path("tier").asText()).isEqualTo("BALANCED");
        assertThat(mid.path("inputPerMTokMicro").asLong()).isEqualTo(3_000_000L);           // giá đọc từ model_price
        assertThat(mid.path("health").path("status").asText()).isEqualTo("UP");
        assertThat(mid.path("health").path("checkedAt").isMissingNode()).isTrue();                     // chưa kiểm tra lần nào
        assertThat(small.path("dataClass").asText()).isEqualTo("LOCAL");
        assertThat(small.path("label").asText()).isEqualTo("Local nhỏ (Ollama)");
    }

    @Test void createValidatesAndPriceChangesAppendNewPriceRow() throws Exception {
        String u = unique();
        String base = """
                {"label":"Cloud %s","provider":"acme","modelId":"acme-%s","baseUrl":%s,"secretId":%s,"dataClass":"%s","tier":"POWER",
                 "capabilities":{"toolUse":true,"json":true,"vision":true},"contextTokens":100000,"maxConcurrent":3,
                 "inputPerMTokMicro":%d,"outputPerMTokMicro":5000000}""";
        send("POST", "/api/fe/models", base.formatted(u, u, "null", "null", "LOCAL", 1)).andExpect(status().isBadRequest());           // LOCAL thiếu baseUrl
        send("POST", "/api/fe/models", base.formatted(u, u, "\"https://api.acme.ai\"", "null", "CLOUD", 1)).andExpect(status().isBadRequest()); // gọi thẳng, thiếu bí mật
        send("POST", "/api/fe/models", base.formatted(u, u, "null", "\"" + UUID.randomUUID() + "\"", "CLOUD", 1)).andExpect(status().isBadRequest()); // bí mật không có

        JsonNode created = body(send("POST", "/api/fe/models", base.formatted(u, u, "null", "null", "CLOUD", 1_000_000)).andExpect(status().isCreated()));
        String id = created.path("id").asText();
        assertThat(id).isEqualTo("acme.acme-" + u);
        assertThat(created.path("inputPerMTokMicro").asLong()).isEqualTo(1_000_000L);

        send("PUT", "/api/fe/models/" + id, base.formatted("Mới " + u, u, "null", "null", "CLOUD", 2_000_000)).andExpect(status().isOk())
                .andExpect(jsonPath("$.label").value("Cloud Mới " + u)).andExpect(jsonPath("$.inputPerMTokMicro").value(2_000_000));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM model_price WHERE provider = 'acme' AND model = ?", Long.class, "acme-" + u)).isEqualTo(2);
        send("PUT", "/api/fe/models/khong-co", base.formatted(u, u, "null", "null", "CLOUD", 1)).andExpect(status().isNotFound());
    }

    @Test void failedCheckMarksModelDownAndPublishesHealthEvent() throws Exception {
        String id = localModel("http://127.0.0.1:9");
        send("POST", "/api/fe/models/" + id + "/check", null).andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(false)).andExpect(jsonPath("$.health.status").value("DOWN"))
                .andExpect(jsonPath("$.health.consecutiveErrors").value(1));
        send("POST", "/api/fe/models/" + id + "/check", null).andExpect(jsonPath("$.health.consecutiveErrors").value(2));
        assertThat(eventTypes()).contains(EventTypes.MODEL_HEALTH_CHANGED);
        // gateway của test là fake: không có danh sách model nên kiểm tra CLOUD báo lỗi rõ chứ không giả vờ UP
        send("POST", "/api/fe/models/cloud.cheap/check", null).andExpect(jsonPath("$.ok").value(false));
        jdbc.update("UPDATE model_profile SET health_status = 'UP', consecutive_errors = 0, health_checked_at = NULL WHERE name = 'cloud.cheap'");
    }

    @Test void policyResolvesThroughPrivacyAndHealth() throws Exception {
        Agent a = agentWithModel("local.small");
        String path = "/api/fe/agents/" + a.getId() + "/model-policy";
        send("GET", path, null).andExpect(status().isOk())                                      // chưa lưu: leo thang theo escalate_to của V8
                .andExpect(jsonPath("$.primaryId").value("local.small")).andExpect(jsonPath("$.escalationId").value("local.strong"))
                .andExpect(jsonPath("$.routing").value("FIXED")).andExpect(jsonPath("$.resolved.modelId").value("local.small"));

        send("PUT", path, "{\"primaryId\":\"cloud.mid\",\"fallbackIds\":[\"local.small\"],\"escalationId\":null,\"routing\":\"FIXED\",\"privacy\":\"LOCAL_ONLY\"}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.resolved.modelId").value("local.small"))   // LOCAL_ONLY bỏ qua cloud
                .andExpect(jsonPath("$.resolved.blockedBy").doesNotExist());
        assertThat(jdbc.queryForObject("SELECT model_profile FROM agent WHERE id = ?", String.class, a.getId())).isEqualTo("cloud.mid");

        String down = localModel("http://127.0.0.1:9");
        jdbc.update("UPDATE model_profile SET health_status = 'DOWN' WHERE name = ?", down);
        JsonNode blocked = body(send("PUT", path, "{\"primaryId\":\"cloud.mid\",\"fallbackIds\":[\"" + down + "\"],\"routing\":\"FIXED\",\"privacy\":\"LOCAL_ONLY\"}"));
        assertThat(blocked.path("resolved").path("modelId").isMissingNode()).isTrue();                 // không bao giờ rơi xuống cloud
        assertThat(blocked.path("resolved").path("blockedBy").asText()).contains("CLOUD").contains("ngừng hoạt động");

        send("PUT", path, "{\"primaryId\":\"cloud.mid\",\"fallbackIds\":[\"cloud.mid\"],\"routing\":\"FIXED\",\"privacy\":\"ANY\"}").andExpect(status().isBadRequest());
        send("PUT", path, "{\"primaryId\":\"khong-co\",\"fallbackIds\":[],\"routing\":\"FIXED\",\"privacy\":\"ANY\"}").andExpect(status().isBadRequest());
        send("PUT", path, "{\"primaryId\":\"cloud.mid\",\"fallbackIds\":[],\"routing\":\"AUTO\",\"privacy\":\"ANY\"}").andExpect(status().isBadRequest());
        mvc.perform(get("/api/fe/model-policies")).andExpect(jsonPath("$[0].agentId").value(a.getId().toString()));
    }

    @Test void routingRulesReplaceAllAndSimulationRespectsPrivacy() throws Exception {
        String rules = """
                {"rules":[{"name":"Gấp, ngắn","when":{"priority":"HIGH","maxTokens":4000},"modelId":"cloud.cheap"},
                          {"name":"Mật","when":{"dataClass":"CONFIDENTIAL"},"modelId":"local.strong"},
                          {"name":"Còn lại","when":{},"modelId":"local.small"}]}""";
        JsonNode saved = body(send("PUT", "/api/fe/routing-rules", rules).andExpect(status().isOk()));
        assertThat(saved).extracting(r -> r.path("order").asInt()).containsExactly(1, 2, 3);
        String firstRule = saved.get(0).path("id").asText();

        send("PUT", "/api/fe/routing-rules", "{\"rules\":[{\"name\":\"x\",\"when\":{},\"modelId\":\"khong-co\"}]}").andExpect(status().isBadRequest());
        send("PUT", "/api/fe/routing-rules", "{\"rules\":[{\"name\":\"x\",\"when\":{\"gio\":1},\"modelId\":\"local.small\"}]}").andExpect(status().isBadRequest());
        mvc.perform(get("/api/fe/routing-rules")).andExpect(jsonPath("$.length()").value(3));    // lần lỗi không đổi gì

        Agent a = agentWithModel("local.small");
        send("PUT", "/api/fe/agents/" + a.getId() + "/model-policy",
                "{\"primaryId\":\"local.small\",\"fallbackIds\":[],\"routing\":\"RULES\",\"privacy\":\"LOCAL_ONLY\"}").andExpect(status().isOk());
        String sim = "{\"agentId\":\"%s\",\"priority\":\"%s\",\"tokens\":%d,\"dataClass\":\"%s\"}";
        JsonNode hit = body(send("POST", "/api/fe/routing/simulate", sim.formatted(a.getId(), "HIGH", 1000, "PUBLIC")).andExpect(status().isOk()));
        assertThat(hit.path("modelId").isMissingNode()).isTrue();                                      // luật chọn cloud nhưng agent chỉ local
        assertThat(hit.path("ruleId").asText()).isEqualTo(firstRule);
        assertThat(hit.path("explanation").asText()).contains("bị chặn");
        send("POST", "/api/fe/routing/simulate", sim.formatted(a.getId(), "NORMAL", 1000, "PUBLIC"))
                .andExpect(jsonPath("$.modelId").value("local.small")).andExpect(jsonPath("$.explanation").value("Khớp luật 3 \"Còn lại\"."));

        Agent fixed = agentWithModel("local.small");
        send("POST", "/api/fe/routing/simulate", sim.formatted(fixed.getId(), "HIGH", 1000, "PUBLIC"))
                .andExpect(jsonPath("$.modelId").value("local.small")).andExpect(jsonPath("$.ruleId").doesNotExist());
    }

    @Test void testCompareAndSaveComparisons() throws Exception {
        send("POST", "/api/fe/models/cloud.cheap/test", "{\"prompt\":\"xin chào\"}").andExpect(status().isOk())
                .andExpect(jsonPath("$.output").value("[fake] xin chào")).andExpect(jsonPath("$.error").doesNotExist())
                .andExpect(jsonPath("$.costMicro").isNumber());
        String down = localModel("http://127.0.0.1:9");
        jdbc.update("UPDATE model_profile SET health_status = 'DOWN' WHERE name = ?", down);
        send("POST", "/api/fe/models/" + down + "/test", "{\"prompt\":\"xin chào\"}").andExpect(status().isOk())
                .andExpect(jsonPath("$.output").value("")).andExpect(jsonPath("$.error").isNotEmpty());   // không gọi model DOWN

        JsonNode est = body(send("POST", "/api/fe/comparisons/estimate", "{\"prompt\":\"Tóm tắt báo cáo quý\",\"modelIds\":[\"cloud.cheap\",\"cloud.mid\"]}")
                .andExpect(status().isOk()));
        assertThat(est.path("perModel")).hasSize(2);
        assertThat(est.path("estimateMicro").asLong()).isEqualTo(est.path("perModel").get(0).path("micro").asLong() + est.path("perModel").get(1).path("micro").asLong())
                .isPositive();

        send("POST", "/api/fe/comparisons/run", "{\"prompt\":\"a\",\"modelIds\":[\"cloud.cheap\"]}").andExpect(status().isBadRequest());
        send("POST", "/api/fe/comparisons/run", "{\"prompt\":\"Hợp đồng CONFIDENTIAL\",\"modelIds\":[\"cloud.cheap\",\"local.small\"]}").andExpect(status().isBadRequest());
        JsonNode run = body(send("POST", "/api/fe/comparisons/run", "{\"prompt\":\"Chào\",\"modelIds\":[\"cloud.cheap\",\"cloud.mid\"]}").andExpect(status().isOk()));
        assertThat(run.path("results")).extracting(r -> r.path("modelId").asText()).containsExactly("cloud.cheap", "cloud.mid");

        String id = body(send("POST", "/api/fe/comparisons", run.toString()).andExpect(status().isCreated())).path("id").asText();
        assertThat(id).isNotEqualTo(run.path("id").asText());                                    // BE cấp id mới
        mvc.perform(get("/api/fe/comparisons")).andExpect(jsonPath("$[0].id").value(id))
                .andExpect(jsonPath("$[0].results[1].modelId").value("cloud.mid"));
    }

    @Test void unpricedCloudModelCannotBeEstimated() throws Exception {
        String u = unique();
        String id = body(send("POST", "/api/fe/models", """
                {"label":"Không giá %1$s","provider":"acme","modelId":"nop-%1$s","dataClass":"CLOUD","tier":"FAST",
                 "capabilities":{"toolUse":false,"json":false,"vision":false},"contextTokens":1000,"maxConcurrent":1}""".formatted(u))
                .andExpect(status().isCreated())).path("id").asText();
        send("POST", "/api/fe/comparisons/estimate", "{\"prompt\":\"x\",\"modelIds\":[\"" + id + "\"]}").andExpect(status().isBadRequest());
    }
}
