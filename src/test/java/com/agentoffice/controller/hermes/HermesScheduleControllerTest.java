package com.agentoffice.controller.hermes;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.agentoffice.service.hermes.HermesSyncService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(HermesSyncController.class)
class HermesScheduleControllerTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @MockBean HermesSyncService service;

    private final UUID id = UUID.randomUUID();
    private static final String J = MediaType.APPLICATION_JSON_VALUE;

    private String path(String tail) { return "/api/fe/agents/" + id + "/hermes/schedule" + tail; }

    @Test void xemLich() throws Exception {
        when(service.schedule(id)).thenReturn(json.readTree("{\"online\":true,\"switch\":\"ĐANG TẮT\"}"));
        mvc.perform(get(path(""))).andExpect(status().isOk()).andExpect(jsonPath("$.online").value(true));
    }

    @Test void cacLenhDoiLichDuocChuyenTiep() throws Exception {
        for (String action : new String[] {"on", "off", "pause", "resume", "set-count", "skip-today"}) {
            when(service.scheduleAction(any(), any(), any())).thenReturn(json.readTree("{\"output\":\"ok\"}"));
            mvc.perform(post(path("/" + action)).contentType(J).content("{\"channel\":\"NT 1\",\"count\":3,\"days\":2}")).andExpect(status().isOk());
        }
    }

    @Test void khongCoDangNgay() throws Exception {
        mvc.perform(post(path("/run-now")).contentType(J).content("{\"channel\":\"x\"}")).andExpect(status().is4xxClientError());
        verify(service, never()).scheduleAction(any(), any(), any());
    }

    @Test void duLieuSaiBiChan() throws Exception {
        for (String body : new String[] {"{\"channel\":\"--all\"}", "{\"channel\":1}", "{\"count\":\"3\"}", "{\"days\":\"--yes\"}", "{\"unknown\":1}"}) {
            mvc.perform(post(path("/pause")).contentType(J).content(body)).andExpect(status().isBadRequest());
        }
        verify(service, never()).scheduleAction(any(), any(), any());
    }
}
