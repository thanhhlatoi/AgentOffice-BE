package com.agentoffice.service.karma;

import static org.assertj.core.api.Assertions.assertThat;

import com.agentoffice.dto.karma.KarmaDto;
import com.agentoffice.entity.event.DomainEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class KarmaProgressServiceTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static DomainEvent ev(String json) {
        return new DomainEvent("karma.progress", UUID.randomUUID(), json);
    }

    private static KarmaDto.Project only(List<DomainEvent> events) {
        List<KarmaDto.Project> out = KarmaProgressService.fold(events, MAPPER);
        assertThat(out).hasSize(1);
        return out.get(0);
    }

    @Test void aggregateIdIsStablePerProject() {
        assertThat(KarmaProgressService.aggregateId("015")).isEqualTo(KarmaProgressService.aggregateId("015"));
        assertThat(KarmaProgressService.aggregateId("015")).isNotEqualTo(KarmaProgressService.aggregateId("016"));
    }

    @Test void foldShowsCurrentStepAndPerStepScores() {
        KarmaDto.Project p = only(List.of(
                ev("{\"projectId\":\"015\",\"title\":\"MA\",\"stage\":\"RUN\",\"status\":\"RUNNING\"}"),
                ev("{\"projectId\":\"015\",\"stage\":\"EDIT\",\"status\":\"PASSED\",\"lang\":\"vi\",\"round\":1}"),
                ev("{\"projectId\":\"015\",\"stage\":\"REVIEW\",\"status\":\"NEEDS_FIX\",\"lang\":\"vi\",\"round\":1,\"score\":6.75}"),
                ev("{\"projectId\":\"015\",\"stage\":\"EDIT\",\"status\":\"RUNNING\",\"lang\":\"vi\",\"round\":2}")));
        assertThat(p.title()).isEqualTo("MA");
        assertThat(p.overall()).isEqualTo(KarmaDto.Status.RUNNING);
        assertThat(p.currentStep()).isEqualTo("edit/vi");
        assertThat(p.steps()).extracting(KarmaDto.Step::key).containsExactly("edit/vi", "review/vi");
        assertThat(p.steps().get(0).round()).isEqualTo(2);              // vòng mới ghi đè vòng cũ cùng bước
        assertThat(p.steps().get(1).score()).isEqualTo(6.75);
    }

    @Test void failureKeepsWhereItBrokeAndTheMessage() {
        KarmaDto.Project p = only(List.of(
                ev("{\"projectId\":\"015\",\"stage\":\"RUN\",\"status\":\"RUNNING\"}"),
                ev("{\"projectId\":\"015\",\"stage\":\"TRANSLATE\",\"status\":\"PASSED\",\"lang\":\"en\",\"score\":9}"),
                ev("{\"projectId\":\"015\",\"stage\":\"TRANSLATE\",\"status\":\"FAILED\",\"lang\":\"de\",\"error\":\"model sập\"}"),
                ev("{\"projectId\":\"015\",\"stage\":\"RUN\",\"status\":\"FAILED\",\"error\":\"1/3 ngôn ngữ chưa xong\"}")));
        assertThat(p.overall()).isEqualTo(KarmaDto.Status.FAILED);
        assertThat(p.error()).isEqualTo("1/3 ngôn ngữ chưa xong");
        KarmaDto.Step de = p.steps().stream().filter(s -> "translate/de".equals(s.key())).findFirst().orElseThrow();
        assertThat(de.status()).isEqualTo(KarmaDto.Status.FAILED);
        assertThat(de.error()).isEqualTo("model sập");
        assertThat(p.steps()).filteredOn(s -> "translate/en".equals(s.key())).extracting(KarmaDto.Step::status)
                .containsExactly(KarmaDto.Status.PASSED);
    }

    @Test void newRunClearsStaleStepsAndError() {
        KarmaDto.Project p = only(List.of(
                ev("{\"projectId\":\"015\",\"stage\":\"RUN\",\"status\":\"RUNNING\"}"),
                ev("{\"projectId\":\"015\",\"stage\":\"REVIEW\",\"status\":\"FAILED\",\"lang\":\"vi\",\"error\":\"không tìm thấy claude\"}"),
                ev("{\"projectId\":\"015\",\"stage\":\"RUN\",\"status\":\"FAILED\",\"error\":\"không tìm thấy claude\"}"),
                ev("{\"projectId\":\"015\",\"stage\":\"RUN\",\"status\":\"RUNNING\"}")));
        assertThat(p.overall()).isEqualTo(KarmaDto.Status.RUNNING);
        assertThat(p.error()).isNull();
        assertThat(p.steps()).isEmpty();
    }

    @Test void projectsAreSeparatedAndCorruptRowsSkipped() {
        List<KarmaDto.Project> out = KarmaProgressService.fold(List.of(
                ev("{\"projectId\":\"015\",\"stage\":\"RUN\",\"status\":\"RUNNING\"}"),
                ev("không phải json"),
                ev("{\"projectId\":\"016\",\"stage\":\"RUN\",\"status\":\"DONE\"}"),
                ev("{\"projectId\":\"017\",\"stage\":\"KHONG_CO\",\"status\":\"RUNNING\"}")), MAPPER);
        assertThat(out).extracting(KarmaDto.Project::projectId).containsExactlyInAnyOrder("015", "016", "017");
        assertThat(out.stream().filter(x -> x.projectId().equals("016")).findFirst().orElseThrow().overall())
                .isEqualTo(KarmaDto.Status.DONE);
    }
}
