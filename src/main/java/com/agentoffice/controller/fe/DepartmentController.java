package com.agentoffice.controller.fe;

import com.agentoffice.dto.fe.OfficeDto;
import com.agentoffice.exception.AppException;
import com.agentoffice.exception.ErrorCode;
import com.agentoffice.exception.NotFoundException;
import com.agentoffice.service.department.DepartmentGoalService;
import com.agentoffice.service.department.DepartmentService;
import com.agentoffice.service.fe.ViewService;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

/** Hành động của phòng ban (CRUD phòng nằm ở OfficeController): trưởng phòng giao mục tiêu, đổi trưởng phòng. */
@RestController
@RequestMapping("/api/fe/departments/{id}")
public class DepartmentController {
    public record GoalBody(String goal) {}

    public record HeadBody(String agentId) {}

    private final DepartmentGoalService goals;
    private final DepartmentService departments;
    private final ViewService view;

    public DepartmentController(DepartmentGoalService goals, DepartmentService departments, ViewService view) {
        this.goals = goals;
        this.departments = departments;
        this.view = view;
    }

    /** Body {goal}. Trả GoalResult kèm plan (mỗi nhân viên một task). 400 nếu phòng chưa có nhân viên. */
    @PostMapping("/goals")
    @ResponseStatus(HttpStatus.CREATED)
    public DepartmentGoalService.GoalResult createGoal(@PathVariable UUID id, @RequestBody GoalBody body) {
        return goals.dispatch(id, body.goal());
    }

    /** Body {agentId}. Trả phòng sau khi đổi (headAgentId mới). */
    @PostMapping("/head")
    public OfficeDto.Department setHead(@PathVariable UUID id, @RequestBody HeadBody body) {
        if (body.agentId() == null || body.agentId().isBlank()) throw new AppException(ErrorCode.VALIDATION, "Cần agentId");
        UUID agentId;
        try {
            agentId = UUID.fromString(body.agentId().trim());
        } catch (IllegalArgumentException e) {
            throw new AppException(ErrorCode.VALIDATION, "agentId không hợp lệ");
        }
        departments.setHead(id, agentId);
        return view.departments().stream().filter(d -> d.id().equals(id.toString())).findFirst()
                .orElseThrow(() -> new NotFoundException("department", id));
    }
}
