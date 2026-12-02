package com.indie.concert.domain.concert.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * concert - 관리자(Studio)가 검수한 뒤에만 등록됩니다 (수집기 직접 적재 없음). 라인업은 concert_artist.
 * genre - 단독 공연(SOLO)은 그 아티스트 장르를 따르고(artist.updated 로 함께 갱신), 페스티벌은 관리자가 정합니다.
 * source, external_id - 수집 데이터로 등록할 때만 (같은 수집 공연 두 번 등록 방지, uq_concert_source 는 부분 인덱스라 Flyway 에만).
 */
@Entity
@Table(name = "concert")
public class ConcertEntity {

    public enum Type { SOLO, FESTIVAL }

    /** 판매 상태 - 저장하지 않고 시각으로 계산합니다 (상태 전이 배치 없이) */
    public enum SaleStatus { SCHEDULED, ON_SALE, CLOSED }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private Long venueId;

    private String title;

    @Enumerated(EnumType.STRING)
    private Type type;

    private String genre;

    /** 첫 회차 시작 - 목록 정렬, 알림 (회차를 바꾸면 ConcertAdminService 가 맞춤) */
    private OffsetDateTime startsAt;

    /** 마지막 회차 시작 - 판매, 대기열은 이 시각까지 (회차가 하나면 startsAt 과 같음) */
    private OffsetDateTime lastStartsAt;

    /** 공연 기간 끝 - 표시용, 모르면 null (입장 QR 시간은 회차 시작으로만 정합니다) */
    private OffsetDateTime endsAt;

    /** 목록에 보여 줄 대표 가격 - 결제 금액은 concert_seat.price */
    private Integer price;

    private OffsetDateTime bookingOpenAt;

    @Column(nullable = false)
    private Boolean queueEnabled = true;

    /** 1인 N매 - 예매 하나에 담을 수 있는 좌석 수 */
    private Integer maxSeatsPerUser;

    private String source;

    private String externalId;

    /** 상세, 예매 약관, 관람 요구사항 (마크다운) - 없으면 null */
    private String description;

    private String terms;

    private String requirements;

    private String posterUrl;

    /** 상세 이미지 - 보여 줄 순서대로 */
    @JdbcTypeCode(SqlTypes.ARRAY)
    private List<String> imageUrls = List.of();

    /** 모든 회차가 취소된 시각 - 판매 종료로 보입니다 (새 회차를 더하면 null) */
    private OffsetDateTime cancelledAt;

    private OffsetDateTime updatedAt;

    protected ConcertEntity() {}

    public ConcertEntity(long venueId, String title, Type type, String genre, OffsetDateTime startsAt, OffsetDateTime endsAt,
                         Integer price, OffsetDateTime bookingOpenAt, boolean queueEnabled, int maxSeatsPerUser,
                         String source, String externalId, OffsetDateTime now) {
        this.venueId = venueId;
        this.title = title;
        this.type = type;
        this.genre = genre;
        this.startsAt = startsAt;
        this.lastStartsAt = startsAt;
        this.endsAt = endsAt;
        this.price = price;
        this.bookingOpenAt = bookingOpenAt;
        this.queueEnabled = queueEnabled;
        this.maxSeatsPerUser = maxSeatsPerUser;
        this.source = source;
        this.externalId = externalId;
        this.updatedAt = now;
    }

    /** 관리자 수정 - null 인 값은 그대로 둡니다. 종류(SOLO, FESTIVAL)와 수집 출처는 바꾸지 않습니다. 회차 시각은 schedule 로 */
    public void update(Long venueId, String title, OffsetDateTime endsAt, Integer price,
                       OffsetDateTime bookingOpenAt, Boolean queueEnabled, Integer maxSeatsPerUser, OffsetDateTime now) {
        if (venueId != null) this.venueId = venueId;
        if (title != null) this.title = title;
        if (endsAt != null) this.endsAt = endsAt;
        if (price != null) this.price = price;
        if (bookingOpenAt != null) this.bookingOpenAt = bookingOpenAt;
        if (queueEnabled != null) this.queueEnabled = queueEnabled;
        if (maxSeatsPerUser != null) this.maxSeatsPerUser = maxSeatsPerUser;
        this.updatedAt = now;
    }

    /** 상세, 약관, 요구사항, 이미지 - null 인 값은 그대로 둡니다 (imageUrls 는 보내면 목록 전체 교체) */
    public void describe(String description, String terms, String requirements, String posterUrl, List<String> imageUrls,
                         OffsetDateTime now) {
        if (description != null) this.description = description;
        if (terms != null) this.terms = terms;
        if (requirements != null) this.requirements = requirements;
        if (posterUrl != null) this.posterUrl = posterUrl;
        if (imageUrls != null) this.imageUrls = List.copyOf(imageUrls);
        this.updatedAt = now;
    }

    /** 단독 공연은 아티스트 장르, 페스티벌은 관리자 값 - 어느 쪽인지는 서비스가 정합니다 */
    public void changeGenre(String genre, OffsetDateTime now) {
        this.genre = genre;
        this.updatedAt = now;
    }

    /** 회차 - 첫, 마지막 회차 시작을 옮겨 둡니다 (ConcertAdminService 가 회차를 바꿀 때만) */
    public void schedule(OffsetDateTime firstStartsAt, OffsetDateTime lastStartsAt, OffsetDateTime now) {
        this.startsAt = firstStartsAt;
        this.lastStartsAt = lastStartsAt;
        this.updatedAt = now;
    }

    /**
     * 회차 취소 뒤 남은 회차에 맞춥니다 - 남은 회차가 없으면 공연 취소(판매 종료), 있으면 첫, 마지막 회차 시작을 옮겨 둡니다
     *
     * @param liveFirst 취소되지 않은 첫 회차 시작 (없으면 null)
     * @param liveLast 취소되지 않은 마지막 회차 시작 (없으면 null)
     * @param now 지금
     */
    public void followLiveSessions(OffsetDateTime liveFirst, OffsetDateTime liveLast, OffsetDateTime now) {
        if (liveFirst == null) {
            if (this.cancelledAt == null) this.cancelledAt = now;
            this.updatedAt = now;
            return;
        }
        this.cancelledAt = null;
        schedule(liveFirst, liveLast, now);
    }

    /** 마지막 회차 시작 이후, 또는 모든 회차가 취소되면 CLOSED, 오픈 시각 전(또는 미정) SCHEDULED, 그 사이 ON_SALE (회차 하나하나의 마감은 회차 시작) */
    public SaleStatus saleStatus(OffsetDateTime now) {
        return saleStatus(lastStartsAt, bookingOpenAt, cancelledAt, now);
    }

    /**
     * 캐시에 둔 공연 값으로도 같은 규칙 - 캐시가 몇 초 묵어도 판매 상태는 요청 시각으로 계산합니다.
     *
     * @param closesAt 판매가 끝나는 시각 - 공연이면 마지막 회차 시작, 회차 하나면 그 회차 시작
     * @param bookingOpenAt 예매 오픈 시각 (미정이면 null)
     * @param cancelledAt 공연, 회차 취소 시각 (아니면 null) - 있으면 CLOSED
     * @param now 요청 시각
     */
    public static SaleStatus saleStatus(OffsetDateTime closesAt, OffsetDateTime bookingOpenAt, OffsetDateTime cancelledAt,
                                        OffsetDateTime now) {
        if (cancelledAt != null || !now.isBefore(closesAt)) return SaleStatus.CLOSED;
        if (bookingOpenAt == null || now.isBefore(bookingOpenAt)) return SaleStatus.SCHEDULED;
        return SaleStatus.ON_SALE;
    }

    public Long getId() { return id; }
    public Long getVenueId() { return venueId; }
    public String getTitle() { return title; }
    public Type getType() { return type; }
    public String getGenre() { return genre; }
    public OffsetDateTime getStartsAt() { return startsAt; }
    public OffsetDateTime getLastStartsAt() { return lastStartsAt; }
    public OffsetDateTime getEndsAt() { return endsAt; }
    public Integer getPrice() { return price; }
    public OffsetDateTime getBookingOpenAt() { return bookingOpenAt; }
    public boolean isQueueEnabled() { return queueEnabled; }
    public int getMaxSeatsPerUser() { return maxSeatsPerUser; }
    public String getSource() { return source; }
    public String getExternalId() { return externalId; }
    public String getDescription() { return description; }
    public String getTerms() { return terms; }
    public String getRequirements() { return requirements; }
    public String getPosterUrl() { return posterUrl; }
    public List<String> getImageUrls() { return imageUrls; }
    public OffsetDateTime getCancelledAt() { return cancelledAt; }
}
