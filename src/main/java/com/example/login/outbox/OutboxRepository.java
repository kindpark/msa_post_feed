package com.example.login.outbox;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface OutboxRepository extends JpaRepository<Outbox, Long> {

    // 서버가 여러 대가 되면 같은 행을 두 대가 동시에 보내지 않게
    // @Lock(PESSIMISTIC_WRITE) + SKIP LOCKED 를 트랜잭션 안에서 쓰는 방식을 검토한다 (API_SPEC §9.3).
    List<Outbox> findTop100ByStatusOrderByIdAsc(@Param("status") String status);

    Optional<Outbox> findByEventId(String eventId);
}

