package com.indie.concert.domain.booking.service;

import com.indie.concert.domain.booking.client.PaymentClient;
import com.indie.concert.domain.booking.dto.event.BookingEvents;
import com.indie.concert.domain.booking.dto.response.BookingCreated;
import com.indie.concert.domain.booking.dto.response.BookingDetail;
import com.indie.concert.domain.booking.dto.response.BookingPaid;
import com.indie.concert.domain.booking.entity.BookingEntity;
import com.indie.concert.domain.booking.entity.BookingSeatEntity;
import com.indie.concert.domain.booking.repository.BookingRepository;
import com.indie.concert.domain.booking.repository.BookingSeatRepository;
import com.indie.concert.domain.concert.entity.ConcertEntity;
import com.indie.concert.domain.concert.entity.VenueEntity;
import com.indie.concert.domain.concert.entity.ConcertSessionEntity;
import com.indie.concert.domain.concert.repository.ConcertRepository;
import com.indie.concert.domain.concert.repository.ConcertSessionRepository;
import com.indie.concert.domain.concert.repository.VenueRepository;
import com.indie.concert.domain.concert.service.LineupReader;
import com.indie.concert.domain.queue.service.QueueService;
import com.indie.concert.domain.seat.entity.ConcertSeatEntity;
import com.indie.concert.domain.seat.repository.ConcertSeatRepository;
import com.indie.concert.global.common.exception.GeneralException;
import com.indie.concert.global.config.ConcertProperties;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Saga 보상 순서 - 좌석을 푸는 모든 경로는 Payment 를 먼저 끝냅니다.
 * 좌석 선점 (77A) - 결제 승인은 내 선점을 PAYING 으로 바꾼 뒤에만. 동시성, DB 시계는 SeatHoldFlowTest (실제 PostgreSQL)
 */
class BookingServiceTest {

    private static final Instant NOW = Instant.parse("2026-11-01T10:00:00Z");
    private static final OffsetDateTime NOW_AT = OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC);

    private final BookingRepository bookings = mock(BookingRepository.class);
    private final BookingSeatRepository bookingSeats = mock(BookingSeatRepository.class);
    private final ConcertSeatRepository seats = mock(ConcertSeatRepository.class);
    private final ConcertRepository concerts = mock(ConcertRepository.class);
    private final ConcertSessionRepository sessions = mock(ConcertSessionRepository.class);
    private final VenueRepository venues = mock(VenueRepository.class);
    private final PaymentClient payment = mock(PaymentClient.class);
    private final QueueService queue = mock(QueueService.class);
    private final BookingEvents events = mock(BookingEvents.class);
    /** 트랜잭션마다 새 상태 - 롤백 요청(setRollbackOnly)은 commit 에 넘어온 상태로 확인합니다 */
    private final PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
    private static final ConcertProperties PROPS = new ConcertProperties(null, null, null, "Asia/Seoul",
            new ConcertProperties.Booking(7, 179, 60, 24, 30000), null, null, null, null, null, new ConcertProperties.Entry(30, 60, 30));
    private final BookingService service = new BookingService(bookings, bookingSeats, seats, concerts, sessions,
            venues, mock(LineupReader.class), queue, payment, events, new EntryWindow(PROPS), new TransactionTemplate(txManager),
            PROPS, Clock.fixed(NOW, ZoneOffset.UTC));

    /** 예매, 좌석은 모두 회차 10 - 기본은 사흘 뒤 시작 (판매 중, 취소 가능) */
    private static final long SESSION = 10L;

    {
        when(seats.nowMillis()).thenReturn(NOW.toEpochMilli());   // DB 시계
        when(txManager.getTransaction(any())).thenAnswer(inv -> new SimpleTransactionStatus());
        when(venues.findById(any())).thenReturn(Optional.of(mock(VenueEntity.class)));
        sessionAt(NOW_AT.plusDays(3));
    }

    /** 선점 마감이 지난 예매 - 결제부터 무효화하고 좌석을 풉니다 */
    @Test
    void expiryCancelsPaymentBeforeReleasingSeat() {
        when(bookings.findExpiredHolds(50)).thenReturn(List.of(5L));
        when(payment.cancel(5L, "EXPIRED", false)).thenReturn("CANCELLED");
        when(bookings.expire(5L)).thenReturn(1);

        service.expirePending(50);

        InOrder order = inOrder(payment, bookings, seats);
        order.verify(payment).cancel(5L, "EXPIRED", false);
        order.verify(bookings).expire(5L);
        order.verify(seats).releaseBooking(5L);
    }

    /** 정리 직전에 결제가 승인됐다면 확정합니다 (SOLD) - 좌석을 풀지 않음 */
    @Test
    void expiryConfirmsBookingPaidInTheMeantime() {
        when(bookings.findExpiredHolds(50)).thenReturn(List.of(5L));
        when(payment.cancel(5L, "EXPIRED", false)).thenReturn("APPROVED");

        service.expirePending(50);

        verify(bookings).confirm(5L);
        verify(bookings, never()).expire(anyLong());
        verify(seats, never()).releaseBooking(anyLong());
    }

    @Test
    void expiryPausesWhilePaymentIsDown() {
        when(bookings.findExpiredHolds(50)).thenReturn(List.of(5L, 6L));
        when(payment.cancel(anyLong(), anyString(), anyBoolean())).thenThrow(new PaymentClient.Unavailable("cancel", new RuntimeException("down")));

        service.expirePending(50);

        verify(payment, times(1)).cancel(anyLong(), anyString(), anyBoolean());
        verify(seats, never()).releaseBooking(anyLong());
    }

    /** 81A - 응답 없는 PAYING 은 1분 뒤 건마다 정리. 한 건이 토스 처리 중(503)이어도 다음 건은 진행 */
    @Test
    void stalePayingIsSettledOneByOne() {
        when(bookings.findStalePaying(60, 50)).thenReturn(List.of(5L, 6L));
        when(payment.cancel(5L, "EXPIRED", false)).thenThrow(new PaymentClient.Unavailable("cancel", new RuntimeException("processing")));
        when(payment.cancel(6L, "EXPIRED", false)).thenReturn("CANCELLED");
        when(bookings.expire(6L)).thenReturn(1);

        service.expirePending(50);

        verify(seats, never()).releaseBooking(5L);
        verify(seats).releaseBooking(6L);
    }

    @Test
    void confirmedBookingIsNotCancellableWithin24Hours() {
        BookingEntity booking = mock(BookingEntity.class);
        when(booking.getStatus()).thenReturn(BookingEntity.Status.CONFIRMED);
        when(booking.getConcertId()).thenReturn(1L);
        when(booking.getSessionId()).thenReturn(SESSION);
        sessionAt(NOW_AT.plusHours(23));
        when(bookings.findByIdAndUserId(9L, 3L)).thenReturn(Optional.of(booking));

        assertThatThrownBy(() -> service.cancel(3L, 9L))
                .isInstanceOf(GeneralException.class)
                .extracting(e -> ((GeneralException) e).getErrorCode().getCode()).isEqualTo("BOOKING_NOT_CANCELLABLE");
        verify(payment, never()).cancel(anyLong(), anyString(), anyBoolean());
    }

    /** 관리자 취소 대행 - 회원 본인 취소와 같은 규칙 (공연 24시간 전 마감), 통과하면 사유만 ADMIN_CANCEL */
    @Test
    void adminCancelFollowsSameRules() {
        BookingEntity late = mock(BookingEntity.class);
        when(late.getStatus()).thenReturn(BookingEntity.Status.CONFIRMED);
        when(late.getConcertId()).thenReturn(1L);
        when(late.getSessionId()).thenReturn(SESSION);
        sessionAt(NOW_AT.plusHours(23));
        when(bookings.findById(9L)).thenReturn(Optional.of(late));

        assertThatThrownBy(() -> service.cancelByAdmin(9L))
                .isInstanceOf(GeneralException.class)
                .extracting(e -> ((GeneralException) e).getErrorCode().getCode()).isEqualTo("BOOKING_NOT_CANCELLABLE");
        verify(payment, never()).cancel(anyLong(), anyString(), anyBoolean());

        payable(8L, 77L, NOW_AT.plusMinutes(9));                                 // 결제 전 예매 (회원 3)
        ConcertEntity concert = concert();
        VenueEntity venue = mock(VenueEntity.class);
        when(concerts.findById(anyLong())).thenReturn(Optional.of(concert));
        when(venues.findById(anyLong())).thenReturn(Optional.of(venue));
        service.cancelByAdmin(8L);
        verify(payment).cancel(8L, "ADMIN_CANCEL", true);
        assertThatThrownBy(() -> service.cancelByAdmin(404L)).isInstanceOf(GeneralException.class);
    }

    /** 입장한 예매는 환불 없음 - 취소 마감을 줄이는 설정 변경에도 */
    @Test
    void checkedInBookingIsNotCancellable() {
        BookingEntity booking = mock(BookingEntity.class);
        when(booking.getStatus()).thenReturn(BookingEntity.Status.CONFIRMED);
        when(booking.getCheckedInAt()).thenReturn(NOW_AT.minusMinutes(5));
        when(booking.getSessionId()).thenReturn(SESSION);
        sessionAt(NOW_AT.plusDays(3));                                  // 취소하지 않은 회차
        when(bookings.findByIdAndUserId(9L, 3L)).thenReturn(Optional.of(booking));

        assertThatThrownBy(() -> service.cancel(3L, 9L))
                .isInstanceOf(GeneralException.class)
                .extracting(e -> ((GeneralException) e).getErrorCode().getCode()).isEqualTo("BOOKING_NOT_CANCELLABLE");
        verify(payment, never()).cancel(anyLong(), anyString(), anyBoolean());
    }

    /** 결제 준비 실패 - 돈이 나갈 수 없으니 방금 잡은 선점을 풀고 503 */
    @Test
    void prepareFailureReleasesHold() {
        selectable(77L);
        newHold(9L);
        when(payment.prepare(9L, 3L, 55000)).thenThrow(new PaymentClient.Unavailable("prepare", new RuntimeException("down")));
        when(bookings.cancel(9L)).thenReturn(1);

        assertThatThrownBy(() -> service.create(1L, 3L, "token", List.of(77L)))
                .isInstanceOf(GeneralException.class)
                .extracting(e -> ((GeneralException) e).getErrorCode().getStatus().value()).isEqualTo(503);
        InOrder order = inOrder(bookings, seats);
        order.verify(bookings).cancel(9L);
        order.verify(seats).releaseBooking(9L);
    }

    /** 남이 선점한 좌석 - 바로 409 SEAT_TAKEN (결제창까지 가지 않음) */
    @Test
    void takenSeatIsRejectedAtOnce() {
        selectable(77L);
        when(bookings.findActive(1L, 3L)).thenReturn(List.of());
        BookingEntity saved = pending(9L, NOW_AT.plusMinutes(9));
        when(bookings.save(any())).thenReturn(saved);
        when(seats.hold(77L, SESSION, 9L, 3L)).thenReturn(0);

        assertThatThrownBy(() -> service.create(1L, 3L, "token", List.of(77L)))
                .isInstanceOf(GeneralException.class)
                .extracting(e -> ((GeneralException) e).getErrorCode().getCode()).isEqualTo("SEAT_TAKEN");
        verify(payment, never()).prepare(anyLong(), anyLong(), anyInt());
    }

    /** 내 선점이 다른 좌석에 살아 있으면 409 HOLD_EXISTS + 내 bookingId - 이전 선택을 자동으로 버리지 않음 */
    @Test
    void otherSeatWhileHoldingIsHoldExists() {
        selectable(77L);
        BookingEntity mine = pending(8L, NOW_AT.plusMinutes(5));
        when(bookings.findActive(1L, 3L)).thenReturn(List.of(mine));
        when(bookingSeats.findByBookingId(8L)).thenReturn(List.of(new BookingSeatEntity(8L, 76L)));

        assertThatThrownBy(() -> service.create(1L, 3L, "token", List.of(77L)))
                .isInstanceOfSatisfying(GeneralException.class, e -> {
                    assertThat(e.getErrorCode().getCode()).isEqualTo("HOLD_EXISTS");
                    assertThat(e.getData()).containsEntry("bookingId", 8L);
                });
        verify(payment, never()).cancel(anyLong(), anyString(), anyBoolean());
        verify(bookings, never()).save(any());
    }

    /** 선점 -> PAYING -> 승인 -> 확정 순서. 승인은 PAYING 으로 바꾼 뒤에만, 잠금은 booking -> seat (확정, 반환과 같은 순서 - ) */
    @Test
    void payMovesSeatToPayingBeforeApproving() {
        payable(9L, 77L, NOW_AT.plusMinutes(5));
        when(seats.startPaying(9L, 3L)).thenReturn(1);
        when(payment.confirm(9L, 3L, "pk-9", 55000, null)).thenReturn(new PaymentClient.Confirmed("APPROVED", null));
        when(bookings.confirm(9L)).thenReturn(1);
        when(seats.sell(9L)).thenReturn(1);
        ConcertEntity concert = concert();
        when(concerts.findById(1L)).thenReturn(Optional.of(concert));

        BookingPaid paid = service.pay(3L, 9L, "pk-9", 55000, null);

        assertThat(paid.status()).isEqualTo("CONFIRMED");
        InOrder order = inOrder(seats, bookings, payment);
        order.verify(bookings).markPaying(9L);
        order.verify(seats).startPaying(9L, 3L);
        order.verify(payment).confirm(9L, 3L, "pk-9", 55000, null);
        order.verify(bookings).confirm(9L);
        order.verify(seats).sell(9L);
    }

    /** 선점 마감 뒤, 남이 가져간 뒤 - 410 HOLD_EXPIRED, 토스(Payment 승인)는 부르지 않음 */
    @Test
    void expiredHoldCannotPay() {
        payable(9L, 77L, NOW_AT.minusSeconds(1));
        when(seats.startPaying(9L, 3L)).thenReturn(0);

        assertThatThrownBy(() -> service.pay(3L, 9L, "pk-9", 55000, null))
                .isInstanceOfSatisfying(GeneralException.class, e -> {
                    assertThat(e.getErrorCode().getCode()).isEqualTo("HOLD_EXPIRED");
                    assertThat(e.getErrorCode().getStatus()).isEqualTo(HttpStatus.GONE);
                });
        verify(payment, never()).confirm(anyLong(), anyLong(), anyString(), anyInt(), any());
        verify(txManager).commit(argThat(TransactionStatus::isRollbackOnly));   // 먼저 찍은 paying_at 도 되돌림
    }

    /** - 연타한 두 요청이 결제 중이 되기 전의 예매를 같이 읽었어도, 뒤 요청은 다시 읽어 409 SEAT_LOCKED (410 이 아님) */
    @Test
    void doublePayDecidesFromFreshRead() {
        payable(9L, 77L, NOW_AT.plusMinutes(5));                         // 처음 읽은 예매 - 아직 결제 중 아님
        BookingEntity after = pending(9L, NOW_AT.plusMinutes(5));
        when(after.getPayingAt()).thenReturn(NOW_AT);                   // 앞 요청이 커밋한 뒤
        when(bookings.findById(9L)).thenReturn(Optional.of(after));
        when(seats.startPaying(9L, 3L)).thenReturn(0);

        assertThatThrownBy(() -> service.pay(3L, 9L, "pk-9", 55000, null))
                .extracting(e -> ((GeneralException) e).getErrorCode().getCode()).isEqualTo("SEAT_LOCKED");
        verify(payment, never()).confirm(anyLong(), anyLong(), anyString(), anyInt(), any());
    }

    /** 같은 예매의 결제 승인 연타 - 이미 PAYING 이면 409 SEAT_LOCKED */
    @Test
    void payingTwiceIsSeatLocked() {
        BookingEntity b = payable(9L, 77L, NOW_AT.plusMinutes(5));
        when(b.getPayingAt()).thenReturn(NOW_AT.minusSeconds(2));
        when(seats.startPaying(9L, 3L)).thenReturn(0);

        assertThatThrownBy(() -> service.pay(3L, 9L, "pk-9", 55000, null))
                .extracting(e -> ((GeneralException) e).getErrorCode().getCode()).isEqualTo("SEAT_LOCKED");
        verify(payment, never()).confirm(anyLong(), anyLong(), anyString(), anyInt(), any());
    }

    /** 80B - 거절(한도초과 등)이면 선점 유지, PAYING -> HELD, 새 결제(새 pgOrderId)로 다시 */
    @Test
    void declinedPaymentKeepsHoldWithNewOrder() {
        payable(9L, 77L, NOW_AT.plusMinutes(3));
        when(seats.startPaying(9L, 3L)).thenReturn(1);
        when(payment.confirm(9L, 3L, "pk-9", 55000, "REJECT_CARD_PAYMENT"))
                .thenReturn(new PaymentClient.Confirmed("DECLINED", "REJECT_CARD_PAYMENT"));
        when(payment.prepare(9L, 3L, 55000)).thenReturn(new PaymentClient.Prepared("TICKET-9b", "PENDING", null));

        BookingPaid paid = service.pay(3L, 9L, "pk-9", 55000, "REJECT_CARD_PAYMENT");

        assertThat(paid.status()).isEqualTo("PENDING");
        assertThat(paid.reason()).isEqualTo("REJECT_CARD_PAYMENT");
        assertThat(paid.pgOrderId()).isEqualTo("TICKET-9b");
        InOrder order = inOrder(seats, bookings, payment);
        order.verify(bookings).clearPaying(9L);
        order.verify(seats).stopPaying(9L);
        order.verify(bookings).attachPgOrderId(9L, null);
        order.verify(payment).prepare(9L, 3L, 55000);
        order.verify(bookings).attachPgOrderId(9L, "TICKET-9b");
        verify(seats, never()).releaseBooking(anyLong());
        verify(bookings, never()).cancel(anyLong());
    }

    /** 거절됐는데 선점 마감도 지났으면 바로 반환 (거절된 결제라 돈이 나갈 수 없음) */
    @Test
    void declinedAfterDeadlineExpiresHold() {
        payable(9L, 77L, NOW_AT.minusSeconds(1));
        when(seats.startPaying(9L, 3L)).thenReturn(1);
        when(payment.confirm(9L, 3L, "pk-9", 55000, null)).thenReturn(new PaymentClient.Confirmed("DECLINED", "REJECT_CARD_PAYMENT"));
        when(bookings.expire(9L)).thenReturn(1);

        assertThat(service.pay(3L, 9L, "pk-9", 55000, null).status()).isEqualTo("EXPIRED");
        verify(seats).releaseBooking(9L);
        verify(payment, never()).prepare(anyLong(), anyLong(), anyInt());
    }

    /** Payment 가 승인 전에 거부 (금액 위조 등) - PAYING -> HELD 로 되돌리고 코드는 그대로 전달 */
    @Test
    void rejectedPaymentGoesBackToHeld() {
        payable(9L, 77L, NOW_AT.plusMinutes(5));
        when(seats.startPaying(9L, 3L)).thenReturn(1);
        when(payment.confirm(9L, 3L, "pk-9", 1000, null))
                .thenThrow(new PaymentClient.Rejected(HttpStatus.BAD_REQUEST, "AMOUNT_MISMATCH", "결제 금액이 일치하지 않습니다"));

        assertThatThrownBy(() -> service.pay(3L, 9L, "pk-9", 1000, null))
                .extracting(e -> ((GeneralException) e).getErrorCode().getCode()).isEqualTo("AMOUNT_MISMATCH");
        verify(seats).stopPaying(9L);
        verify(bookings, never()).cancel(anyLong());
    }

    /** 승인 응답 없음 - PAYING 그대로 두고 503 PAYMENT_PENDING (정리가 1분 뒤 결과를 물음) */
    @Test
    void unknownPaymentKeepsPaying() {
        payable(9L, 77L, NOW_AT.plusMinutes(5));
        when(seats.startPaying(9L, 3L)).thenReturn(1);
        when(payment.confirm(9L, 3L, "pk-9", 55000, null)).thenThrow(new PaymentClient.Unavailable("confirm", new RuntimeException("timeout")));

        assertThatThrownBy(() -> service.pay(3L, 9L, "pk-9", 55000, null))
                .isInstanceOfSatisfying(GeneralException.class, e -> {
                    assertThat(e.getErrorCode().getCode()).isEqualTo("PAYMENT_PENDING");
                    assertThat(e.getErrorCode().getStatus().value()).isEqualTo(503);
                });
        verify(seats, never()).stopPaying(anyLong());
        verify(seats, never()).releaseBooking(anyLong());
    }

    /** 응답의 expiresIn(남은 초, DB 시계)으로 프론트가 타이머를 돌립니다 - 대기열을 끈 공연은 화면 7분, 서버 599초 */
    @Test
    void newHoldReturnsTimerInSeconds() {
        selectable(77L);
        newHold(9L);
        when(payment.prepare(9L, 3L, 55000)).thenReturn(new PaymentClient.Prepared("TICKET-9", "PENDING", null));

        BookingCreated created = service.create(1L, 3L, "token", List.of(77L));

        verify(bookings).startHold(9L, 599);
        assertThat(created.expiresAt()).isEqualTo(NOW_AT.plusMinutes(7));
        assertThat(created.expiresIn()).isEqualTo(420);
        assertThat(created.pgOrderId()).isEqualTo("TICKET-9");
    }

    /** 좌석을 고를 때 입장 토큰에 남은 시간을 이어받습니다 - 시계가 다시 시작되지 않음 */
    @Test
    void holdContinuesEntryTokenClock() {
        when(queue.requireEntry(any(), anyLong(), any())).thenReturn(OptionalLong.of(300));
        selectable(77L);
        newHold(9L);
        when(payment.prepare(9L, 3L, 55000)).thenReturn(new PaymentClient.Prepared("TICKET-9", "PENDING", null));

        service.create(1L, 3L, "token", List.of(77L));

        verify(bookings).startHold(9L, 479);
    }

    /** 토큰이 화면 시간보다 길어도 (배포 전에 받은 10분 토큰) 서버 마감은 토스 10분을 넘지 않음 */
    @Test
    void holdNeverExceedsScreenTime() {
        when(queue.requireEntry(any(), anyLong(), any())).thenReturn(OptionalLong.of(600));
        selectable(77L);
        newHold(9L);
        when(payment.prepare(9L, 3L, 55000)).thenReturn(new PaymentClient.Prepared("TICKET-9", "PENDING", null));

        service.create(1L, 3L, "token", List.of(77L));

        verify(bookings).startHold(9L, 599);
    }

    /** 같은 좌석을 다시 골라도 타이머는 그대로 - 새로고침, 더블클릭으로 늘릴 수 없음 */
    @Test
    void sameSeatKeepsTimer() {
        selectable(77L);
        BookingEntity running = pending(8L, NOW_AT.plusSeconds(479));   // 서버 마감까지 479초 = 화면 5분
        when(running.getPgOrderId()).thenReturn("TICKET-8");
        when(bookings.findActive(1L, 3L)).thenReturn(List.of(running));
        when(bookingSeats.findByBookingId(8L)).thenReturn(List.of(new BookingSeatEntity(8L, 77L)));

        BookingCreated again = service.create(1L, 3L, "token", List.of(77L));

        assertThat(again.bookingId()).isEqualTo(8L);
        assertThat(again.expiresIn()).isEqualTo(300);
        verify(bookings, never()).save(any());
        verify(payment, never()).prepare(anyLong(), anyLong(), anyInt());
    }

    /** 내 선점이 마감됐는데 정리 전 - 정리를 기다리지 않고 먼저 정리(결제 무효화 -> EXPIRED)한 뒤 새로 선점 */
    @Test
    void expiredOwnHoldIsClearedBeforeNewHold() {
        selectable(77L);
        BookingEntity ended = pending(8L, NOW_AT.minusSeconds(10));
        when(bookings.findActive(1L, 3L)).thenReturn(List.of(ended));
        when(payment.cancel(8L, "EXPIRED", false)).thenReturn("CANCELLED");
        when(bookings.expire(8L)).thenReturn(1);
        newHold(9L);
        when(payment.prepare(9L, 3L, 55000)).thenReturn(new PaymentClient.Prepared("TICKET-9", "PENDING", null));

        assertThat(service.create(1L, 3L, "token", List.of(77L)).bookingId()).isEqualTo(9L);

        InOrder order = inOrder(payment, bookings, seats);
        order.verify(payment).cancel(8L, "EXPIRED", false);
        order.verify(bookings).expire(8L);
        order.verify(seats).releaseBooking(8L);
        order.verify(bookings).save(any());
    }

    /** 정리된 선점은 HOLD_EXPIRED, 취소된 예매는 BOOKING_CANCELLED */
    @Test
    void closedBookingsCannotPayWithOwnCodes() {
        BookingEntity expired = pending(9L, NOW_AT);
        when(expired.getStatus()).thenReturn(BookingEntity.Status.EXPIRED);
        BookingEntity cancelled = pending(10L, NOW_AT);
        when(cancelled.getStatus()).thenReturn(BookingEntity.Status.CANCELLED);
        when(bookings.findByIdAndUserId(9L, 3L)).thenReturn(Optional.of(expired));
        when(bookings.findByIdAndUserId(10L, 3L)).thenReturn(Optional.of(cancelled));

        assertThatThrownBy(() -> service.pay(3L, 9L, "pk-9", 55000, null))
                .extracting(e -> ((GeneralException) e).getErrorCode().getCode()).isEqualTo("HOLD_EXPIRED");
        assertThatThrownBy(() -> service.pay(3L, 10L, "pk-10", 55000, null))
                .extracting(e -> ((GeneralException) e).getErrorCode().getCode()).isEqualTo("BOOKING_CANCELLED");
        verify(seats, never()).startPaying(anyLong(), anyLong());
    }

    // ── 1인 N매

    /** 여러 좌석은 id 순서로 잡고 금액은 좌석 가격의 합 - 요청 순서와 무관 */
    @Test
    void multipleSeatsAreHeldInIdOrderAndSummed() {
        selectable(78L, 77L);
        newHold(9L);
        when(seats.hold(78L, SESSION, 9L, 3L)).thenReturn(1);
        when(payment.prepare(anyLong(), anyLong(), anyInt())).thenReturn(new PaymentClient.Prepared("TICKET-9", "PENDING", null));

        assertThat(service.create(1L, 3L, "token", List.of(78L, 77L)).pgOrderId()).isEqualTo("TICKET-9");

        verify(bookings).save(argThat(b -> b.getTotalPrice() == 110000));
        InOrder order = inOrder(seats);
        order.verify(seats).hold(77L, SESSION, 9L, 3L);
        order.verify(seats).hold(78L, SESSION, 9L, 3L);
        verify(bookingSeats, times(2)).save(any());
    }

    /** 하나라도 남이 잡았으면 전부 안 잡힘 - 롤백, 409 SEAT_TAKEN (어느 좌석인지 result.seatId) */
    @Test
    void oneTakenSeatRollsBackAll() {
        selectable(77L, 78L);
        newHold(9L);
        when(seats.hold(78L, SESSION, 9L, 3L)).thenReturn(0);

        assertThatThrownBy(() -> service.create(1L, 3L, "token", List.of(77L, 78L)))
                .isInstanceOfSatisfying(GeneralException.class, e -> {
                    assertThat(e.getErrorCode().getCode()).isEqualTo("SEAT_TAKEN");
                    assertThat(e.getData()).containsEntry("seatId", 78L);
                });
        verify(txManager).rollback(any());
        verify(payment, never()).prepare(anyLong(), anyLong(), anyInt());
    }

    /** 공연의 1인 매수를 넘으면 409 - 예매를 만들지 않음 */
    @Test
    void moreSeatsThanLimitIsRejected() {
        selectable(1L, 2L, 3L, 4L, 5L);

        assertThatThrownBy(() -> service.create(1L, 3L, "token", List.of(1L, 2L, 3L, 4L, 5L)))
                .extracting(e -> ((GeneralException) e).getErrorCode().getCode()).isEqualTo("SEAT_LIMIT_EXCEEDED");
        verify(bookings, never()).save(any());
    }

    /** 다른 공연 좌석이 섞이면 404 */
    @Test
    void seatOfAnotherConcertIsNotFound() {
        selectable(77L);

        assertThatThrownBy(() -> service.create(1L, 3L, "token", List.of(77L, 99L)))
                .extracting(e -> ((GeneralException) e).getErrorCode().getCode()).isEqualTo("SEAT_NOT_FOUND");
    }

    // ── 취소 알림, 탈퇴

    /** 확정 예매 취소(환불)만 booking.cancelled - 예매 행을 잠그고 본 상태로 정합니다 */
    @Test
    void cancellingConfirmedBookingPublishesCancelled() {
        BookingEntity booking = pending(9L, null);
        when(booking.getStatus()).thenReturn(BookingEntity.Status.CONFIRMED);
        when(booking.getConcertId()).thenReturn(1L);
        ConcertEntity concert = concert();
        when(bookings.findByIdAndUserId(9L, 3L)).thenReturn(Optional.of(booking));
        when(bookings.findById(9L)).thenReturn(Optional.of(booking));
        when(concerts.findById(1L)).thenReturn(Optional.of(concert));
        when(payment.cancel(9L, "USER_CANCEL", true)).thenReturn("CANCELLED");
        when(bookings.lockStatus(9L)).thenReturn("CONFIRMED");
        when(bookings.cancel(9L)).thenReturn(1);
        when(seats.releaseBooking(9L)).thenReturn(2);

        service.cancel(3L, 9L);

        InOrder order = inOrder(payment, bookings, seats, events);
        order.verify(payment).cancel(9L, "USER_CANCEL", true);
        order.verify(bookings).lockStatus(9L);
        order.verify(bookings).cancel(9L);
        order.verify(seats).releaseBooking(9L);
        order.verify(events).bookingCancelled(any(), any(), any(), any(), anyInt(), any());
    }

    /** 결제 전 선택 취소는 알림 없음 */
    @Test
    void cancellingPendingBookingPublishesNothing() {
        BookingEntity booking = pending(9L, NOW_AT.plusMinutes(5));
        when(booking.getConcertId()).thenReturn(1L);
        when(bookings.findByIdAndUserId(9L, 3L)).thenReturn(Optional.of(booking));
        when(bookings.findById(9L)).thenReturn(Optional.of(booking));
        ConcertEntity concert = concert();
        when(concerts.findById(1L)).thenReturn(Optional.of(concert));
        when(payment.cancel(9L, "USER_CANCEL", true)).thenReturn("CANCELLED");
        when(bookings.lockStatus(9L)).thenReturn("PENDING");
        when(bookings.cancel(9L)).thenReturn(1);

        service.cancel(3L, 9L);

        verify(seats).releaseBooking(9L);
        verify(events, never()).bookingCancelled(any(), any(), any(), any(), anyInt(), any());
    }

    // ── 탈퇴 (TOS v3)

    /** 결제 전 예매 - 표시를 먼저 커밋하고, 만료 정리와 같은 순서 (Payment 먼저 -> EXPIRED, 좌석 반환) */
    @Test
    void withdrawnUserPendingHoldsAreReleased() {
        BookingEntity hold = pending(5L, NOW_AT.plusMinutes(5));
        when(bookings.findWithdrawnIds(3L)).thenReturn(List.of(5L));
        when(bookings.findById(5L)).thenReturn(Optional.of(hold));
        when(payment.cancel(5L, "USER_WITHDRAWN", false)).thenReturn("CANCELLED");
        when(bookings.expire(5L)).thenReturn(1);
        when(hold.getStatus()).thenReturn(BookingEntity.Status.PENDING, BookingEntity.Status.EXPIRED);

        service.releaseWithdrawn(3L);

        InOrder order = inOrder(bookings, payment, seats);
        order.verify(bookings).markWithdrawn(3L, NOW_AT);
        order.verify(payment).cancel(5L, "USER_WITHDRAWN", false);
        order.verify(bookings).expire(5L);
        order.verify(seats).releaseBooking(5L);
        verify(payment, never()).cancel(5L, "USER_WITHDRAWN", true);
    }

    /** 확정, 탈퇴가 회차 24시간 전보다 앞 - 회원 취소와 같은 순서로 환불 (Payment 환불 -> CANCELLED, 좌석 반환, booking.cancelled) */
    @Test
    void withdrawnConfirmedBookingIsRefundedBefore24Hours() {
        BookingEntity paid = confirmed(6L, NOW_AT);
        sessionAt(NOW_AT.plusHours(24).plusSeconds(1));
        when(bookings.findWithdrawnIds(3L)).thenReturn(List.of(6L));
        when(bookings.lockStatus(6L)).thenReturn("CONFIRMED");
        when(bookings.cancel(6L)).thenReturn(1);
        ConcertEntity concert = concert();
        when(concerts.findById(anyLong())).thenReturn(Optional.of(concert));

        service.releaseWithdrawn(3L);

        InOrder order = inOrder(payment, bookings, seats, events);
        order.verify(payment).cancel(6L, "USER_WITHDRAWN", true);
        order.verify(bookings).cancel(6L);
        order.verify(seats).releaseBooking(6L);
        order.verify(events).bookingCancelled(any(), any(), any(), any(), anyInt(), any());
        verify(bookings, never()).forfeit(anyLong());
    }

    /** 확정, 24시간 이내 - 환불 없이 EXPIRED, 좌석은 SOLD 그대로 (Payment 를 부르지 않음) */
    @Test
    void withdrawnConfirmedBookingIsForfeitedWithin24Hours() {
        confirmed(6L, NOW_AT);
        sessionAt(NOW_AT.plusHours(24));
        when(bookings.findWithdrawnIds(3L)).thenReturn(List.of(6L));
        when(bookings.forfeit(6L)).thenReturn(1);

        service.releaseWithdrawn(3L);

        verify(bookings).forfeit(6L);
        verify(payment, never()).cancel(anyLong(), anyString(), anyBoolean());
        verify(seats, never()).releaseBooking(anyLong());
        verify(events, never()).bookingCancelled(any(), any(), any(), any(), anyInt(), any());
    }

    /** 24시간 기준은 탈퇴 표시 시각 - Payment 가 하루 죽어 재시도가 늦어져도 환불 대상은 그대로 환불 */
    @Test
    void retryUsesWithdrawalTimeNotRetryTime() {
        confirmed(6L, NOW_AT.minusHours(30));   // 30시간 전 탈퇴, 그때는 회차 48시간 전
        sessionAt(NOW_AT.plusHours(18));
        when(bookings.findWithdrawnOpen(50)).thenReturn(List.of(6L));
        when(bookings.lockStatus(6L)).thenReturn("CONFIRMED");
        when(bookings.cancel(6L)).thenReturn(1);
        ConcertEntity concert = concert();
        when(concerts.findById(anyLong())).thenReturn(Optional.of(concert));

        service.retryWithdrawn(50);

        verify(payment).cancel(6L, "USER_WITHDRAWN", true);
        verify(bookings, never()).forfeit(anyLong());
    }

    /** Payment 불통 - 예외 없이 멈춤 (표시는 커밋됨, 30초 재시도가 이어서), 좌석 그대로 */
    @Test
    void withdrawnPausesWhilePaymentIsDown() {
        confirmed(6L, NOW_AT);
        when(bookings.findWithdrawnIds(3L)).thenReturn(List.of(6L, 7L));
        when(payment.cancel(anyLong(), anyString(), anyBoolean())).thenThrow(new PaymentClient.Unavailable("cancel", new RuntimeException("down")));

        service.releaseWithdrawn(3L);

        verify(bookings).markWithdrawn(3L, NOW_AT);
        verify(payment, times(1)).cancel(anyLong(), anyString(), anyBoolean());   // 다음 건은 재시도 주기에
        verify(seats, never()).releaseBooking(anyLong());
        verify(bookings, never()).cancel(anyLong());
    }

    // ── 회차 취소, 연기 (TOS v5 제9조)

    /** 확정 예매 - 24시간 마감, 입장 여부와 상관없이 전액 환불 (Payment 환불 -> CANCELLED, 좌석 반환, booking.cancelled) */
    @Test
    void cancelledSessionRefundsConfirmedBookingRegardlessOfDeadline() {
        BookingEntity paid = confirmed(6L, null);
        when(paid.getCheckedInAt()).thenReturn(NOW_AT.minusMinutes(10));
        cancelledSessionAt(NOW_AT.plusHours(1));
        when(bookings.findOpenInCancelledSessions(200)).thenReturn(List.of(6L));
        when(bookings.lockStatus(6L)).thenReturn("CONFIRMED");
        when(bookings.cancel(6L)).thenReturn(1);
        ConcertEntity concert = concert();
        when(concerts.findById(anyLong())).thenReturn(Optional.of(concert));

        service.retryCancelledSessions(200);

        InOrder order = inOrder(payment, bookings, seats, events);
        order.verify(payment).cancel(6L, "SESSION_CANCELLED", true);
        order.verify(bookings).cancel(6L);
        order.verify(seats).releaseBooking(6L);
        order.verify(events).bookingCancelled(any(), any(), any(), any(), anyInt(), any());
    }

    /** 결제 전 선점 - 만료 정리와 같은 순서 (Payment 먼저 -> EXPIRED, 좌석 반환), 환불 호출 없음 */
    @Test
    void cancelledSessionSettlesPendingHoldFirst() {
        BookingEntity hold = pending(5L, NOW_AT.plusMinutes(5));
        cancelledSessionAt(NOW_AT.plusDays(3));
        when(bookings.findOpenInCancelledSessions(200)).thenReturn(List.of(5L));
        when(bookings.findById(5L)).thenReturn(Optional.of(hold));
        when(payment.cancel(5L, "SESSION_CANCELLED", false)).thenReturn("CANCELLED");
        when(bookings.expire(5L)).thenReturn(1);
        when(hold.getStatus()).thenReturn(BookingEntity.Status.PENDING, BookingEntity.Status.EXPIRED);

        service.retryCancelledSessions(200);

        verify(bookings).expire(5L);
        verify(seats).releaseBooking(5L);
        verify(payment, never()).cancel(5L, "SESSION_CANCELLED", true);
    }

    /** Payment 불통 - 예외 없이 멈춤, 다음 주기에 이어서 */
    @Test
    void cancelledSessionRefundPausesWhilePaymentIsDown() {
        confirmed(6L, null);
        cancelledSessionAt(NOW_AT.plusDays(3));
        when(bookings.findOpenInCancelledSessions(200)).thenReturn(List.of(6L, 7L));
        when(payment.cancel(anyLong(), anyString(), anyBoolean())).thenThrow(new PaymentClient.Unavailable("cancel", new RuntimeException("down")));

        service.retryCancelledSessions(200);

        verify(payment, times(1)).cancel(anyLong(), anyString(), anyBoolean());
        verify(bookings, never()).cancel(anyLong());
        verify(seats, never()).releaseBooking(anyLong());
    }

    /** 탈퇴가 24시간 이내여도 회차가 취소됐으면 환불 (몰수하지 않음) */
    @Test
    void withdrawnBookingInCancelledSessionIsRefunded() {
        confirmed(6L, NOW_AT);
        cancelledSessionAt(NOW_AT.plusHours(2));
        when(bookings.findWithdrawnIds(3L)).thenReturn(List.of(6L));
        when(bookings.lockStatus(6L)).thenReturn("CONFIRMED");
        when(bookings.cancel(6L)).thenReturn(1);
        ConcertEntity concert = concert();
        when(concerts.findById(anyLong())).thenReturn(Optional.of(concert));

        service.releaseWithdrawn(3L);

        verify(payment).cancel(6L, "USER_WITHDRAWN", true);
        verify(bookings, never()).forfeit(anyLong());
    }

    /** 회원 본인 취소도 취소된 회차면 마감(24시간), 입장과 상관없이 전액 환불 */
    @Test
    void userCancelInCancelledSessionIgnoresDeadline() {
        BookingEntity paid = confirmed(6L, null);
        when(paid.getCheckedInAt()).thenReturn(NOW_AT.minusMinutes(10));
        when(bookings.findByIdAndUserId(6L, 3L)).thenReturn(Optional.of(paid));
        cancelledSessionAt(NOW_AT.plusHours(1));
        when(bookings.lockStatus(6L)).thenReturn("CONFIRMED");
        when(bookings.cancel(6L)).thenReturn(1);
        ConcertEntity concert = concert();
        when(concerts.findById(anyLong())).thenReturn(Optional.of(concert));

        try { service.cancel(3L, 6L); } catch (RuntimeException ignored) { }   // 응답 조립(get)은 이 테스트의 대상 아님

        verify(payment).cancel(6L, "USER_CANCEL", true);
        verify(bookings).cancel(6L);
    }

    /** 취소된 회차는 새 선점 불가 */
    @Test
    void cancelledSessionRejectsNewHold() {
        selectable(77L);
        cancelledSessionAt(NOW_AT.plusDays(3));

        assertThatThrownBy(() -> service.create(1L, 3L, "token", List.of(77L)))
                .extracting(e -> ((GeneralException) e).getErrorCode().getCode()).isEqualTo("SESSION_CANCELLED");
        verify(bookings, never()).save(any());
    }

    /** 취소된 회차의 선점은 결제 승인을 시작하지 않습니다 (토스 호출 없음) */
    @Test
    void cancelledSessionRejectsPayment() {
        payable(9L, 77L, NOW_AT.plusMinutes(5));
        cancelledSessionAt(NOW_AT.plusDays(3));

        assertThatThrownBy(() -> service.pay(3L, 9L, "pk-9", 55000, null))
                .extracting(e -> ((GeneralException) e).getErrorCode().getCode()).isEqualTo("SESSION_CANCELLED");
        verify(bookings, never()).markPaying(anyLong());
        verify(payment, never()).confirm(anyLong(), anyLong(), anyString(), anyInt(), any());
    }

    // ── 회차

    /** 예매 하나 = 회차 하나 - 다른 회차 좌석이 섞이면 400 */
    @Test
    void seatsOfDifferentSessionsAreRejected() {
        selectable(77L, 78L);
        ConcertSeatEntity other = seats.findAllById(List.of()).get(1);
        when(other.getSessionId()).thenReturn(11L);

        assertThatThrownBy(() -> service.create(1L, 3L, "token", List.of(77L, 78L)))
                .extracting(e -> ((GeneralException) e).getErrorCode().getCode()).isEqualTo("SEAT_SESSION_MISMATCH");
        verify(bookings, never()).save(any());
    }

    /** 시작한 회차는 공연 판매가 남아 있어도 선점 불가 */
    @Test
    void startedSessionIsClosed() {
        selectable(77L);
        sessionAt(NOW_AT);

        assertThatThrownBy(() -> service.create(1L, 3L, "token", List.of(77L)))
                .extracting(e -> ((GeneralException) e).getErrorCode().getCode()).isEqualTo("SESSION_CLOSED");
        verify(bookings, never()).save(any());
    }

    /** 1인 1예매는 회차마다 - 다른 회차의 확정 예매는 상관없고, 같은 회차면 409 */
    @Test
    void confirmedBookingBlocksOnlyItsOwnSession() {
        selectable(77L);
        BookingEntity otherSession = confirmed(5L, null);
        when(otherSession.getSessionId()).thenReturn(11L);
        when(bookings.findActive(1L, 3L)).thenReturn(List.of(otherSession));
        newHold(9L);
        when(payment.prepare(9L, 3L, 55000)).thenReturn(new PaymentClient.Prepared("TICKET-9", "PENDING", null));

        assertThat(service.create(1L, 3L, "token", List.of(77L)).bookingId()).isEqualTo(9L);
        verify(bookings).save(argThat(b -> b.getSessionId() == SESSION));

        BookingEntity sameSession = confirmed(4L, null);
        when(bookings.findActive(1L, 3L)).thenReturn(List.of(sameSession));
        assertThatThrownBy(() -> service.create(1L, 3L, "token", List.of(77L)))
                .isInstanceOfSatisfying(GeneralException.class, e -> {
                    assertThat(e.getErrorCode().getCode()).isEqualTo("SEAT_LIMIT_EXCEEDED");
                    assertThat(e.getData()).containsEntry("bookingId", 4L);
                });
    }

    /** 진행 중 선점은 공연에 하나 - 다른 회차에 살아 있는 선점이 있으면 같은 좌석 번호여도 409 HOLD_EXISTS */
    @Test
    void liveHoldInOtherSessionIsHoldExists() {
        selectable(77L);
        BookingEntity mine = pending(8L, NOW_AT.plusMinutes(5));
        when(mine.getSessionId()).thenReturn(11L);
        when(bookings.findActive(1L, 3L)).thenReturn(List.of(mine));
        when(bookingSeats.findByBookingId(8L)).thenReturn(List.of(new BookingSeatEntity(8L, 77L)));

        assertThatThrownBy(() -> service.create(1L, 3L, "token", List.of(77L)))
                .isInstanceOfSatisfying(GeneralException.class, e -> {
                    assertThat(e.getErrorCode().getCode()).isEqualTo("HOLD_EXISTS");
                    assertThat(e.getData()).containsEntry("bookingId", 8L);
                });
        verify(bookings, never()).save(any());
    }

    /** 확정 예매 취소 마감은 예매한 회차 기준 - 공연 첫 회차가 지나도 뒤 회차 예매는 24시간 전까지 환불 */
    @Test
    void cancelDeadlineFollowsBookedSession() {
        BookingEntity booking = confirmed(9L, null);
        sessionAt(NOW_AT.plusHours(25));
        when(bookings.findByIdAndUserId(9L, 3L)).thenReturn(Optional.of(booking));
        when(bookings.lockStatus(9L)).thenReturn("CONFIRMED");
        when(bookings.cancel(9L)).thenReturn(1);
        ConcertEntity concert = concert();
        when(concerts.findById(anyLong())).thenReturn(Optional.of(concert));

        service.cancel(3L, 9L);

        verify(payment).cancel(9L, "USER_CANCEL", true);
    }

    /** 티켓 상세 - 입장 필드 5개 (회차 기준, entryStatus 는 항상 값이 있음) */
    @Test
    void detailCarriesEntryFields() {
        BookingEntity booking = confirmed(9L, null);
        sessionAt(NOW_AT.plusMinutes(30));
        when(bookings.findByIdAndUserId(9L, 3L)).thenReturn(Optional.of(booking));
        ConcertEntity concert = concert();
        when(concerts.findById(anyLong())).thenReturn(Optional.of(concert));

        BookingDetail detail = service.get(3L, 9L);

        assertThat(detail.entryStatus()).isEqualTo("AVAILABLE");
        assertThat(detail.entryQrOpensAt()).isEqualTo(NOW_AT.minusMinutes(30));
        assertThat(detail.entryQrClosesAt()).isEqualTo(NOW_AT.plusMinutes(60));
        assertThat(detail.checkedInAt()).isNull();
        assertThat(detail.serverTime()).isEqualTo(NOW_AT);
        assertThat(detail.concert().startsAt()).isEqualTo(NOW_AT.plusMinutes(30));
    }

    private BookingEntity confirmed(long id, OffsetDateTime withdrawnAt) {
        BookingEntity b = pending(id, null);
        when(b.getStatus()).thenReturn(BookingEntity.Status.CONFIRMED);
        when(b.getConcertId()).thenReturn(1L);
        when(b.getWithdrawnAt()).thenReturn(withdrawnAt);
        when(bookings.findById(id)).thenReturn(Optional.of(b));
        return b;
    }

    private void sessionAt(OffsetDateTime startsAt) {
        when(sessions.findById(SESSION)).thenReturn(Optional.of(new ConcertSessionEntity(1L, startsAt)));
    }

    /** 취소, 연기한 회차 (공지 99) */
    private void cancelledSessionAt(OffsetDateTime startsAt) {
        ConcertSessionEntity session = new ConcertSessionEntity(1L, startsAt);
        session.cancel(NOW_AT.minusMinutes(1), 99L);
        when(sessions.findById(SESSION)).thenReturn(Optional.of(session));
    }

    private static ConcertEntity concert() {
        ConcertEntity concert = mock(ConcertEntity.class);
        when(concert.getId()).thenReturn(1L);
        return concert;
    }

    /** 1인 4매 공연, 좌석은 전부 55,000원 */
    private void selectable(long... seatIds) {
        ConcertEntity concert = concert();
        when(concert.getMaxSeatsPerUser()).thenReturn(4);
        when(concerts.findById(1L)).thenReturn(Optional.of(concert));
        List<ConcertSeatEntity> found = new ArrayList<>();
        for (long id : seatIds) {
            ConcertSeatEntity seat = mock(ConcertSeatEntity.class);
            when(seat.getId()).thenReturn(id);
            when(seat.getConcertId()).thenReturn(1L);
            when(seat.getSessionId()).thenReturn(SESSION);
            when(seat.getPrice()).thenReturn(55000);
            found.add(seat);
        }
        when(seats.findAllById(any())).thenReturn(found);
    }

    /** 새 선점 - 저장, 선점 성공, 다시 읽으면 서버 마감 = 지금 + 599초 */
    private void newHold(long bookingId) {
        BookingEntity saved = pending(bookingId, NOW_AT.plusSeconds(599));
        when(bookings.save(any())).thenReturn(saved);
        when(bookings.findById(bookingId)).thenReturn(Optional.of(saved));
        when(seats.hold(77L, SESSION, bookingId, 3L)).thenReturn(1);
    }

    private BookingEntity payable(long bookingId, long seatId, OffsetDateTime holdExpiresAt) {
        BookingEntity b = pending(bookingId, holdExpiresAt);
        when(b.getConcertId()).thenReturn(1L);
        when(bookings.markPaying(bookingId)).thenReturn(1);   // PENDING - 좌석 쪽(startPaying)이 결과를 정함
        when(bookings.findByIdAndUserId(bookingId, 3L)).thenReturn(Optional.of(b));
        when(bookings.findById(bookingId)).thenReturn(Optional.of(b));
        when(bookingSeats.findByBookingId(bookingId)).thenReturn(List.of(new BookingSeatEntity(bookingId, seatId)));
        return b;
    }

    private static BookingEntity pending(long id, OffsetDateTime holdExpiresAt) {
        BookingEntity b = mock(BookingEntity.class);
        when(b.getId()).thenReturn(id);
        when(b.getUserId()).thenReturn(3L);
        when(b.getStatus()).thenReturn(BookingEntity.Status.PENDING);
        when(b.getSessionId()).thenReturn(SESSION);
        when(b.getTotalPrice()).thenReturn(55000);
        when(b.getCreatedAt()).thenReturn(NOW_AT);
        when(b.getHoldExpiresAt()).thenReturn(holdExpiresAt);
        return b;
    }
}
