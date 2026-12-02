package com.indie.concert.domain.concert.repository;

import com.indie.concert.domain.concert.entity.ConcertSessionEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ConcertSessionJpaRepository extends JpaRepository<ConcertSessionEntity, Long>, ConcertSessionRepository {

    @Override
    @Modifying
    @Query(value = "UPDATE concert_session SET cancel_notice_id = NULL WHERE id = :id AND cancel_notice_id = :noticeId",
            nativeQuery = true)
    int clearCancelNotice(@Param("id") long id, @Param("noticeId") long noticeId);
}
