package com.agentoffice.dto.karma;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;

/** Tiến độ pipeline KarmaStoryAI (Biên tập → Kiểm duyệt → Dịch → TTS) theo từng dự án (= một truyện). */
public final class KarmaDto {
    private KarmaDto() {}

    /** RUN = trạng thái chung của cả lượt chạy; các bước còn lại là từng công đoạn. */
    public enum Stage { RUN, EDIT, REVIEW, TRANSLATE, TTS }

    /**
     * RUNNING đang chạy; PASSED bước đạt; NEEDS_FIX chấm chưa đạt, đang quay lại sửa; FAILED lỗi/dừng;
     * WAITING dừng chờ người (sửa tay bản Việt, duyệt glossary); DONE (chỉ RUN) xong.
     */
    public enum Status { RUNNING, PASSED, NEEDS_FIX, FAILED, WAITING, DONE }

    /** Một sự kiện tiến độ do KarmaStoryAI gửi lên. */
    public record Progress(
            @NotNull @Pattern(regexp = "[A-Za-z0-9_-]{1,64}") String projectId,
            @Size(max = 300) String title,
            @NotNull Stage stage,
            @NotNull Status status,
            @Pattern(regexp = "vi|de|en|es") String lang,
            @Min(0) @Max(100) Integer round,
            @DecimalMin("0") @DecimalMax("10") Double score,
            @Size(max = 2000) String message,
            @Size(max = 4000) String error) {}

    /** Trạng thái hiện tại của một bước (bước dịch theo từng ngôn ngữ là bước riêng). */
    public record Step(String key, Stage stage, String lang, Status status, Integer round, Double score,
                       String message, String error, Instant at) {}

    /** Ảnh chụp để FE vẽ khi mới tải trang; sau đó nghe SSE sự kiện "karma.progress" để cập nhật. */
    public record Project(String projectId, String title, Status overall, String currentStep, Instant startedAt,
                          Instant updatedAt, String error, List<Step> steps) {}

    public record Event(Instant at, Stage stage, String lang, Status status, Integer round, Double score,
                        String message, String error) {}
}
