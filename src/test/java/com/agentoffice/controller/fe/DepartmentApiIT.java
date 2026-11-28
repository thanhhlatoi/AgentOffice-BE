package com.agentoffice.controller.fe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.agentoffice.domain.event.EventTypes;
import com.agentoffice.entity.agent.Agent;
import com.agentoffice.support.PostgresIT;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

/** POST /api/fe/departments/{id}/goals và /head trên Postgres thật. */
@AutoConfigureMockMvc
class DepartmentApiIT extends PostgresIT {
    @Autowired MockMvc mvc;

    UUID dept;
    Agent head;

    @BeforeEach
    void department() {
        dept = jdbc.queryForObject("""
                INSERT INTO department(name, slug, icon, color, props, monitors_per_desk, sort_order)
                SELECT 'Phòng Thử ' || s, 'phong-thu-' || s, 'building', '#123456', '{}', 1, 99
                FROM substr(md5(random()::text), 1, 8) AS s RETURNING id""", UUID.class);   // tên/slug ngẫu nhiên: bảng department không bị dọn giữa các test
        head = member("Trưởng");
        jdbc.update("UPDATE department SET head_agent_id = ? WHERE id = ?", head.getId(), dept);
    }

    private Agent member(String name) {
        Agent a = agent(name);
        jdbc.update("UPDATE agent SET department_id = ? WHERE id = ?", dept, a.getId());
        return a;
    }

    private String goal(String text) {
        return "{\"goal\":\"" + text + "\"}";
    }

    @Test void goalSplitsToStaffExcludingHeadAndIdleFirst() throws Exception {
        Agent busy = member("Bận");
        jdbc.update("UPDATE agent SET status = 'WORKING' WHERE id = ?", busy.getId());
        Agent idle = member("Rảnh");
        member("Tắt");
        jdbc.update("UPDATE agent SET status = 'OFFLINE' WHERE name = 'Tắt'");

        mvc.perform(post("/api/fe/departments/" + dept + "/goals").contentType(MediaType.APPLICATION_JSON).content(goal("Làm 3 video")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.departmentId").value(dept.toString()))
                .andExpect(jsonPath("$.goal").value("Làm 3 video"))
                .andExpect(jsonPath("$.plan.length()").value(2))                    // không gồm trưởng phòng, agent OFFLINE
                .andExpect(jsonPath("$.plan[0].agentId").value(idle.getId().toString()))   // IDLE trước
                .andExpect(jsonPath("$.plan[1].agentId").value(busy.getId().toString()))
                .andExpect(jsonPath("$.plan[0].taskId").isNotEmpty());

        assertThat(jdbc.queryForObject("SELECT status FROM goal WHERE department_id = ?", String.class, dept)).isEqualTo("RUNNING");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM task WHERE status = 'QUEUED'", Long.class)).isEqualTo(2);
        // dispatch ghi TRƯỚC task.created
        Long dispatchId = jdbc.queryForObject("SELECT id FROM domain_event WHERE type = ?", Long.class, EventTypes.DEPARTMENT_DISPATCH);
        Long firstTask = jdbc.queryForObject("SELECT min(id) FROM domain_event WHERE type = ?", Long.class, EventTypes.TASK_CREATED);
        assertThat(dispatchId).isLessThan(firstTask);
    }

    @Test void goalWithoutStaffIs400() throws Exception {
        mvc.perform(post("/api/fe/departments/" + dept + "/goals").contentType(MediaType.APPLICATION_JSON).content(goal("X")))
                .andExpect(status().isBadRequest());
    }

    @Test void blankGoalIs400AndUnknownDepartmentIs404() throws Exception {
        member("NV");
        mvc.perform(post("/api/fe/departments/" + dept + "/goals").contentType(MediaType.APPLICATION_JSON).content(goal("  ")))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/fe/departments/" + UUID.randomUUID() + "/goals").contentType(MediaType.APPLICATION_JSON).content(goal("X")))
                .andExpect(status().isNotFound());
    }

    @Test void setHeadMovesHeadFlag() throws Exception {
        Agent next = member("Mới");
        mvc.perform(post("/api/fe/departments/" + dept + "/head").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"agentId\":\"" + next.getId() + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.headAgentId").value(next.getId().toString()));
        assertThat(jdbc.queryForObject("SELECT head_agent_id FROM department WHERE id = ?", UUID.class, dept)).isEqualTo(next.getId());
    }

    @Test void setHeadRejectsAgentOutsideDepartment() throws Exception {
        Agent outsider = agent("Ngoài");
        mvc.perform(post("/api/fe/departments/" + dept + "/head").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"agentId\":\"" + outsider.getId() + "\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/fe/departments/" + dept + "/head").contentType(MediaType.APPLICATION_JSON).content("{\"agentId\":\"abc\"}"))
                .andExpect(status().isBadRequest());
    }
}
