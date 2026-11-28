package com.agentoffice.dto.fe;

import java.util.List;
import java.util.Map;

/** Model và định tuyến theo hợp đồng FE (types/models.ts). id hồ sơ model = model_profile.name. */
public final class ModelsDto {
    private ModelsDto() {}

    public record Health(String status, String checkedAt, int consecutiveErrors) {}

    public record Capabilities(Boolean toolUse, Boolean json, Boolean vision) {}

    public record ModelProfile(String id, String label, String provider, String modelId, String baseUrl, String secretId,
                               String dataClass, String tier, Capabilities capabilities, int contextTokens, int maxConcurrent,
                               int inUse, long inputPerMTokMicro, long outputPerMTokMicro, Health health, String deviceId) {}

    public record ModelProfileInput(String label, String provider, String modelId, String baseUrl, String secretId,
                                    String dataClass, String tier, Capabilities capabilities, Integer contextTokens,
                                    Integer maxConcurrent, Long inputPerMTokMicro, Long outputPerMTokMicro, String deviceId) {}

    public record ConnectionCheck(boolean ok, long latencyMs, String error, Health health) {}

    public record TestInput(String prompt) {}

    public record TestResult(String modelId, String output, long inputTokens, long outputTokens, long costMicro, long latencyMs, String error) {}

    public record Resolved(String modelId, String blockedBy) {}

    public record ModelPolicy(String agentId, String primaryId, List<String> fallbackIds, String escalationId,
                              String routing, String privacy, Resolved resolved) {}

    public record ModelPolicyInput(String primaryId, List<String> fallbackIds, String escalationId, String routing, String privacy) {}

    /** when: {priority, minTokens, maxTokens, departmentId, agentId, dataClass}, trường null = không ràng buộc */
    public record RoutingRule(String id, int order, String name, Map<String, Object> when, String modelId) {}

    public record RoutingRuleInput(String id, String name, Map<String, Object> when, String modelId) {}

    public record RoutingRulesInput(List<RoutingRuleInput> rules) {}

    public record SimulateInput(String agentId, String priority, Long tokens, String dataClass) {}

    public record Simulation(String modelId, String ruleId, String explanation) {}

    public record CompareInput(String prompt, List<String> modelIds) {}

    public record PerModel(String modelId, long micro) {}

    public record Estimate(long estimateMicro, List<PerModel> perModel) {}

    public record Comparison(String id, String prompt, String createdAt, long estimateMicro, List<TestResult> results) {}
}
