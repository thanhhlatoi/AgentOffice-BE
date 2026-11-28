-- Mẫu agent theo hợp đồng FE (docs FE: BE_API_SPEC_PART3 mục 5 và 12, types/studio.ts AgentTemplate).
-- agent_template.name giữ làm MÃ duy nhất (vd ops.hermes, mine-1a2b3c4d); tên hiển thị nằm ở title.
-- department đóng vai trò "group" (nhóm hiển thị) để DepartmentService vẫn đổi tên/chặn xoá phòng như cũ.

ALTER TABLE agent_template
    ADD COLUMN title             VARCHAR(80),
    ADD COLUMN kind              VARCHAR(10) NOT NULL DEFAULT 'BUILTIN',
    ADD COLUMN version           INT         NOT NULL DEFAULT 1,
    ADD COLUMN description       TEXT        NOT NULL DEFAULT '',
    ADD COLUMN prompt_notes      JSONB       NOT NULL DEFAULT '[]'::jsonb,   -- [{section, note}]
    ADD COLUMN variables         JSONB       NOT NULL DEFAULT '[]'::jsonb,   -- [{key, label, default, required}]
    ADD COLUMN suggested_tools   JSONB       NOT NULL DEFAULT '[]'::jsonb,   -- [{toolId, scope}]: CHỈ đề xuất, không tự cấp quyền
    ADD COLUMN model_requirement JSONB       NOT NULL DEFAULT '{}'::jsonb,   -- {preferLocal, needsToolUse, minTier}
    ADD COLUMN locked            BOOLEAN     NOT NULL DEFAULT FALSE,         -- mẫu dựng sẵn: chỉ nhân bản, không xoá
    ADD COLUMN created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    ADD COLUMN updated_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    ADD CONSTRAINT agent_template_kind_chk CHECK (kind IN ('BUILTIN', 'MINE', 'IMPORTED'));

-- Mẫu seed sẵn (V8) thành BUILTIN khoá; đề xuất công cụ lấy từ default_tools (tên tool -> id tool)
UPDATE agent_template t SET
    title = left(t.role, 80),
    kind = 'BUILTIN',
    locked = TRUE,
    model_requirement = jsonb_build_object('preferLocal', coalesce(t.model_profile LIKE 'local.%', FALSE), 'needsToolUse', jsonb_array_length(coalesce(t.default_tools, '[]'::jsonb)) > 0),
    suggested_tools = coalesce((
        SELECT jsonb_agg(jsonb_build_object('toolId', tool.id::text, 'scope', coalesce(d -> 'scope', '{}'::jsonb)))
        FROM jsonb_array_elements(coalesce(t.default_tools, '[]'::jsonb)) d
        JOIN tool ON tool.name = d ->> 'tool'), '[]'::jsonb);

ALTER TABLE agent_template ALTER COLUMN title SET NOT NULL;

-- Agent tạo từ mẫu: biết mẫu nào, bản nào (để báo "Mẫu có bản mới") và giá trị biến đã điền (để đồng bộ prompt sau này)
ALTER TABLE agent
    ADD COLUMN template_id        UUID REFERENCES agent_template(id) ON DELETE SET NULL,
    ADD COLUMN template_version   INT,
    ADD COLUMN template_variables JSONB NOT NULL DEFAULT '{}'::jsonb;

CREATE INDEX idx_agent_template ON agent(template_id) WHERE template_id IS NOT NULL;
