package com.agentoffice.controller.pipeline;

import com.agentoffice.service.pipeline.PipelineService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

/** Bắt đầu chuỗi Biên tập -> Kiểm duyệt -> Dịch EN/ES/DE -> Lồng tiếng. Các task của chuỗi xem ở danh sách task như thường. */
@RestController
@RequestMapping("/api/pipelines")
public class PipelineController {
    public record StartPipeline(@NotBlank @Size(max = 300) String title, @Size(max = 5000) String brief) {}

    private final PipelineService pipeline;

    public PipelineController(PipelineService pipeline) { this.pipeline = pipeline; }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> start(@Valid @RequestBody StartPipeline r) {
        return Map.of("runId", pipeline.start(r.title(), r.brief()));
    }
}
