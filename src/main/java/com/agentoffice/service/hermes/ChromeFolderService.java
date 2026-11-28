package com.agentoffice.service.hermes;

import com.agentoffice.client.profileytb.ProfileYtbClient;
import com.agentoffice.exception.AppException;
import com.agentoffice.exception.ErrorCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Thư mục (nhóm) Chrome trong app Profile YTB trên máy Windows: liệt kê kèm ô "AI công khai" và gắn Link Studio.
 */
@Service
public class ChromeFolderService {
    private static final Logger log = LoggerFactory.getLogger(ChromeFolderService.class);

    private final ProfileYtbClient tool;

    public ChromeFolderService(ProfileYtbClient tool) { this.tool = tool; }

    /** {groups: [{group, count, profiles[], ai_allowed[]}], ungrouped: []}. */
    public JsonNode folders() { return tool.call("list_groups", null); }

    /**
     * Gắn Link Studio cho profile trong thư mục chưa có (app mở Chrome, đọc kênh đang đăng nhập, đóng lại). Không đăng gì.
     * Trả {linked: {tên: link}, skipped: [], failed: {tên: lý do}}. Công khai thì FE gọi đường extension của ChannelPublishController.
     */
    public JsonNode link(String group) {
        if (group == null || group.isBlank() || group.length() > 120) throw bad("Chưa chọn thư mục");
        ObjectNode args = tool.args().put("group", group.trim());
        JsonNode result = tool.call("link_channels", args, false, ProfileYtbClient.LONG_READ_MS);
        log.info("Gắn Link Studio thư mục '{}': {}", group, result);
        return result;
    }

    private static AppException bad(String message) { return new AppException(ErrorCode.VALIDATION, message); }
}
