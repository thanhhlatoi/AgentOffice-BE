package com.agentoffice.service.hermes;

import static org.junit.jupiter.api.Assertions.*;

import com.agentoffice.client.profileytb.ProfileYtbClient;
import com.agentoffice.exception.AppException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AutoPublishServiceTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final List<JsonNode> received = new CopyOnWriteArrayList<>();
    private ServerSocket server;
    private AutoPublishService service;
    private volatile String reply = "{\"ok\":true,\"result\":{}}";

    @BeforeEach
    void setUp(@TempDir Path dir) throws Exception {
        server = new ServerSocket(0, 5, InetAddress.getLoopbackAddress());
        Thread.startVirtualThread(() -> {
            while (!server.isClosed()) {
                try (Socket s = server.accept()) {
                    String line = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8)).readLine();
                    received.add(mapper.readTree(line));
                    s.getOutputStream().write((reply + "\n").getBytes(StandardCharsets.UTF_8));
                } catch (Exception ignored) { }
            }
        });
        Path file = dir.resolve("control.sock");
        Files.writeString(file, String.valueOf(server.getLocalPort()));
        service = new AutoPublishService(new ProfileYtbClient(mapper, file.toString()));
    }

    @AfterEach void tearDown() throws Exception { server.close(); }

    @Test void batGuiDungLenhVaDoiVeDangFe() {
        String start = LocalDate.now().plusDays(1).toString();
        reply = "{\"ok\":true,\"result\":{\"enabled\":true,\"start_date\":\"" + start + "\",\"count\":2,\"channels\":9,\"next_run_at\":\"2026-11-20T03:12:00\"}}";
        JsonNode out = service.on(new AutoPublishService.Request(2, start));
        JsonNode sent = received.get(0);
        assertEquals("auto_publish_on", sent.path("command").asText());
        assertTrue(sent.path("agent").asBoolean());
        assertEquals(2, sent.path("args").path("count").asInt());
        assertEquals(start, sent.path("args").path("start_date").asText());
        assertTrue(out.path("enabled").asBoolean());
        assertEquals(start, out.path("startDate").asText());
        assertEquals(9, out.path("channels").asInt());
        assertEquals("2026-11-20T03:12:00", out.path("nextRunAt").asText());
        assertTrue(out.path("lastRunAt").isNull());
    }

    @Test void appTraDanhSachKenhThiDoiThanhSoKenh() {
        reply = "{\"ok\":true,\"result\":{\"enabled\":true,\"channels\":[{\"name\":\"A\",\"state\":\"done\"},{\"name\":\"B\",\"state\":\"queued\"}]}}";
        JsonNode out = service.status();
        assertEquals(2, out.path("channels").asInt());
        assertEquals("done", out.path("items").get(0).path("state").asText());
    }

    @Test void tatGuiLenhOff() {
        reply = "{\"ok\":true,\"result\":{\"enabled\":false}}";
        JsonNode out = service.off();
        assertEquals("auto_publish_off", received.get(0).path("command").asText());
        assertFalse(out.path("enabled").asBoolean());
    }

    @Test void docTrangThai() {
        reply = "{\"ok\":true,\"result\":{\"enabled\":true,\"count\":1}}";
        assertTrue(service.status().path("enabled").asBoolean());
        assertEquals("auto_publish_status", received.get(0).path("command").asText());
    }

    @Test void tuChoiThamSoSai() {
        assertThrows(AppException.class, () -> service.on(new AutoPublishService.Request(0, null)));
        assertThrows(AppException.class, () -> service.on(new AutoPublishService.Request(21, null)));
        assertThrows(AppException.class, () -> service.on(new AutoPublishService.Request(1, "hôm qua")));
        assertThrows(AppException.class, () -> service.on(new AutoPublishService.Request(1, LocalDate.now().minusDays(1).toString())));
        assertTrue(received.isEmpty());
    }

    @Test void appChuaCoLenhThiGiuNguyenLoiNhan() {
        reply = "{\"ok\":false,\"error\":\"Lệnh không hỗ trợ: auto_publish_on\"}";
        AppException e = assertThrows(AppException.class, () -> service.on(new AutoPublishService.Request(1, null)));
        assertTrue(e.getMessage().contains("Lệnh không hỗ trợ"));
    }
}
