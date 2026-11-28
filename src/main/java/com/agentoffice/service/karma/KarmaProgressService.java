package com.agentoffice.service.karma;

import com.agentoffice.domain.event.EventTypes;
import com.agentoffice.dto.karma.KarmaDto;
import com.agentoffice.entity.event.DomainEvent;
import com.agentoffice.repository.event.DomainEventRepository;
import com.agentoffice.service.event.EventPublisher;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Nhận tiến độ KarmaStoryAI và đẩy cho FE qua outbox: mỗi sự kiện là một dòng domain_event "karma.progress",
 * nên SSE /api/events/stream có sẵn phát luôn (name = karma.progress, data = payload JSON), không cần kênh mới.
 * Ảnh chụp cho FE được gấp (fold) từ chính các dòng đó, không có bảng riêng.
 */
@Service
public class KarmaProgressService {
    private static final Logger log = LoggerFactory.getLogger(KarmaProgressService.class);
    private static final int HISTORY_LIMIT = 200;

    private final EventPublisher events;
    private final DomainEventRepository repo;
    private final ObjectMapper mapper;

    public KarmaProgressService(EventPublisher events, DomainEventRepository repo, ObjectMapper mapper) {
        this.events = events;
        this.repo = repo;
        this.mapper = mapper;
    }

    /** Một dự án = một aggregate: id suy ra cố định từ projectId nên không cần bảng ánh xạ. */
    static UUID aggregateId(String projectId) {
        return UUID.nameUUIDFromBytes(("karma:" + projectId).getBytes(StandardCharsets.UTF_8));
    }

    @Transactional
    public void record(KarmaDto.Progress p) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("projectId", p.projectId());
        put(payload, "title", p.title());
        payload.put("stage", p.stage());
        payload.put("status", p.status());
        put(payload, "lang", p.lang());
        put(payload, "round", p.round());
        put(payload, "score", p.score());
        put(payload, "message", p.message());
        put(payload, "error", p.error());
        events.publish(EventTypes.KARMA_PROGRESS, aggregateId(p.projectId()), payload);
    }

    @Transactional(readOnly = true)
    public List<KarmaDto.Project> projects() {
        return fold(repo.findByTypeOrderByIdAsc(EventTypes.KARMA_PROGRESS), mapper);
    }

    @Transactional(readOnly = true)
    public List<KarmaDto.Event> history(String projectId) {
        List<DomainEvent> rows = new ArrayList<>(
                repo.findTop200ByTypeAndAggregateIdOrderByIdDesc(EventTypes.KARMA_PROGRESS, aggregateId(projectId)));
        java.util.Collections.reverse(rows);   // cũ → mới
        List<KarmaDto.Event> out = new ArrayList<>();
        for (DomainEvent e : rows) {
            JsonNode p = parse(e, mapper);
            if (p != null) out.add(new KarmaDto.Event(e.getCreatedAt(), stage(p), text(p, "lang"), status(p),
                    integer(p, "round"), number(p, "score"), text(p, "message"), text(p, "error")));
        }
        return out;
    }

    /** Gấp các sự kiện (cũ → mới) thành trạng thái hiện tại của từng dự án. Hàm thuần, test không cần DB. */
    static List<KarmaDto.Project> fold(List<DomainEvent> events, ObjectMapper mapper) {
        Map<String, Acc> byProject = new LinkedHashMap<>();
        for (DomainEvent e : events) {
            JsonNode p = parse(e, mapper);
            if (p == null || text(p, "projectId") == null) continue;
            Acc a = byProject.computeIfAbsent(text(p, "projectId"), k -> new Acc());
            KarmaDto.Stage stage = stage(p);
            KarmaDto.Status status = status(p);
            if (stage == null || status == null) continue;
            if (text(p, "title") != null) a.title = text(p, "title");
            a.updatedAt = e.getCreatedAt();
            if (stage == KarmaDto.Stage.RUN) {
                if (status == KarmaDto.Status.RUNNING) {   // lượt chạy mới: kết quả bước cũ không còn đáng tin
                    a.steps.clear();
                    a.startedAt = e.getCreatedAt();
                    a.error = null;
                }
                a.overall = status;
                if (status == KarmaDto.Status.FAILED) a.error = text(p, "error");
                continue;
            }
            String lang = text(p, "lang");
            String key = stage.name().toLowerCase() + (stage == KarmaDto.Stage.TRANSLATE || stage == KarmaDto.Stage.TTS || lang != null ? "/" + lang : "");
            a.steps.put(key, new KarmaDto.Step(key, stage, lang, status, integer(p, "round"), number(p, "score"),
                    text(p, "message"), text(p, "error"), e.getCreatedAt()));
            a.current = key;
        }
        List<KarmaDto.Project> out = new ArrayList<>();
        byProject.forEach((id, a) -> out.add(new KarmaDto.Project(id, a.title != null ? a.title : id, a.overall,
                currentStep(a), a.startedAt != null ? a.startedAt : a.updatedAt, a.updatedAt, a.error,
                new ArrayList<>(a.steps.values()))));
        out.sort(Comparator.comparing(KarmaDto.Project::updatedAt, Comparator.nullsLast(Comparator.reverseOrder())));
        return out;
    }

    /** Bước đang chạy gần nhất; không có thì bước cuối cùng được báo. */
    private static String currentStep(Acc a) {
        return a.steps.values().stream().filter(s -> s.status() == KarmaDto.Status.RUNNING)
                .max(Comparator.comparing(KarmaDto.Step::at)).map(KarmaDto.Step::key).orElse(a.current);
    }

    private static final class Acc {
        String title;
        KarmaDto.Status overall = KarmaDto.Status.RUNNING;
        java.time.Instant startedAt, updatedAt;
        String error, current;
        final Map<String, KarmaDto.Step> steps = new LinkedHashMap<>();
    }

    private static JsonNode parse(DomainEvent e, ObjectMapper mapper) {
        try {
            return mapper.readTree(e.getPayload());
        } catch (JsonProcessingException ex) {
            log.warn("Bỏ qua event karma.progress {} có payload hỏng", e.getId());
            return null;
        }
    }

    private static void put(Map<String, Object> m, String key, Object value) {
        if (value != null) m.put(key, value);
    }

    private static String text(JsonNode p, String f) {
        JsonNode n = p.get(f);
        return n == null || n.isNull() || n.asText().isBlank() ? null : n.asText();
    }

    private static Integer integer(JsonNode p, String f) {
        JsonNode n = p.get(f);
        return n == null || !n.isNumber() ? null : n.asInt();
    }

    private static Double number(JsonNode p, String f) {
        JsonNode n = p.get(f);
        return n == null || !n.isNumber() ? null : n.asDouble();
    }

    private static KarmaDto.Stage stage(JsonNode p) {
        try { return KarmaDto.Stage.valueOf(text(p, "stage")); } catch (RuntimeException e) { return null; }
    }

    private static KarmaDto.Status status(JsonNode p) {
        try { return KarmaDto.Status.valueOf(text(p, "status")); } catch (RuntimeException e) { return null; }
    }
}
