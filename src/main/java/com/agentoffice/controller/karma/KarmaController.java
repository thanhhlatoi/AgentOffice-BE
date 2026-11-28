package com.agentoffice.controller.karma;

import com.agentoffice.dto.karma.KarmaDto;
import com.agentoffice.service.karma.KarmaProgressService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Pattern;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

/**
 * Tiến độ pipeline KarmaStoryAI theo dự án. Cập nhật realtime đến FE qua STOMP /topic/agents (RealtimeRelay)
 * và qua SSE /api/events/stream, cùng tên sự kiện "karma.progress"; hai GET dưới đây chỉ để FE vẽ trạng thái ban đầu
 * và xem lịch sử khi cần.
 */
@Validated
@RestController
@RequestMapping({"/api/karma", "/api/fe/karma"})   // /api/fe: tiền tố FE dùng (VITE_API_BASE_URL); /api/karma: KarmaStoryAI gọi thẳng
public class KarmaController {
    private final KarmaProgressService service;

    public KarmaController(KarmaProgressService service) {
        this.service = service;
    }

    /** KarmaStoryAI gọi sau mỗi bước (khóa X-Api-Key như mọi API khác). */
    @PostMapping("/progress")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void progress(@Valid @RequestBody KarmaDto.Progress p) {
        service.record(p);
    }

    /** Trạng thái hiện tại của mọi dự án: bước đang chạy, điểm từng bước, lỗi ở đâu. */
    @GetMapping("/projects")
    public List<KarmaDto.Project> projects() {
        return service.projects();
    }

    /** Nhật ký sự kiện của một dự án (tối đa 200 gần nhất, cũ → mới). */
    @GetMapping("/projects/{projectId}/events")
    public List<KarmaDto.Event> events(@PathVariable @Pattern(regexp = "[A-Za-z0-9_-]{1,64}") String projectId) {
        return service.history(projectId);
    }
}
