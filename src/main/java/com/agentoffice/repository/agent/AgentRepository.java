package com.agentoffice.repository.agent;

import com.agentoffice.entity.agent.Agent;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface AgentRepository extends JpaRepository<Agent, UUID> {
    /** Agent chưa bị xoá (lưu trữ). */
    java.util.List<Agent> findByArchivedAtIsNull(org.springframework.data.domain.Sort sort);

    /** Agent chưa bị xoá có bot Hermes đúng tên (vd. bot báo cáo của Biên tập trưởng). */
    java.util.Optional<Agent> findFirstByHermesProfileAndArchivedAtIsNull(String hermesProfile);

    /** Agent chưa bị xoá có bot Hermes bắt đầu bằng tiền tố (vd. "len-lich-youtube"). */
    java.util.Optional<Agent> findFirstByHermesProfileStartingWithAndArchivedAtIsNull(String prefix);

    /** Agent chưa bị xoá theo tên (vd. các bước của chuỗi pipeline). */
    java.util.Optional<Agent> findFirstByNameAndArchivedAtIsNull(String name);
}
