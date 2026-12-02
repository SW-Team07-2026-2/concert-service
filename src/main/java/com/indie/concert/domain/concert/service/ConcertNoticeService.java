package com.indie.concert.domain.concert.service;

import com.indie.concert.domain.booking.repository.BookingRepository;
import com.indie.concert.domain.concert.dto.event.ConcertEvents;
import com.indie.concert.domain.concert.dto.request.NoticeCreateRequest;
import com.indie.concert.domain.concert.dto.request.NoticeUpdateRequest;
import com.indie.concert.domain.concert.dto.response.ArtistRef;
import com.indie.concert.domain.concert.dto.response.NoticeView;
import com.indie.concert.domain.concert.entity.ConcertEntity;
import com.indie.concert.domain.concert.entity.ConcertNoticeEntity;
import com.indie.concert.domain.concert.entity.ConcertSessionEntity;
import com.indie.concert.domain.concert.repository.ConcertNoticeRepository;
import com.indie.concert.domain.concert.repository.ConcertRepository;
import com.indie.concert.domain.concert.repository.ConcertSessionRepository;
import com.indie.concert.domain.concert.repository.VenueRepository;
import com.indie.concert.global.common.exception.CommonErrorCode;
import com.indie.concert.global.common.exception.GeneralException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * 공연 변경 공지 - 관리자(Studio)가 쓰고, 고치고, 지웁니다. 공개 공연 상세가 최신순으로 보여 줍니다.
 * 새 공지만 알림을 보냅니다 (concert.notice_posted - 라인업 팔로워 + 확정 예매자). 고치기, 지우기는 알림이 없습니다.
 * 회차 취소, 연기 공지는 바로 저장하고 알림은 그 회차 환불이 모두 끝난 뒤 보냅니다 (환불받은 예매자 + 라인업 팔로워).
 * 공연 값(일정, 공연장, 예매 오픈 등)은 공지와 따로 공연 수정(PATCH)으로 바꿉니다.
 */
@Service
public class ConcertNoticeService {

    private static final Logger log = LoggerFactory.getLogger(ConcertNoticeService.class);

    private final ConcertNoticeRepository notices;
    private final ConcertRepository concertRepository;
    private final VenueRepository venueRepository;
    private final BookingRepository bookingRepository;
    private final ConcertSessionRepository sessionRepository;
    private final LineupReader lineupReader;
    private final ConcertEvents events;
    private final TransactionTemplate tx;
    private final Clock clock;

    public ConcertNoticeService(ConcertNoticeRepository notices, ConcertRepository concertRepository, VenueRepository venueRepository,
                                BookingRepository bookingRepository, ConcertSessionRepository sessionRepository,
                                LineupReader lineupReader, ConcertEvents events, TransactionTemplate tx, Clock clock) {
        this.notices = notices;
        this.concertRepository = concertRepository;
        this.venueRepository = venueRepository;
        this.bookingRepository = bookingRepository;
        this.sessionRepository = sessionRepository;
        this.lineupReader = lineupReader;
        this.events = events;
        this.tx = tx;
        this.clock = clock;
    }

    /**
     * ConcertNotice 목록을 조회합니다.
     *
     * @param concertId 공연 ID
     */
    @Transactional(readOnly = true)
    public List<NoticeView> list(long concertId) {
        concert(concertId);
        return notices.findByConcertIdOrderByIdDesc(concertId).stream().map(NoticeView::of).toList();
    }

    /**
     * ConcertNotice 정보를 등록합니다.
     *
     * @param concertId 공연 ID
     * @param r 등록할 공연 공지
     */
    @Transactional
    public NoticeView create(long concertId, NoticeCreateRequest r) {
        ConcertEntity c = concert(concertId);
        ConcertNoticeEntity notice = notices.save(new ConcertNoticeEntity(concertId, r.kind(), r.title().strip(), r.body().strip(),
                OffsetDateTime.now(clock)));
        List<Long> artistIds = lineupReader.of(concertId).stream().map(ArtistRef::id).toList();
        List<Long> bookers = bookingRepository.findConfirmedUserIds(concertId);
        events.noticePosted(c, venueRepository.findById(c.getVenueId()).orElseThrow(), notice, artistIds, bookers);
        log.info("concert_notice_created concertId={} noticeId={} kind={} artists={} bookers={}", concertId, notice.getId(),
                notice.getKind(), artistIds.size(), bookers.size());
        return NoticeView.of(notice);
    }

    /**
     * 알림 없이 공지만 저장합니다 - 회차 취소, 연기 (알림은 환불이 끝난 뒤 announceCancelledSessions)
     *
     * @param concertId 공연 ID
     * @param kind 공지 종류 (취소 CANCEL, 연기 SCHEDULE)
     * @param title 공지 제목
     * @param body 공지 내용
     */
    @Transactional
    public ConcertNoticeEntity saveWithoutAlert(long concertId, ConcertNoticeEntity.Kind kind, String title, String body) {
        return notices.save(new ConcertNoticeEntity(concertId, kind, title, body, OffsetDateTime.now(clock)));
    }

    /**
     * 회차 취소 알림 - 환불이 모두 끝난(닫히지 않은 예매가 없는) 취소 회차마다 한 번 concert.notice_posted 를 냅니다.
     * 대상 = 이 회차에서 환불받은 회원 + 라인업 팔로워. 공지를 지웠으면 알림 없이 끝냅니다. 정리 작업(30초)이 부릅니다
     */
    public void announceCancelledSessions() {
        for (ConcertSessionEntity s : sessionRepository.findByCancelNoticeIdIsNotNull()) {
            if (bookingRepository.countOpenBySession(s.getId()) > 0) continue;   // 환불 중 - 다음 주기에
            long noticeId = s.getCancelNoticeId();
            tx.executeWithoutResult(t -> {
                if (sessionRepository.clearCancelNotice(s.getId(), noticeId) == 0) return;   // 다른 Pod 가 먼저 보냄
                notices.findByIdAndConcertId(noticeId, s.getConcertId()).ifPresentOrElse(notice -> {
                    ConcertEntity c = concert(s.getConcertId());
                    List<Long> artistIds = lineupReader.of(c.getId()).stream().map(ArtistRef::id).toList();
                    List<Long> bookers = bookingRepository.findCancelledUserIdsBySession(s.getId());
                    events.noticePosted(c, venueRepository.findById(c.getVenueId()).orElseThrow(), notice, artistIds, bookers, s.getStartsAt());
                    log.info("concert_session_cancel_announced concertId={} sessionId={} noticeId={} bookers={}", c.getId(), s.getId(),
                            noticeId, bookers.size());
                }, () -> log.warn("concert_session_cancel_notice_missing sessionId={} noticeId={}", s.getId(), noticeId));
            });
        }
    }

    /**
     * ConcertNotice 정보를 수정합니다.
     *
     * @param concertId 공연 ID
     * @param noticeId 공연 공지 ID
     * @param r 수정할 공연 공지
     */
    @Transactional
    public NoticeView update(long concertId, long noticeId, NoticeUpdateRequest r) {
        ConcertNoticeEntity notice = notice(concertId, noticeId);
        notice.edit(r.kind(), r.title() == null ? null : blank(r.title()), r.body() == null ? null : blank(r.body()),
                OffsetDateTime.now(clock));
        return NoticeView.of(notices.save(notice));
    }

    /**
     * ConcertNotice 정보를 삭제합니다.
     *
     * @param concertId 공연 ID
     * @param noticeId 공연 공지 ID
     */
    @Transactional
    public void delete(long concertId, long noticeId) {
        notices.delete(notice(concertId, noticeId));
        log.info("concert_notice_deleted concertId={} noticeId={}", concertId, noticeId);
    }

    private ConcertEntity concert(long id) {
        return concertRepository.findById(id).orElseThrow(() -> new GeneralException(CommonErrorCode.NOT_FOUND));
    }

    private ConcertNoticeEntity notice(long concertId, long noticeId) {
        return notices.findByIdAndConcertId(noticeId, concertId).orElseThrow(() -> new GeneralException(CommonErrorCode.NOT_FOUND));
    }

    private static String blank(String s) {
        String stripped = s.strip();
        if (stripped.isEmpty()) throw new GeneralException(CommonErrorCode.INVALID_REQUEST, "제목 · 내용은 비울 수 없습니다");
        return stripped;
    }
}
