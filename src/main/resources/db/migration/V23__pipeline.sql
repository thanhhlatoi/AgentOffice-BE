-- Chuỗi agent tự nối: Biên tập -> Kiểm duyệt -> Dịch (EN/ES/DE) -> Lồng tiếng TTS.
-- Mỗi task thuộc chuỗi có một dòng ở đây; PipelineService đọc dòng này khi task xong để tạo task kế tiếp.
CREATE TABLE pipeline_task (
    task_id        UUID PRIMARY KEY REFERENCES task(id) ON DELETE CASCADE,
    run_id         UUID NOT NULL,
    step           SMALLINT NOT NULL CHECK (step BETWEEN 0 AND 3),   -- 0 biên tập, 1 kiểm duyệt, 2 dịch, 3 lồng tiếng
    lang           VARCHAR(8),
    revision       INT NOT NULL DEFAULT 0,
    source_task_id UUID REFERENCES task(id) ON DELETE SET NULL,      -- task có kết quả làm đầu vào cho task này
    title          VARCHAR(300) NOT NULL
);
CREATE INDEX idx_pipeline_task_run ON pipeline_task(run_id);
