package com.agentoffice.service.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class PipelineServiceTest {
    @Test
    void approvedOnlyWhenFirstLineSaysDuyet() {
        assertTrue(PipelineService.approved("DUYỆT"));
        assertTrue(PipelineService.approved("\n  **Duyệt**\nGhi chú nhỏ"));
        assertTrue(PipelineService.approved("APPROVED"));
    }

    @Test
    void rejectedOrAmbiguousIsNotApproved() {
        assertFalse(PipelineService.approved("TỪ CHỐI\nCâu 3 sai sự thật"));
        assertFalse(PipelineService.approved("Không duyệt vì vi phạm"));
        assertFalse(PipelineService.approved("TU CHOI"));
        assertFalse(PipelineService.approved("Kịch bản khá ổn nhưng cần chỉnh"));
        assertFalse(PipelineService.approved(""));
        assertFalse(PipelineService.approved(null));
    }

    @Test
    void voicePromptIsMachineFormatWithoutSpokenInstruction() {
        // Bước Lồng tiếng đọc nguyên văn: không được có câu hướng dẫn nào đứng trước nội dung.
        assertEquals("lang: en\nHello.\n[pause 1.5]", PipelineService.voicePrompt("EN", "Hello.\n[pause 1.5]"));
        assertFalse(PipelineService.voicePrompt("ES", "Hola").contains("Lồng tiếng"));
    }

    @Test
    void translatePromptKeepsTagsAndReviewPromptAddsNoExtraCriteria() {
        String tr = PipelineService.translatePrompt("DE", "x");
        assertTrue(tr.contains("[pause 1.5]") && tr.contains("[sfx tên ...]"));
        assertFalse(PipelineService.reviewPrompt("x").contains("lỗi sự thật"));   // tiêu chí chỉ nằm trong SOUL của Kiểm duyệt
    }

    @Test
    void laterLineMentioningDuyetDoesNotApprove() {
        assertFalse(PipelineService.approved("TỪ CHỐI\nSau khi sửa sẽ duyệt"));
    }
}
