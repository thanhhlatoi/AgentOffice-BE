package com.agentoffice.controller.fe;

import com.agentoffice.dto.fe.ModelsDto;
import com.agentoffice.service.model.ModelCatalogService;
import com.agentoffice.service.model.ModelPolicyService;
import com.agentoffice.service.model.ModelRunService;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import com.agentoffice.service.redis.RedisCoordinator;
import java.time.Duration;

/** Model và định tuyến (FE api/studio.ts). Hợp đồng: FE docs/BE_API_SPEC_PART3.md mục 2, 7, 9. */
@RestController
@RequestMapping("/api/fe")
public class ModelsController {
    private final ModelCatalogService catalog;
    private final ModelPolicyService policies;
    private final ModelRunService runs;
    private final RedisCoordinator redis;

    public ModelsController(ModelCatalogService catalog, ModelPolicyService policies, ModelRunService runs, RedisCoordinator redis) {
        this.catalog = catalog;
        this.policies = policies;
        this.runs = runs;
        this.redis = redis;
    }

    // ---- hồ sơ model
    @GetMapping("/models")
    public List<ModelsDto.ModelProfile> models() { return catalog.list(); }

    @PostMapping("/models")
    @ResponseStatus(HttpStatus.CREATED)
    public ModelsDto.ModelProfile create(@RequestBody ModelsDto.ModelProfileInput body) { return catalog.create(body); }

    @PutMapping("/models/{id}")
    public ModelsDto.ModelProfile update(@PathVariable String id, @RequestBody ModelsDto.ModelProfileInput body) { return catalog.update(id, body); }

    /** Không tốn token: chỉ hỏi danh sách model của máy chạy / gateway */
    @PostMapping("/models/{id}/check")
    public ModelsDto.ConnectionCheck check(@PathVariable String id) { return catalog.check(id); }

    /** Gọi thật, tốn token với model CLOUD */
    @PostMapping("/models/{id}/test")
    public ModelsDto.TestResult test(@PathVariable String id, @RequestBody ModelsDto.TestInput body) {
        redis.requirePermit("model-test", "global", 5, Duration.ofMinutes(1));
        return runs.test(id, body);
    }

    // ---- chính sách model của agent
    @GetMapping("/agents/{id}/model-policy")
    public ModelsDto.ModelPolicy policy(@PathVariable UUID id) { return policies.get(id); }

    @PutMapping("/agents/{id}/model-policy")
    public ModelsDto.ModelPolicy putPolicy(@PathVariable UUID id, @RequestBody ModelsDto.ModelPolicyInput body) { return policies.put(id, body); }

    @GetMapping("/model-policies")
    public List<ModelsDto.ModelPolicy> allPolicies() { return policies.all(); }

    // ---- luật định tuyến
    @GetMapping("/routing-rules")
    public List<ModelsDto.RoutingRule> rules() { return policies.rules(); }

    @PutMapping("/routing-rules")
    public List<ModelsDto.RoutingRule> putRules(@RequestBody ModelsDto.RoutingRulesInput body) { return policies.putRules(body); }

    @PostMapping("/routing/simulate")
    public ModelsDto.Simulation simulate(@RequestBody ModelsDto.SimulateInput body) { return policies.simulate(body); }

    // ---- so sánh model
    @PostMapping("/comparisons/estimate")
    public ModelsDto.Estimate estimate(@RequestBody ModelsDto.CompareInput body) { return runs.estimate(body); }

    /** Gọi thật 2–4 model; kết quả chưa lưu */
    @PostMapping("/comparisons/run")
    public ModelsDto.Comparison run(@RequestBody ModelsDto.CompareInput body) {
        redis.requirePermit("model-comparison", "global", 2, Duration.ofMinutes(1));
        return runs.run(body);
    }

    @PostMapping("/comparisons")
    @ResponseStatus(HttpStatus.CREATED)
    public ModelsDto.Comparison save(@RequestBody ModelsDto.Comparison body) { return runs.save(body); }

    @GetMapping("/comparisons")
    public List<ModelsDto.Comparison> comparisons() { return runs.list(); }
}
