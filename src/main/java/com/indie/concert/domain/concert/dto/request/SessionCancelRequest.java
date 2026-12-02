package com.indie.concert.domain.concert.dto.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * 회차 취소, 연기 - 판매를 멈추고 예매를 전부 환불한 뒤 이 공지로 알립니다 (연기는 새 회차를 공연 수정으로 더함)
 *
 * @param reason CANCEL 취소 (공지 CANCEL), POSTPONE 연기 (공지 SCHEDULE)
 * @param title 공지 제목
 * @param body 공지 내용 - 끝에 환불 안내 문장이 붙습니다
 */
public record SessionCancelRequest(@NotNull Reason reason,
                                   @NotBlank @Size(max = 200) String title,
                                   @NotBlank @Size(max = 19000) String body) {

    public enum Reason { CANCEL, POSTPONE }
}
