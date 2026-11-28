package com.agentoffice.dto.fe;

import java.util.List;
import java.util.Map;

/** Agent Studio theo hợp đồng FE (types/studio.ts: StudioConfig, PromptVersion, LintResult). */
public final class StudioDto {
    private StudioDto() {}

    public record StudioConfig(String agentId, String templateId, Integer templateVersion, Integer latestTemplateVersion,
                               MemoryPolicy memoryPolicy, List<Map<String, Object>> collections,
                               List<Map<String, Object>> namespaces, Long dailyBudgetMicro) {}

    public record MemoryPolicy(Boolean enabled, Integer autoLoad, Boolean autoSummarize, Boolean requireReview) {
        public static final MemoryPolicy DEFAULT = new MemoryPolicy(false, 5, false, true);
    }

    /** PUT /agents/{id}/studio: collections/namespaces là [{collectionId|namespaceId, access}] */
    public record StudioInput(MemoryPolicy memoryPolicy, List<Map<String, Object>> collections, List<Map<String, Object>> namespaces) {}

    public record PromptVersion(String id, String agentId, int version, String prompt, String note, String author, String createdAt) {}

    public record PromptInput(String prompt, String note) {}

    public record LintInput(String prompt) {}

    public record LintIssue(int line, String severity, String code, String message) {}

    public record LintResult(List<LintIssue> issues, int tokenEstimate) {}
}
