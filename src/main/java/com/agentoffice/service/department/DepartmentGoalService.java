package com.agentoffice.service.department;

import com.agentoffice.domain.event.EventTypes;
import com.agentoffice.domain.task.GoalStatus;
import com.agentoffice.domain.task.NewTask;
import com.agentoffice.domain.task.Priority;
import com.agentoffice.entity.agent.Agent;
import com.agentoffice.entity.task.Goal;
import com.agentoffice.entity.task.Task;
import com.agentoffice.exception.AppException;
import com.agentoffice.exception.ErrorCode;
import com.agentoffice.exception.NotFoundException;
import com.agentoffice.repository.agent.AgentRepository;
import com.agentoffice.service.event.EventPublisher;
import com.agentoffice.service.task.GoalService;
import com.agentoffice.service.task.TaskService;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Sort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * POST /departments/{id}/goals: trưởng phòng giao một mục tiêu cho nhân viên trong phòng (FE docs/BE_API_SPEC.md 2.10).
 * Chia việc TẤT ĐỊNH, không gọi AI: mỗi nhân viên được chọn nhận một task cùng mục tiêu, làm theo đúng vai trò của mình.
 * Muốn AI chia việc chi tiết (phụ thuộc, ưu tiên) thì dùng POST /goals (qua Planner). Kế hoạch phải trả ngay trong response,
 * nên không chờ Planner được (Hermes có thể mất vài phút).
 * Goal tạo ra đi qua luồng có sẵn: DRAFT -> PLANNING -> RUNNING, task chạy bằng TaskDispatcher, mọi task xong thì
 * OrchestratorService.onTaskFinished kết thúc goal.
 */
@Service
public class DepartmentGoalService {
    private static final Logger log = LoggerFactory.getLogger(DepartmentGoalService.class);
    /** Tối đa số nhân viên nhận việc mỗi lần (khớp mock FE: 2-4 người). */
    static final int MAX_ASSIGNEES = 4;
    static final int MAX_GOAL_LENGTH = 2000;
    private static final int TITLE_PREFIX = 120;

    public record PlanLine(String agentId, String taskTitle, String taskId) {}

    public record GoalResult(String id, String departmentId, String goal, Instant createdAt, List<PlanLine> plan) {}

    private final JdbcTemplate jdbc;
    private final AgentRepository agents;
    private final GoalService goals;
    private final TaskService tasks;
    private final EventPublisher events;

    public DepartmentGoalService(JdbcTemplate jdbc, AgentRepository agents, GoalService goals, TaskService tasks, EventPublisher events) {
        this.jdbc = jdbc;
        this.agents = agents;
        this.goals = goals;
        this.tasks = tasks;
        this.events = events;
    }

    @Transactional
    public GoalResult dispatch(UUID departmentId, String goalText) {
        String goal = goalText == null ? "" : goalText.strip();
        if (goal.isEmpty()) throw new AppException(ErrorCode.VALIDATION, "Mục tiêu không được để trống");
        if (goal.length() > MAX_GOAL_LENGTH) throw new AppException(ErrorCode.VALIDATION, "Mục tiêu tối đa " + MAX_GOAL_LENGTH + " ký tự");

        List<Map<String, Object>> dept = jdbc.queryForList("SELECT name, head_agent_id FROM department WHERE id = ?", departmentId);
        if (dept.isEmpty()) throw new NotFoundException("department", departmentId);
        String deptName = (String) dept.get(0).get("name");
        UUID headId = (UUID) dept.get(0).get("head_agent_id");

        List<Agent> staff = pickStaff(departmentId, headId);
        if (staff.isEmpty()) throw new AppException(ErrorCode.VALIDATION, "Phòng " + deptName + " chưa có nhân viên nhận việc (trừ trưởng phòng, agent OFFLINE)");

        Goal g = goals.create(shorten(goal, 300), goal, departmentId, null);
        goals.move(g.getId(), GoalStatus.PLANNING);
        goals.move(g.getId(), GoalStatus.RUNNING);

        // ghi trước task.created: outbox đọc theo id tăng dần nên FE nhận dispatch trước
        if (headId != null) {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("departmentId", departmentId);
            p.put("headId", headId);
            p.put("goalId", g.getId());
            p.put("targetAgentIds", staff.stream().map(Agent::getId).toList());
            events.publish(EventTypes.DEPARTMENT_DISPATCH, departmentId, p);
        }

        List<PlanLine> plan = new ArrayList<>();
        String colleagues = String.join(", ", staff.stream().map(a -> a.getName() + " (" + a.getRole() + ")").toList());
        for (Agent a : staff) {
            String title = shorten(shorten(goal, TITLE_PREFIX) + " — phần " + a.getRole(), 300);
            Task t = tasks.create(new NewTask(g.getId(), null, a.getId(), "DEPARTMENT", title, input(goal, deptName, a, colleagues), Priority.NORMAL, 0));
            tasks.settle(t.getId());
            plan.add(new PlanLine(a.getId().toString(), title, t.getId().toString()));
        }
        log.info("phòng {} chia mục tiêu {} cho {} nhân viên", deptName, g.getId(), plan.size());
        return new GoalResult(g.getId().toString(), departmentId.toString(), goal, g.getCreatedAt(), plan);
    }

    /** Nhân viên đang hoạt động của phòng, trừ trưởng phòng; ưu tiên người đang IDLE, rồi người vào phòng trước. */
    List<Agent> pickStaff(UUID departmentId, UUID headId) {
        return agents.findByArchivedAtIsNull(Sort.by("createdAt")).stream()
                .filter(a -> departmentId.equals(a.getDepartmentId()) && a.isActive() && !a.getId().equals(headId))
                .sorted(Comparator.comparing(a -> !"IDLE".equals(a.getStatus())))   // sort ổn định: giữ thứ tự createdAt
                .limit(MAX_ASSIGNEES)
                .toList();
    }

    static String input(String goal, String deptName, Agent a, String colleagues) {
        return "Mục tiêu của phòng " + deptName + ":\n" + goal
                + "\n\nPhần việc của bạn: làm phần thuộc vai trò \"" + a.getRole() + "\" để góp vào mục tiêu trên."
                + "\nCùng nhận mục tiêu này: " + colleagues + ". Không làm thay phần của người khác.";
    }

    static String shorten(String s, int max) {
        String one = s.replaceAll("\\s+", " ").strip();
        return one.length() <= max ? one : one.substring(0, max - 1) + "…";
    }
}
