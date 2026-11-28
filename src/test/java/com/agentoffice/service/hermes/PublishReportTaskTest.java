package com.agentoffice.service.hermes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.agentoffice.domain.task.NewTask;
import com.agentoffice.entity.agent.Agent;
import com.agentoffice.entity.task.Task;
import com.agentoffice.repository.agent.AgentRepository;
import com.agentoffice.service.task.TaskService;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class PublishReportTaskTest {
    private final AgentRepository agents = mock(AgentRepository.class);
    private final TaskService tasks = mock(TaskService.class);
    private final UUID headId = UUID.randomUUID();
    private final UUID taskId = UUID.randomUUID();

    private Agent agent(UUID id) {
        Agent a = mock(Agent.class);
        when(a.getId()).thenReturn(id);
        return a;
    }

    @Test void giaoTaskChoBienTapTruongRoiXepHang() {
        Agent head = agent(headId);
        when(agents.findFirstByHermesProfileAndArchivedAtIsNull("bien-tap-truong-1")).thenReturn(Optional.of(head));
        Task created = mock(Task.class);
        when(created.getId()).thenReturn(taskId);
        when(tasks.create(any(NewTask.class))).thenReturn(created);
        when(tasks.settle(taskId)).thenReturn(created);

        Optional<UUID> out = new PublishReportTask(agents, tasks, "bien-tap-truong-1").send("agent-lenlich", "Tiêu đề", "Nội dung");

        assertThat(out).contains(taskId);
        ArgumentCaptor<NewTask> nt = ArgumentCaptor.forClass(NewTask.class);
        verify(tasks).create(nt.capture());
        assertThat(nt.getValue().assigneeAgentId()).isEqualTo(headId);
        assertThat(nt.getValue().createdBy()).isEqualTo("agent-lenlich");
        assertThat(nt.getValue().title()).isEqualTo("Tiêu đề");
        verify(tasks).settle(taskId);
    }

    @Test void khongDatBotHoacKhongThayAgentThiBoQuaChoViecDangKhongHong() {
        assertThat(new PublishReportTask(agents, tasks, "").send("x", "t", "i")).isEmpty();
        when(agents.findFirstByHermesProfileAndArchivedAtIsNull("bot")).thenReturn(Optional.empty());
        assertThat(new PublishReportTask(agents, tasks, "bot").send("x", "t", "i")).isEmpty();
        verify(tasks, never()).create(any());
    }

    @Test void taoTaskLoiThiKhongNemRaNgoai() {
        Agent head = agent(headId);
        when(agents.findFirstByHermesProfileAndArchivedAtIsNull("bot")).thenReturn(Optional.of(head));
        when(tasks.create(any())).thenThrow(new IllegalStateException("db"));
        assertThat(new PublishReportTask(agents, tasks, "bot").send("x", "t", "i")).isEmpty();
    }

    @Test void khongCoAgentGiaoThiTimAgentLenLichTheoTienToBot() {
        Agent head = agent(headId);
        when(agents.findFirstByHermesProfileAndArchivedAtIsNull("bot")).thenReturn(Optional.of(head));
        UUID lenlich = UUID.randomUUID();
        Agent ll = agent(lenlich);
        when(agents.findFirstByHermesProfileStartingWithAndArchivedAtIsNull("len-lich-youtube")).thenReturn(Optional.of(ll));
        Task created = mock(Task.class);
        when(created.getId()).thenReturn(taskId);
        when(tasks.create(any(NewTask.class))).thenReturn(created);
        when(tasks.settle(taskId)).thenReturn(created);
        new PublishReportTask(agents, tasks, "bot").send(null, "t", "i");
        ArgumentCaptor<NewTask> nt = ArgumentCaptor.forClass(NewTask.class);
        verify(tasks).create(nt.capture());
        assertThat(nt.getValue().createdBy()).isEqualTo(lenlich.toString());
    }

    @Test void noiDungCoSoLieuTungKenhVaYeuCauBaoLaiChoChu() {
        String text = PublishReportTask.summary("tự động đăng ngày 2026-11-20", List.of(
                new PublishReportTask.Line("A", "done", 2, 0, null),
                new PublishReportTask.Line("B", "failed", 0, 1, "Mất mạng")));
        assertThat(text).contains("Có 2 kênh: 1 xong, 1 chưa xong hoặc lỗi.")
                .contains("- A: done, đăng 2 video").contains("- B: failed, lỗi/bỏ qua 1 | Mất mạng")
                .contains("tóm tắt ngắn gọn cho chủ công ty");
    }
}
