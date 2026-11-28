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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GroupScheduleServiceTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final List<JsonNode> received = new CopyOnWriteArrayList<>();
    private ServerSocket server;
    private GroupScheduleService service;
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
        service = new GroupScheduleService(new ProfileYtbClient(mapper, file.toString()));
    }

    @AfterEach void tearDown() throws Exception { server.close(); }

    private GroupScheduleService.Request daily(String group, String at) {
        return new GroupScheduleService.Request(group, "publish", "daily", at, null, 60, 2, null);
    }

    @Test void guiDungLenhLenLichChoCaNhom() {
        reply = "{\"ok\":true,\"result\":{\"task_id\":\"t1\",\"profiles\":[\"A\",\"B\"]}}";
        JsonNode out = service.create(daily("Kênh nhạc", "08:30"));
        assertEquals("t1", out.path("task_id").asText());
        JsonNode sent = received.get(0);
        assertEquals("schedule_group", sent.path("command").asText());
        assertFalse(sent.path("agent").asBoolean());
        assertEquals("Kênh nhạc", sent.path("args").path("group").asText());
        assertEquals("08:30", sent.path("args").path("at").asText());
        assertEquals(60, sent.path("args").path("delay_seconds").asInt());
    }

    @Test void appBaoLoiThiGiuNguyenLoiNhan() {
        reply = "{\"ok\":false,\"error\":\"Chưa có nhóm 'X'\"}";
        AppException e = assertThrows(AppException.class, () -> service.create(daily("X", "08:30")));
        assertTrue(e.getMessage().contains("Chưa có nhóm"));
    }

    @Test void chiLayLichCuaNhomBoQuaTacVuChayTay() {
        reply = "{\"ok\":true,\"result\":[{\"id\":\"1\",\"schedule\":\"daily\",\"target\":\"group:A\"},"
                + "{\"id\":\"2\",\"schedule\":\"immediate\",\"target\":\"group:A\"},{\"id\":\"3\",\"schedule\":\"daily\",\"target\":\"Profile 1\"}]}";
        JsonNode out = service.schedules();
        assertEquals(1, out.size());
        assertEquals("1", out.get(0).path("id").asText());
    }

    @Test void kiemTraDauVaoTruocKhiGoiApp() {
        List<GroupScheduleService.Request> bad = new ArrayList<>(List.of(
                daily(" ", "08:30"), daily("A", "25:99"), daily("A", null),
                new GroupScheduleService.Request("A", "delete", "daily", "08:30", null, null, null, null),
                new GroupScheduleService.Request("A", "publish", "interval", null, 0, null, null, null),
                new GroupScheduleService.Request("A", "publish", "once", "2000-01-01T08:30", null, null, null, null),
                new GroupScheduleService.Request("A", "publish", "daily", "08:30", null, -1, null, null),
                new GroupScheduleService.Request("A", "publish", "daily", "08:30", null, null, 99, null)));
        for (GroupScheduleService.Request r : bad) assertThrows(AppException.class, () -> service.create(r), r.toString());
        assertTrue(received.isEmpty(), "không được gửi lệnh khi dữ liệu sai");
    }

    @Test void appChuaChayThiBaoDeHieu() throws Exception {
        server.close();
        AppException e = assertThrows(AppException.class, () -> service.groups());
        assertTrue(e.getMessage().contains("Profile YTB"));
    }
}
