package com.agentoffice.controller.karma;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.agentoffice.support.PostgresIT;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/** KarmaStoryAI báo tiến độ → outbox → SSE /api/events/stream (FE) và ảnh chụp /api/karma/projects. */
@AutoConfigureMockMvc
class KarmaApiIT extends PostgresIT {
    @Autowired MockMvc mvc;

    private void send(String json) throws Exception {
        mvc.perform(post("/api/karma/progress").contentType(MediaType.APPLICATION_JSON).content(json)).andExpect(status().isNoContent());
    }

    @Test void progressShowsUpInSnapshotWithStepAndError() throws Exception {
        send("{\"projectId\":\"015\",\"title\":\"MA ĐI TRÊN MÁI NHÀ\",\"stage\":\"RUN\",\"status\":\"RUNNING\"}");
        send("{\"projectId\":\"015\",\"stage\":\"REVIEW\",\"status\":\"NEEDS_FIX\",\"lang\":\"vi\",\"round\":1,\"score\":6.75,\"message\":\"twist bị đoán trước\"}");
        send("{\"projectId\":\"015\",\"stage\":\"TRANSLATE\",\"status\":\"FAILED\",\"lang\":\"de\",\"error\":\"model sập\"}");
        mvc.perform(get("/api/karma/projects")).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].projectId").value("015"))
                .andExpect(jsonPath("$[0].title").value("MA ĐI TRÊN MÁI NHÀ"))
                .andExpect(jsonPath("$[0].overall").value("RUNNING"))
                .andExpect(jsonPath("$[0].steps[?(@.key=='review/vi')].score").value(6.75))
                .andExpect(jsonPath("$[0].steps[?(@.key=='translate/de')].error").value("model sập"));
        mvc.perform(get("/api/karma/projects/015/events")).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(3))
                .andExpect(jsonPath("$[2].stage").value("TRANSLATE"));
    }

    @Test void rejectsBadInput() throws Exception {
        for (String bad : new String[] {
                "{\"projectId\":\"../etc\",\"stage\":\"RUN\",\"status\":\"RUNNING\"}",         // projectId ngoài mẫu
                "{\"projectId\":\"015\",\"stage\":\"KHONG_CO\",\"status\":\"RUNNING\"}",        // stage lạ
                "{\"projectId\":\"015\",\"stage\":\"RUN\"}",                                    // thiếu status
                "{\"projectId\":\"015\",\"stage\":\"RUN\",\"status\":\"DONE\",\"score\":11}",   // điểm > 10
                "{\"projectId\":\"015\",\"stage\":\"EDIT\",\"status\":\"RUNNING\",\"lang\":\"fr\"}"}) {
            mvc.perform(post("/api/karma/progress").contentType(MediaType.APPLICATION_JSON).content(bad)).andExpect(status().isBadRequest());
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM domain_event WHERE type = 'karma.progress'", Long.class)).isZero();
    }

    /** Đường FE thật: mở SSE, BE báo tiến độ, FE nhận sự kiện tên "karma.progress" kèm payload. */
    @Test void sseDeliversProgressToFrontend() throws Exception {
        long after = eventRepo.maxId();
        MvcResult stream = mvc.perform(get("/api/events/stream").param("afterId", String.valueOf(after))).andExpect(request().asyncStarted()).andReturn();
        send("{\"projectId\":\"015\",\"stage\":\"EDIT\",\"status\":\"RUNNING\",\"lang\":\"vi\",\"round\":2}");
        String body = "";
        for (int i = 0; i < 40 && !body.contains("karma.progress"); i++) {   // relay chạy mỗi relay-interval-ms
            Thread.sleep(250);
            body = stream.getResponse().getContentAsString();
        }
        String compact = body.replaceAll("\"\\s*:\\s*", "\":");   // jsonb chuẩn hóa thành "khóa": "giá trị"
        assertThat(compact).contains("event:karma.progress").contains("\"projectId\":\"015\"").contains("\"stage\":\"EDIT\"").contains("\"round\":2");
    }
}
