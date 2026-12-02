package com.indie.concert.domain.concert.dto.response;

import java.time.OffsetDateTime;

/**
 * 회차 취소, 연기 접수 결과 - 환불과 알림은 정리 작업(30초)이 이어서 합니다
 *
 * @param sessionId 취소한 회차 ID
 * @param cancelledAt 취소 시각
 * @param noticeId 저장한 공지 ID (알림은 환불이 끝난 뒤)
 * @param openBookings 환불할 예매 수 (결제 전 선점 포함)
 * @param concertCancelled 남은 회차가 없어 공연 전체가 판매 종료됐는지
 */
public record SessionCancelView(long sessionId, OffsetDateTime cancelledAt, long noticeId, int openBookings,
                                boolean concertCancelled) {}
