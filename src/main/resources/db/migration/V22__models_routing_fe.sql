-- Model và định tuyến (FE docs/BE_API_SPEC_PART3.md mục 2, 9): hồ sơ model đầy đủ, chính sách model của agent,
-- luật định tuyến, so sánh đã lưu. id của hồ sơ model với FE = model_profile.name (agent.model_profile lưu đúng chuỗi này).

ALTER TABLE model_profile
    ADD COLUMN label              VARCHAR(100),
    ADD COLUMN base_url           VARCHAR(300),
    ADD COLUMN secret_id          UUID REFERENCES secret(id) ON DELETE SET NULL,
    ADD COLUMN tier               VARCHAR(10) NOT NULL DEFAULT 'BALANCED' CHECK (tier IN ('FAST', 'BALANCED', 'POWER')),
    ADD COLUMN capabilities       JSONB NOT NULL DEFAULT '{"toolUse": false, "json": false, "vision": false}',
    ADD COLUMN context_tokens     INT NOT NULL DEFAULT 8192 CHECK (context_tokens > 0),
    ADD COLUMN max_concurrent     INT NOT NULL DEFAULT 1 CHECK (max_concurrent > 0),
    ADD COLUMN device_id          VARCHAR(100),
    -- sức khoẻ lần kiểm tra gần nhất (POST /models/{id}/check); chưa kiểm tra = UP + checked_at NULL
    ADD COLUMN health_status      VARCHAR(10) NOT NULL DEFAULT 'UP' CHECK (health_status IN ('UP', 'DEGRADED', 'DOWN')),
    ADD COLUMN health_checked_at  TIMESTAMPTZ,
    ADD COLUMN consecutive_errors INT NOT NULL DEFAULT 0 CHECK (consecutive_errors >= 0),
    ADD COLUMN created_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    ADD COLUMN updated_at         TIMESTAMPTZ NOT NULL DEFAULT now();

-- 5 hồ sơ seed của V8
UPDATE model_profile SET label = 'Local nhỏ (Ollama)',   tier = 'FAST',     context_tokens = 32768,  max_concurrent = 2,
       capabilities = '{"toolUse": true, "json": true, "vision": false}' WHERE name = 'local.small';
UPDATE model_profile SET label = 'Local mạnh (Ollama)',  tier = 'BALANCED', context_tokens = 32768,  max_concurrent = 1,
       capabilities = '{"toolUse": true, "json": true, "vision": false}' WHERE name = 'local.strong';
UPDATE model_profile SET label = 'Haiku 5.5',  tier = 'FAST',     context_tokens = 200000, max_concurrent = 20,
       capabilities = '{"toolUse": true, "json": true, "vision": false}' WHERE name = 'cloud.cheap';
UPDATE model_profile SET label = 'Sonnet 5.5', tier = 'BALANCED', context_tokens = 500000, max_concurrent = 10,
       capabilities = '{"toolUse": true, "json": true, "vision": true}' WHERE name = 'cloud.mid';
UPDATE model_profile SET label = 'Opus 5.5',   tier = 'POWER',    context_tokens = 500000, max_concurrent = 6,
       capabilities = '{"toolUse": true, "json": true, "vision": true}' WHERE name = 'cloud.strong';
UPDATE model_profile SET label = name WHERE label IS NULL;
ALTER TABLE model_profile ALTER COLUMN label SET NOT NULL;

-- Chính sách model của agent. Model chính = agent.model_profile (một nguồn duy nhất, bot Hermes đọc từ đó).
-- Chưa có dòng = mặc định: không dự phòng, leo thang theo model_profile.escalate_to, FIXED, ANY.
CREATE TABLE agent_model_policy (
    agent_id      UUID PRIMARY KEY REFERENCES agent(id) ON DELETE CASCADE,
    fallback_ids  JSONB NOT NULL DEFAULT '[]',
    escalation_id VARCHAR(50),
    routing       VARCHAR(10) NOT NULL DEFAULT 'FIXED' CHECK (routing IN ('FIXED', 'RULES', 'TIERED')),
    privacy       VARCHAR(12) NOT NULL DEFAULT 'ANY' CHECK (privacy IN ('ANY', 'TRUSTED', 'LOCAL_ONLY')),
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Luật định tuyến, theo thứ tự (ord = độ ưu tiên). PUT thay toàn bộ.
CREATE TABLE routing_rule (
    id         UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    ord        INT NOT NULL UNIQUE CHECK (ord > 0),
    name       VARCHAR(100) NOT NULL,
    cond       JSONB NOT NULL DEFAULT '{}',
    model_name VARCHAR(50) NOT NULL REFERENCES model_profile(name) ON UPDATE CASCADE
);

-- So sánh model đã lưu (kết quả là ảnh chụp lúc chạy, chỉ để xem lại)
CREATE TABLE model_comparison (
    id             UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    prompt         TEXT NOT NULL,
    estimate_micro BIGINT NOT NULL DEFAULT 0,
    results        JSONB NOT NULL DEFAULT '[]',
    run_at         TIMESTAMPTZ,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX model_comparison_created_idx ON model_comparison (created_at DESC);
