package com.agentoffice.controller.fe;

import com.agentoffice.dto.fe.OfficeDto;
import com.agentoffice.dto.fe.TemplateDto;
import com.agentoffice.exception.AppException;
import com.agentoffice.service.template.TemplateService;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** Mẫu agent (FE api/templates.ts, api/studio.ts). Hợp đồng: FE docs/BE_API_SPEC_PART3.md mục 5, 7, 12. */
@RestController
@RequestMapping("/api/fe")
public class TemplateController {
    private final TemplateService templates;

    public TemplateController(TemplateService templates) { this.templates = templates; }

    /** FE đọc `reasonCode` (TOOL_DISABLED, ADMIN_FLAG_OFF) ở CẤP NGOÀI của thân lỗi, như BizController. */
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

    // ---- đọc
    @GetMapping("/templates")
    public List<TemplateDto.Template> list() { return templates.list(); }

    @GetMapping("/templates/{id}")
    public TemplateDto.Template get(@PathVariable UUID id) { return templates.get(id); }

    @GetMapping("/templates/{id}/agents")
    public List<OfficeDto.Agent> agents(@PathVariable UUID id) { return templates.agentsOf(id); }

    // ---- ghi mẫu
    @PostMapping("/templates")
    @ResponseStatus(HttpStatus.CREATED)
    public TemplateDto.Template create(@RequestBody TemplateDto.TemplateInput in) { return templates.create(in); }

    @PostMapping("/templates/import")
    @ResponseStatus(HttpStatus.CREATED)
    public TemplateDto.Template importTemplate(@RequestBody TemplateDto.TemplateInput in) { return templates.importTemplate(in); }

    @PostMapping("/templates/{id}/clone")
    @ResponseStatus(HttpStatus.CREATED)
    public TemplateDto.Template cloneTemplate(@PathVariable UUID id) { return templates.cloneTemplate(id); }

    @DeleteMapping("/templates/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable UUID id) { templates.delete(id); }

    @PostMapping("/agents/{id}/save-as-template")
    @ResponseStatus(HttpStatus.CREATED)
    public TemplateDto.Template saveAsTemplate(@PathVariable UUID id, @RequestBody TemplateDto.TemplateInput in) {
        return templates.saveAsTemplate(id, in);
    }

    // ---- agent từ mẫu
    /** Một giao dịch: agent + prompt (thay biến) + model + quyền công cụ + ngân sách ngày. Lỗi thì không tạo gì. */
    @PostMapping("/templates/{id}/instantiate")
    @ResponseStatus(HttpStatus.CREATED)
    public TemplateDto.Instantiated instantiate(@PathVariable UUID id, @RequestBody TemplateDto.InstantiateInput in) {
        return new TemplateDto.Instantiated(templates.instantiate(id, in));
    }

    /** Body {parts: ["prompt" | "model"]}; rỗng = bỏ qua bản mẫu mới. Không bao giờ đổi quyền công cụ. */
    @PostMapping("/agents/{id}/template-sync")
    public com.agentoffice.dto.fe.StudioDto.StudioConfig sync(@PathVariable UUID id, @RequestBody TemplateDto.SyncBody body) {
        return templates.syncTemplate(id, body == null ? List.of() : body.parts());
    }
}
