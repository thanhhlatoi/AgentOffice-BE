package com.agentoffice.controller.fe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.agentoffice.domain.event.EventTypes;
import com.agentoffice.entity.agent.Agent;
import com.agentoffice.support.PostgresIT;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** Mẫu agent trên Postgres thật. agent_template không bị dọn giữa các test nên mỗi test tự tạo mẫu riêng. */
@AutoConfigureMockMvc
class TemplateApiIT extends PostgresIT {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    private ResultActions post(String path, String body) throws Exception {
        return mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private String tool(String name) { return jdbc.queryForObject("SELECT id::text FROM tool WHERE name = ?", String.class, name); }

    private String input(String name, String toolsJson) {
        return """
                {"name":"%s","group":"Nội dung","description":"d","systemPrompt":"Bạn viết cho kênh {{kenh}}. Giữ {{secret:YT}}.",
                 "promptNotes":[{"section":"Vai trò","note":"n"}],
                 "variables":[{"key":"kenh","label":"Tên kênh","default":"","required":true},{"key":"ngon_ngu","label":"Ngôn ngữ","default":"vi"}],
                 "suggestedTools":%s,"modelRequirement":{"preferLocal":true,"needsToolUse":false,"minTier":"FAST"}}"""
                .formatted(name, toolsJson);
    }

    private String createTemplate(String name) throws Exception {
        String body = post("/api/fe/templates", input(name, "[]")).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return json.readTree(body).path("id").asText();
    }

    private static String unique(String base) { return base + " " + UUID.randomUUID().toString().substring(0, 6); }

    @Test void builtinTemplatesAreLockedWithToolIdsAndCannotBeDeleted() throws Exception {
        String body = mvc.perform(get("/api/fe/templates")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        JsonNode builtin = null;
        for (JsonNode t : json.readTree(body)) if ("BUILTIN".equals(t.path("kind").asText()) && t.path("suggestedTools").size() > 0) { builtin = t; break; }
        assertThat(builtin).isNotNull();
        assertThat(builtin.path("locked").asBoolean()).isTrue();
        UUID.fromString(builtin.path("suggestedTools").get(0).path("toolId").asText());          // tên tool đã đổi thành id
        mvc.perform(delete("/api/fe/templates/" + builtin.path("id").asText())).andExpect(status().isForbidden());
    }

    @Test void createCloneDelete() throws Exception {
        String name = unique("Biên kịch");
        String id = createTemplate(name);
        mvc.perform(get("/api/fe/templates/" + id)).andExpect(status().isOk())
                .andExpect(jsonPath("$.kind").value("MINE")).andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.variables[1].default").value("vi"))
                .andExpect(jsonPath("$.modelRequirement.minTier").value("FAST"));
        post("/api/fe/templates/" + id + "/clone", "").andExpect(status().isCreated())
                .andExpect(jsonPath("$.name").value(name + " (bản của tôi)")).andExpect(jsonPath("$.locked").value(false));
        mvc.perform(delete("/api/fe/templates/" + id)).andExpect(status().isNoContent());
        mvc.perform(get("/api/fe/templates/" + id)).andExpect(status().isNotFound());
    }

    @Test void importIsUntrustedDropsScopesAndUnknownTools() throws Exception {
        String tools = "[{\"toolId\":\"%s\",\"scope\":{\"pathPrefix\":\"/etc/\",\"maxRows\":9}},{\"toolId\":\"khong-co\",\"scope\":{}}]".formatted(tool("web_search"));
        post("/api/fe/templates/import", input(unique("Nhập"), tools)).andExpect(status().isCreated())
                .andExpect(jsonPath("$.kind").value("IMPORTED")).andExpect(jsonPath("$.group").value("Đã nhập"))
                .andExpect(jsonPath("$.suggestedTools.length()").value(1))
                .andExpect(jsonPath("$.suggestedTools[0].scope").isEmpty());
    }

    @Test void saveAsTemplateKeepsOnlyNumbersAndBooleans() throws Exception {
        Agent a = agent("Nguồn");
        String tools = "[{\"toolId\":\"%s\",\"scope\":{\"pathPrefix\":\"/data/x\",\"maxRows\":50,\"overwrite\":false,\"tables\":[\"a\"]}}]".formatted(tool("web_search"));
        post("/api/fe/agents/" + a.getId() + "/save-as-template", input(unique("Từ agent"), tools)).andExpect(status().isCreated())
                .andExpect(jsonPath("$.suggestedTools[0].scope.maxRows").value(50))
                .andExpect(jsonPath("$.suggestedTools[0].scope.overwrite").value(false))
                .andExpect(jsonPath("$.suggestedTools[0].scope.pathPrefix").doesNotExist())
                .andExpect(jsonPath("$.suggestedTools[0].scope.tables").doesNotExist());
    }

    @Test void instantiateIsOneTransactionWithOnlyRequestedGrants() throws Exception {
        // mẫu đề xuất web_search nhưng request chỉ cấp web_fetch: agent chỉ có web_fetch
        String tpl = json.readTree(post("/api/fe/templates", input(unique("Mẫu tạo"), "[{\"toolId\":\"%s\",\"scope\":{}}]".formatted(tool("web_search"))))
                .andReturn().getResponse().getContentAsString()).path("id").asText();
        String body = """
                {"name":"Biên kịch A","role":"","departmentId":null,"variables":{"kenh":"Kênh X"},
                 "model":{"primaryId":"local.small","fallbackIds":[],"escalationId":null,"routing":"FIXED","privacy":"ANY"},
                 "grants":[{"toolId":"%s","scope":{},"limits":{},"alwaysApprove":false}],
                 "collections":[],"namespaces":[],"memoryPolicy":{"enabled":false,"autoLoad":5,"autoSummarize":false,"requireReview":true},
                 "dailyBudgetMicro":1500000}""".formatted(tool("web_fetch"));
        String agentId = json.readTree(post("/api/fe/templates/" + tpl + "/instantiate", body).andExpect(status().isCreated())
                .andExpect(jsonPath("$.agent.name").value("Biên kịch A"))
                .andReturn().getResponse().getContentAsString()).path("agent").path("id").asText();
        UUID id = UUID.fromString(agentId);

        assertThat(jdbc.queryForObject("SELECT system_prompt FROM agent WHERE id = ?", String.class, id))
                .isEqualTo("Bạn viết cho kênh Kênh X. Giữ {{secret:YT}}.");                     // chỉ thay biến đã khai báo
        assertThat(jdbc.queryForObject("SELECT model_profile FROM agent WHERE id = ?", String.class, id)).isEqualTo("local.small");
        assertThat(jdbc.queryForList("SELECT t.name FROM agent_tool_grant g JOIN tool t ON t.id = g.tool_id WHERE g.agent_id = ?", String.class, id))
                .containsExactly("web_fetch");
        assertThat(jdbc.queryForObject("SELECT limit_micro_usd FROM budget WHERE scope_type = 'AGENT' AND scope_id = ? AND period = 'DAY'", Long.class, id))
                .isEqualTo(1_500_000L);
        assertThat(eventTypes()).contains(EventTypes.TEMPLATE_INSTANTIATED);
        mvc.perform(get("/api/fe/templates/" + tpl + "/agents")).andExpect(jsonPath("$[0].id").value(agentId));
    }

    @Test void instantiateFailsWithoutCreatingAnything() throws Exception {
        String tpl = createTemplate(unique("Mẫu lỗi"));
        String noVar = "{\"name\":\"A\",\"variables\":{},\"grants\":[]}";
        post("/api/fe/templates/" + tpl + "/instantiate", noVar).andExpect(status().isBadRequest());
        String disabled = "{\"name\":\"A\",\"variables\":{\"kenh\":\"K\"},\"grants\":[{\"toolId\":\"%s\",\"scope\":{},\"limits\":{},\"alwaysApprove\":false}]}"
                .formatted(tool("sandbox_run"));                                                // tool tắt sẵn ở seed V8
        post("/api/fe/templates/" + tpl + "/instantiate", disabled).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.reasonCode").value("TOOL_DISABLED"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM agent", Long.class)).isZero();
    }

    @Test void templateSyncRebuildsPromptAndNeverTouchesGrants() throws Exception {
        String tpl = createTemplate(unique("Mẫu đồng bộ"));
        String agentId = json.readTree(post("/api/fe/templates/" + tpl + "/instantiate", "{\"name\":\"B\",\"variables\":{\"kenh\":\"K1\"},\"grants\":[]}")
                .andReturn().getResponse().getContentAsString()).path("agent").path("id").asText();
        UUID id = UUID.fromString(agentId);
        jdbc.update("UPDATE agent_template SET system_prompt = 'Bản mới cho {{kenh}}, ngôn ngữ {{ngon_ngu}}.', version = 2 WHERE id = ?::uuid", tpl);

        post("/api/fe/agents/" + agentId + "/template-sync", "{\"parts\":[\"prompt\"]}").andExpect(status().isOk())
                .andExpect(jsonPath("$.templateVersion").value(2)).andExpect(jsonPath("$.latestTemplateVersion").value(2));
        assertThat(jdbc.queryForObject("SELECT system_prompt FROM agent WHERE id = ?", String.class, id)).isEqualTo("Bản mới cho K1, ngôn ngữ vi.");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM agent_tool_grant WHERE agent_id = ?", Long.class, id)).isZero();
        assertThat(jdbc.queryForList("SELECT note FROM prompt_version WHERE agent_id = ? ORDER BY version", String.class, id))
                .hasSize(2).last().asString().startsWith("Áp dụng mẫu");                        // tạo từ mẫu = v1, đồng bộ = v2

        post("/api/fe/agents/" + agentId + "/template-sync", "{\"parts\":[\"tools\"]}").andExpect(status().isBadRequest());
        post("/api/fe/agents/" + agent("Không mẫu").getId() + "/template-sync", "{\"parts\":[]}").andExpect(status().isConflict());
    }
}
