package com.agentoffice.dto.fe;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Mẫu agent theo hợp đồng FE (types/studio.ts: AgentTemplate, AgentTemplateInput, InstantiateInput, SyncBody). StudioConfig ở StudioDto. */
public final class TemplateDto {
    private TemplateDto() {}

    public record Template(String id, String name, String group, String kind, int version, String description, String systemPrompt,
                           List<Map<String, Object>> promptNotes, List<Map<String, Object>> variables,
                           List<Map<String, Object>> suggestedTools, Map<String, Object> modelRequirement, boolean locked, Instant createdAt) {}

    public record PromptNote(String section, String note) {}

    /** "default" là từ khoá Java nên đặt tên khác và map lại khi đọc/ghi JSON. */
    public record Variable(String key, String label, @JsonProperty("default") String defaultValue, Boolean required) {}

    public record SuggestedTool(String toolId, Map<String, Object> scope) {}

    public record ModelRequirement(Boolean preferLocal, Boolean needsToolUse, String minTier) {}

    public record TemplateInput(String name, String group, String description, String systemPrompt, List<PromptNote> promptNotes,
                                List<Variable> variables, List<SuggestedTool> suggestedTools, ModelRequirement modelRequirement) {}

    public record ModelChoice(String primaryId, List<String> fallbackIds, String escalationId, String routing, String privacy) {}

    /**
     * collections / namespaces: BE chưa có kho tài liệu và bộ nhớ nên nhận nhưng chưa lưu. memoryPolicy lưu vào agent.memory_policy.
     * model: BE chỉ dùng primaryId (khớp tên hoặc id model_profile); fallback/định tuyến chưa có ở BE.
     */
    public record InstantiateInput(String name, String role, String departmentId, Map<String, String> variables, ModelChoice model,
                                   List<BizDto.GrantInput> grants, List<Map<String, Object>> collections,
                                   List<Map<String, Object>> namespaces, StudioDto.MemoryPolicy memoryPolicy, Long dailyBudgetMicro) {}

    public record Instantiated(OfficeDto.Agent agent) {}

    public record SyncBody(List<String> parts) {}

}
