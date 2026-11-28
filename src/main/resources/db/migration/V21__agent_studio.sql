-- Agent Studio (FE docs/BE_API_SPEC_PART3.md mục 5, 7): lịch sử prompt và chính sách bộ nhớ của agent.

-- Mỗi lần prompt của agent đổi = một phiên bản mới. Không bao giờ sửa phiên bản cũ (khôi phục = tạo bản mới có nội dung cũ).
-- Xoá thì theo agent (agent thật chỉ lưu trữ, không xoá; CASCADE để test dọn được).
CREATE TABLE prompt_version (
    id          UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    agent_id    UUID NOT NULL REFERENCES agent(id) ON DELETE CASCADE,
    version     INT  NOT NULL CHECK (version > 0),
    prompt      TEXT NOT NULL,
    note        TEXT NOT NULL DEFAULT '',
    author      TEXT NOT NULL DEFAULT '',
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (agent_id, version)
);

CREATE FUNCTION prompt_version_immutable() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'prompt_version không sửa được (khôi phục = tạo phiên bản mới)';
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER trg_prompt_version_immutable BEFORE UPDATE ON prompt_version
    FOR EACH ROW EXECUTE FUNCTION prompt_version_immutable();

-- Prompt đang có của agent thành phiên bản 1, để màn Lịch sử không trống và "Khôi phục" có bản để quay về
INSERT INTO prompt_version (agent_id, version, prompt, note, author, created_at)
SELECT id, 1, system_prompt, 'Prompt hiện có khi bật lịch sử', 'Hệ thống', now()
FROM agent WHERE system_prompt IS NOT NULL AND btrim(system_prompt) <> '';

-- Chính sách bộ nhớ ({enabled, autoLoad, autoSummarize, requireReview}); NULL = mặc định. Mới là cấu hình, runtime chưa đọc.
ALTER TABLE agent ADD COLUMN memory_policy JSONB;
