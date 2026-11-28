package com.agentoffice.controller.fe;

import com.agentoffice.dto.fe.StudioDto;
import com.agentoffice.exception.AppException;
import com.agentoffice.service.studio.StudioService;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** Agent Studio (FE api/studio.ts, api/knowledge.ts). Hợp đồng: FE docs/BE_API_SPEC_PART3.md mục 5, 7, 10. */
@RestController
@RequestMapping("/api/fe")
public class StudioController {
    private final StudioService studio;

    public StudioController(StudioService studio) { this.studio = studio; }

    /** FE đọc `reasonCode` (KNOWLEDGE_NOT_AVAILABLE) ở cấp ngoài của thân lỗi, như TemplateController. */
    @ExceptionHandler(AppException.class)
    ResponseEntity<Map<String, Object>> app(AppException e) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", e.code().name());
        body.put("message", e.getMessage());
        if (e.details() != null) {
            body.putAll(e.details());
            body.put("details", e.details());
        }
        return ResponseEntity.status(e.code().status()).body(body);
    }

    @GetMapping("/agents/{id}/studio")
    public StudioDto.StudioConfig get(@PathVariable UUID id) { return studio.studio(id); }

    @PutMapping("/agents/{id}/studio")
    public StudioDto.StudioConfig put(@PathVariable UUID id, @RequestBody StudioDto.StudioInput body) { return studio.update(id, body); }

    @GetMapping("/agents/{id}/prompt-versions")
    public List<StudioDto.PromptVersion> versions(@PathVariable UUID id) { return studio.versions(id); }

    @PostMapping("/agents/{id}/prompt-versions")
    @ResponseStatus(HttpStatus.CREATED)
    public StudioDto.PromptVersion save(@PathVariable UUID id, @RequestBody StudioDto.PromptInput body) { return studio.savePrompt(id, body); }

    @PostMapping("/agents/{id}/prompt-versions/{versionId}/restore")
    @ResponseStatus(HttpStatus.CREATED)
    public StudioDto.PromptVersion restore(@PathVariable UUID id, @PathVariable UUID versionId) { return studio.restore(id, versionId); }

    @PostMapping("/prompt/lint")
    public StudioDto.LintResult lint(@RequestBody StudioDto.LintInput body) { return studio.lint(body); }
}
