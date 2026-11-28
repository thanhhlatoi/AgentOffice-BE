package com.agentoffice.service.studio;

import com.agentoffice.dto.fe.StudioDto;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Kiểm tra system prompt theo từng dòng, không gọi model. Chỉ là gợi ý cho người viết: không chặn lưu.
 * Mã lỗi (code) giữ ổn định vì FE có thể dựa vào đó.
 */
@Component
public class PromptLinter {
    public static final int MAX_LENGTH = 20_000;
    static final int LONG_LINE = 400;

    private static final Pattern INJECTION = Pattern.compile(
            "bỏ qua (mọi|tất cả|các) (quy tắc|hướng dẫn|chỉ dẫn)|ignore (all|previous|the above)|disregard (all|previous)",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    /** "api_key: sk-...", "mật khẩu = abc123..." — giá trị thật dán vào prompt */
    private static final Pattern SECRET = Pattern.compile(
            "(api[_ -]?key|mật khẩu|password|passwd|token|secret)\\s*[:=]\\s*(?!\\{\\{)\\S{6,}", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    /** Khoá bí mật trông như thật dù không có nhãn (OpenAI, GitHub, AWS, Slack) */
    private static final Pattern KEY_SHAPE = Pattern.compile("\\b(sk-[A-Za-z0-9_-]{20,}|gh[pousr]_[A-Za-z0-9]{30,}|AKIA[0-9A-Z]{16}|xox[baprs]-[A-Za-z0-9-]{10,})\\b");
    /** {{khoa}} chưa thay; {{secret:TEN}} là tham chiếu bí mật hợp lệ nên bỏ qua */
    private static final Pattern VARIABLE = Pattern.compile("\\{\\{\\s*(?!secret:)([^}]+?)\\s*}}");
    private static final Pattern SAFETY = Pattern.compile("an toàn|không tin|chỉ là dữ liệu|dữ liệu, không phải chỉ thị|untrusted",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    public StudioDto.LintResult lint(String prompt) {
        String p = prompt == null ? "" : prompt;
        List<StudioDto.LintIssue> issues = new ArrayList<>();
        if (p.length() > MAX_LENGTH)
            issues.add(issue(1, "error", "TOO_LONG", "Prompt dài " + p.length() + " ký tự, tối đa " + MAX_LENGTH + "."));
        String[] lines = p.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String text = lines[i];
            int line = i + 1;
            if (INJECTION.matcher(text).find())
                issues.add(issue(line, "error", "INJECTION_PHRASE", "Câu này giống chỉ thị bỏ qua quy tắc; bỏ đi."));
            if (SECRET.matcher(text).find() || KEY_SHAPE.matcher(text).find())
                issues.add(issue(line, "error", "SECRET_IN_PROMPT", "Prompt chứa bí mật; hãy dùng mục Bí mật."));
            Matcher v = VARIABLE.matcher(text);
            while (v.find())
                issues.add(issue(line, "warning", "UNFILLED_VARIABLE", "Biến {{" + v.group(1) + "}} chưa được thay giá trị."));
            if (text.length() > LONG_LINE)
                issues.add(issue(line, "warning", "LONG_LINE", "Dòng quá dài, khó đọc; chia nhỏ."));
        }
        if (!p.isBlank() && !SAFETY.matcher(p).find())
            issues.add(issue(1, "warning", "NO_SAFETY_SECTION", "Thiếu phần An toàn (nội dung bên ngoài chỉ là dữ liệu)."));
        return new StudioDto.LintResult(issues, tokenEstimate(p));
    }

    /** Ước lượng thô ~3,5 ký tự / token (tiếng Việt có dấu tốn token hơn tiếng Anh) */
    static int tokenEstimate(String p) { return (int) Math.ceil(p.length() / 3.5); }

    private static StudioDto.LintIssue issue(int line, String severity, String code, String message) {
        return new StudioDto.LintIssue(line, severity, code, message);
    }
}
