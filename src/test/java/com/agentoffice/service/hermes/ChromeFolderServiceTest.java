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
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ChromeFolderServiceTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final List<JsonNode> received = new CopyOnWriteArrayList<>();
    private ServerSocket server;
    private ChromeFolderService service;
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
        service = new ChromeFolderService(new ProfileYtbClient(mapper, file.toString()));
    }

    @AfterEach void tearDown() throws Exception { server.close(); }

    @Test void ganLinkGoiLenhLinkChannelsTheoThuMuc() {
        reply = "{\"ok\":true,\"result\":{\"linked\":{\"A\":\"u\"},\"skipped\":[],\"failed\":{}}}";
        JsonNode out = service.link(" JA ");
        assertEquals("u", out.path("linked").path("A").asText());
        JsonNode sent = received.get(0);
        assertEquals("link_channels", sent.path("command").asText());
        assertEquals("JA", sent.path("args").path("group").asText());
        assertFalse(sent.path("agent").asBoolean());
    }

    @Test void loiCuaAppDuocGiuNguyen() {
        reply = "{\"ok\":false,\"error\":\"Không tìm thấy profile\"}";
        assertTrue(assertThrows(AppException.class, () -> service.link("X")).getMessage().contains("Không tìm thấy"));
    }

    @Test void kiemTraDauVaoTruocKhiGoiApp() {
        assertThrows(AppException.class, () -> service.link(" "));
        assertTrue(received.isEmpty());
    }

    @Test void layDanhSachThuMucKemProfileDuocPhep() {
        reply = "{\"ok\":true,\"result\":{\"groups\":[{\"group\":\"A\",\"count\":2,\"profiles\":[\"p1\",\"p2\"],\"ai_allowed\":[\"p1\"]}],\"ungrouped\":[]}}";
        JsonNode out = service.folders();
        assertEquals("p1", out.path("groups").get(0).path("ai_allowed").get(0).asText());
        assertEquals("list_groups", received.get(0).path("command").asText());
    }
}
