package com.indie.concert.domain.booking.scheduler;

import com.indie.concert.domain.booking.service.BookingService;
import com.indie.concert.domain.concert.service.ConcertNoticeService;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 승인 결과 미확인 예매, 선점 만료, 미완료 탈퇴 정리와 회차 취소 환불을 주기적으로 재처리합니다.
 * 회차 취소는 환불이 모두 끝난 회차만 알림을 보냅니다 (환불 -> 알림 순서).
 * 결제 취소의 멱등성과 조건부 상태 변경으로 여러 replica의 중복 실행을 처리합니다.
 */
@Component
public class BookingExpiryJob {

    private static final int BATCH = 50;
    /** 회차 취소는 한 번에 많은 예매가 닫혀야 해서 크게 (주기마다 최대 이만큼 환불) */
    private static final int CANCEL_BATCH = 200;

    private final BookingService bookingService;
    private final ConcertNoticeService noticeService;

    public BookingExpiryJob(BookingService bookingService, ConcertNoticeService noticeService) {
        this.bookingService = bookingService;
        this.noticeService = noticeService;
    }

    @Scheduled(fixedDelayString = "${app.booking.expiry-interval-ms}")
    public void expire() {
        bookingService.expirePending(BATCH);
        bookingService.retryWithdrawn(BATCH);
        bookingService.retryCancelledSessions(CANCEL_BATCH);
        noticeService.announceCancelledSessions();
    }
}
