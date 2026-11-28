package com.agentoffice.client.profileytb;

import com.agentoffice.exception.AppException;
import com.agentoffice.exception.ErrorCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Gọi app Profile YTB (Chrome Profile Manager) chạy trên cùng máy Windows qua cổng điều khiển loopback.
 * App ghi số cổng vào file control.sock trong thư mục dữ liệu của nó; mỗi lệnh là một dòng JSON, trả một dòng JSON.
 * Mặc định agent=false (thao tác của người dùng); công khai video gọi với agent=true để app tự bỏ qua profile chưa tích.
 */
@Component
public class ProfileYtbClient {
    private static final Logger log = LoggerFactory.getLogger(ProfileYtbClient.class);
    private static final int CONNECT_MS = 3_000;
    private static final int READ_MS = 60_000;
    /** Lệnh mở Chrome từng profile (gắn Link Studio) chạy lâu hơn lệnh thường. */
    public static final int LONG_READ_MS = 600_000;

    private final ObjectMapper mapper;
    private final Path controlFile;

    public ProfileYtbClient(ObjectMapper mapper, @Value("${agentoffice.profile-ytb.control-file:}") String controlFile) {
        this.mapper = mapper;
        this.controlFile = controlFile.isBlank() ? defaultControlFile() : Path.of(controlFile.trim());
    }

    private static Path defaultControlFile() {
        String base = System.getenv("LOCALAPPDATA");
        if (base == null || base.isBlank()) base = System.getProperty("user.home") + "/AppData/Local";
        return Path.of(base, "ChromeProfileManager", "chrome-profile-manager", "control.sock");
    }

    public ObjectNode args() { return mapper.createObjectNode(); }

    /** Trả phần "result" của app; app báo lỗi thì ném AppException kèm đúng lời nhắn của app. */
    public JsonNode call(String command, ObjectNode args) { return call(command, args, false); }

    /** agent = true: app áp chính sách của AI (chỉ profile đã tích "AI công khai", giới hạn video và chế độ hiển thị). */
    public JsonNode call(String command, ObjectNode args, boolean agent) { return call(command, args, agent, READ_MS); }

    public JsonNode call(String command, ObjectNode args, boolean agent, int readMs) {
        int port = port();
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), CONNECT_MS);
            socket.setSoTimeout(readMs);
            ObjectNode message = mapper.createObjectNode().put("command", command).put("agent", agent);
            message.set("args", args == null ? mapper.createObjectNode() : args);
            socket.getOutputStream().write((mapper.writeValueAsString(message) + "\n").getBytes(StandardCharsets.UTF_8));
            socket.getOutputStream().flush();
            String line = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8)).readLine();
            if (line == null) throw new AppException(ErrorCode.HERMES_UNAVAILABLE, "Ứng dụng Profile YTB không trả lời");
            JsonNode reply = mapper.readTree(line);
            if (!reply.path("ok").asBoolean(false)) {
                throw new AppException(ErrorCode.VALIDATION, reply.path("error").asText("Profile YTB báo lỗi"));
            }
            return reply.path("result");
        } catch (IOException e) {
            log.warn("Không gọi được Profile YTB lệnh {} (cổng {}): {}", command, port, e.getMessage());
            throw new AppException(ErrorCode.HERMES_UNAVAILABLE, "Không kết nối được ứng dụng Profile YTB. Hãy mở ứng dụng trên máy này.");
        }
    }

    private int port() {
        try {
            return Integer.parseInt(Files.readString(controlFile).trim());
        } catch (IOException | NumberFormatException e) {
            throw new AppException(ErrorCode.HERMES_UNAVAILABLE, "Ứng dụng Profile YTB chưa chạy (không thấy " + controlFile + ")");
        }
    }
}
