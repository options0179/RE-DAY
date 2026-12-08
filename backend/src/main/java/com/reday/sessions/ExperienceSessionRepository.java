package com.reday.sessions;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

public interface ExperienceSessionRepository extends JpaRepository<ExperienceSession, String> {
  List<ExperienceSession> findByOwnerIdOrderByUpdatedAtDesc(Long ownerId);

  Optional<ExperienceSession> findFirstByOwnerIdAndStatusOrderByUpdatedAtDesc(Long ownerId, SessionStatus status);

  // NFR-LOCK-01: 읽은 뒤 버전이 바뀌지 않았을 때만 다음 단계로 진행한다. 바뀐 행이 없으면 0.
  @Modifying(clearAutomatically = true)
  @Query("""
      update ExperienceSession s
      set s.currentStepIndex = s.currentStepIndex + 1, s.stateVersion = s.stateVersion + 1,
          s.draftResponse = null, s.status = com.reday.sessions.SessionStatus.IN_PROGRESS, s.updatedAt = :now
      where s.id = :id and s.stateVersion = :expectedStateVersion
      """)
  int advance(String id, int expectedStateVersion, Instant now);
}
