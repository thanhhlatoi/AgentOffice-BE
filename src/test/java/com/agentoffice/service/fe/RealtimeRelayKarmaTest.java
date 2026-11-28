package com.agentoffice.service.fe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.agentoffice.entity.event.DomainEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** karma.progress đi tới FE qua STOMP (/topic/agents) đúng dạng message FE, không có id (không tham gia đồng bộ khoảng trống). */
class RealtimeRelayKarmaTest {
    // Nhánh karma không đụng repository/view/broker nên không cần dựng chúng.
    private final RealtimeRelay relay = new RealtimeRelay(null, null, null, new ObjectMapper());

    private static DomainEvent karma(String payload) {
        return new DomainEvent("karma.progress", UUID.randomUUID(), payload);
    }

    @Test void forwardsProgressAsFeMessageWithoutId() {
        List<Map<String, Object>> out = relay.messagesFor(karma(
                "{\"projectId\":\"015\",\"title\":\"MA\",\"stage\":\"REVIEW\",\"status\":\"NEEDS_FIX\",\"lang\":\"vi\",\"round\":1,\"score\":6.75,"
                        + "\"message\":\"twist\",\"occurredAt\":\"2026-11-11T18:00:00Z\"}"));
        assertThat(out).hasSize(1);
        Map<String, Object> m = out.get(0);
        assertThat(m).containsEntry("type", "karma.progress").containsEntry("projectId", "015").containsEntry("stage", "REVIEW")
                .containsEntry("status", "NEEDS_FIX").containsEntry("lang", "vi").containsEntry("round", 1).containsEntry("score", 6.75)
                .containsEntry("at", "2026-11-11T18:00:00Z");
        assertThat(m).doesNotContainKeys("id", "occurredAt");
    }

    @Test void dropsNullFields() {
        Map<String, Object> m = relay.messagesFor(karma("{\"projectId\":\"015\",\"stage\":\"RUN\",\"status\":\"RUNNING\",\"error\":null}")).get(0);
        assertThat(m).doesNotContainKey("error");
    }

    @Test void corruptPayloadFailsLoudlyLikeOtherEvents() {
        assertThatThrownBy(() -> relay.messagesFor(karma("không phải json"))).isInstanceOf(IllegalStateException.class);
    }
}
