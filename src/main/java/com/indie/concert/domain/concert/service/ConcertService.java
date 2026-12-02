package com.indie.concert.domain.concert.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.indie.concert.domain.concert.dto.response.ArtistRef;
import com.indie.concert.domain.concert.dto.response.CalendarDay;
import com.indie.concert.domain.concert.dto.response.ConcertCalendar;
import com.indie.concert.domain.concert.dto.response.ConcertDetail;
import com.indie.concert.domain.concert.dto.response.ConcertSummary;
import com.indie.concert.domain.concert.dto.response.SessionView;
import com.indie.concert.domain.concert.dto.response.VenueRef;
import com.indie.concert.domain.concert.dto.response.VenueView;
import com.indie.concert.domain.concert.entity.ConcertEntity;
import com.indie.concert.domain.concert.entity.ConcertSessionEntity;
import com.indie.concert.domain.concert.entity.Genre;
import com.indie.concert.domain.concert.entity.Region;
import com.indie.concert.domain.concert.entity.VenueEntity;
import com.indie.concert.domain.concert.repository.ConcertRepository;
import com.indie.concert.domain.concert.repository.ConcertSessionRepository;
import com.indie.concert.domain.concert.repository.VenueRepository;
import com.indie.concert.global.common.exception.CommonErrorCode;
import com.indie.concert.global.common.exception.GeneralException;
import com.indie.concert.global.common.response.PageResult;
import com.indie.concert.global.common.util.ListSort;
import com.indie.concert.global.config.ConcertProperties;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 공연 조회 (N1 ~ N3) - 공개 API. 하루 경계는 Asia/Seoul 입니다 (DB 는 UTC).
 * 라인업의 아티스트 이름, 장르는 artist 복제 테이블에서 읽어 Catalog 를 부르지 않습니다 (Catalog -> Concert 동기 호출도 없음 - 08 §3 의존 규칙).
 */
@Service
public class ConcertService {

    private static final Sort BY_START = Sort.by("startsAt").ascending().and(Sort.by("id").ascending());
    private static final Sort BY_UPDATED = Sort.by("updatedAt").descending().and(Sort.by("id").descending());
    /** 팔로우한 아티스트를 한 번에 넘길 수 있는 최대 수 (쿼리 문자열 길이) */
    static final int MAX_ARTIST_IDS = 200;

    private final ConcertRepository concertRepository;
    private final ConcertSessionRepository sessionRepository;
    private final VenueRepository venueRepository;
    private final LineupReader lineupReader;
    private final ZoneId zone;
    private final Clock clock;

    /**
     * k6 - 공개 공연 상세(N2)는 오픈 직후 모두가 부르고 요청마다 DB 를 3번 넘게 읽습니다 (공연, 공연장, 라인업).
     * 누구에게나 같은 응답이라 Pod 메모리에 3초 둡니다 - 캐시가 비면 한 요청만 DB 로, 나머지는 그 결과를 기다립니다.
     * 관리자 수정은 최대 3초 늦게 보입니다 (관리자 응답은 get 으로 바로 읽음)
     */
    private final Cache<Long, ConcertDetail> details = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofSeconds(3)).maximumSize(1_000).build();

    public ConcertService(ConcertRepository concertRepository, ConcertSessionRepository sessionRepository,
                          VenueRepository venueRepository, LineupReader lineupReader, ConcertProperties props, Clock clock) {
        this.concertRepository = concertRepository;
        this.sessionRepository = sessionRepository;
        this.venueRepository = venueRepository;
        this.lineupReader = lineupReader;
        this.zone = ZoneId.of(props.zone());
        this.clock = clock;
    }

    /**
     * N1 - from 이 없으면 지금 이후 (지난 공연 제외). to 는 그날까지 포함. 회차가 [from, to] 에 걸치는 공연 (남은 회차가 있으면 나옴)
     * 팔로우 탭 - 목록 조건은 여러 개, saleStatus 를 고르면 기본 '지금 이후' 를 풀어 지난 공연(CLOSED)도 거릅니다, * sort 없으면 공연일 가까운 순, ARTIST_ORDER 는 artistIds 순서, UPDATED 는 최근 수정순
     *
     * @param from 공연 조회 시작일
     * @param to 공연 조회 종료일
     * @param regions 공연장 지역 필터 목록
     * @param genres 장르 필터 목록
     * @param types 공연 종류 필터 목록
     * @param saleStatuses 판매 상태 필터 목록
     * @param artistId 아티스트 ID
     * @param artistIds 대상 아티스트 ID 목록
     * @param q 검색어
     * @param sort 목록 정렬 기준
     * @param page 0부터 시작하는 페이지 번호
     * @param size 페이지당 조회 개수
     */
    @Transactional(readOnly = true)
    public PageResult<ConcertSummary> list(LocalDate from, LocalDate to, List<Region> regions, List<Genre> genres,
                                           List<ConcertEntity.Type> types, List<ConcertEntity.SaleStatus> saleStatuses,
                                           Long artistId, List<Long> artistIds, String q, ListSort sort, int page, int size) {
        return listOf(from, to, regions, genres, types, saleStatuses, artistIds(artistId, artistIds, sort), q, sort, page, size);
    }

    /**
     * 검증을 마친 아티스트 ID 목록으로 - 팔로우 탭은 Member 에서 받은 순서를 그대로 넘깁니다 (상한 200 은 쿼리 문자열용)
     *
     * @param from 공연 조회 시작일
     * @param to 공연 조회 종료일
     * @param regions 공연장 지역 필터 목록
     * @param genres 장르 필터 목록
     * @param types 공연 종류 필터 목록
     * @param saleStatuses 판매 상태 필터 목록
     * @param artistIds 대상 아티스트 ID 목록
     * @param q 검색어
     * @param sort 목록 정렬 기준
     * @param page 0부터 시작하는 페이지 번호
     * @param size 페이지당 조회 개수
     */
    @Transactional(readOnly = true)
    public PageResult<ConcertSummary> listOf(LocalDate from, LocalDate to, List<Region> regions, List<Genre> genres,
                                             List<ConcertEntity.Type> types, List<ConcertEntity.SaleStatus> saleStatuses,
                                             List<Long> artistIds, String q, ListSort sort, int page, int size) {
        OffsetDateTime now = OffsetDateTime.now(clock);
        boolean byStatus = saleStatuses != null && !saleStatuses.isEmpty();
        OffsetDateTime start = from != null ? startOfDay(from) : byStatus ? null : now;
        OffsetDateTime end = to == null ? null : startOfDay(to.plusDays(1));
        if (start != null && end != null && !end.isAfter(start)) {
            throw new GeneralException(CommonErrorCode.INVALID_REQUEST, "to 는 from 이후여야 합니다");
        }
        var filter = new ConcertRepository.Filter(start, end, regions, genres == null ? null : genres.stream().map(Genre::name).toList(),
                types, artistIds, q, saleStatuses, now, sort);
        Sort order = sort == ListSort.ARTIST_ORDER ? Sort.unsorted() : sort == ListSort.UPDATED ? BY_UPDATED : BY_START;
        return PageResult.of(concertRepository.search(filter, PageRequest.of(page, size, order)), this::summaries);
    }

    /** artistId(하나, 기존), artistIds(여러 개) 중 하나 -> 순서를 지킨 목록 (중복은 앞의 것) */
    static List<Long> artistIds(Long artistId, List<Long> artistIds, ListSort sort) {
        if (artistId != null && artistIds != null) {
            throw new GeneralException(CommonErrorCode.INVALID_REQUEST, "artistId 와 artistIds 는 하나만 보냅니다");
        }
        List<Long> ids = artistId != null ? List.of(artistId) : artistIds == null ? List.of() : List.copyOf(new LinkedHashSet<>(artistIds));
        if (ids.size() > MAX_ARTIST_IDS) {
            throw new GeneralException(CommonErrorCode.INVALID_REQUEST, "artistIds 는 최대 " + MAX_ARTIST_IDS + "개입니다");
        }
        if (sort == ListSort.ARTIST_ORDER && ids.isEmpty()) {
            throw new GeneralException(CommonErrorCode.INVALID_REQUEST, "sort=ARTIST_ORDER 는 artistIds 가 필요합니다");
        }
        return ids;
    }

    /**
     * 공개용 공연 상세를 조회합니다.
     *
     * @param id 공연 ID
     */
    public ConcertDetail getPublic(long id) {
        ConcertDetail d = details.get(id, this::get);
        OffsetDateTime now = OffsetDateTime.now(clock);
        return d.withSaleStatus(ConcertEntity.saleStatus(d.lastStartsAt(), d.bookingOpenAt(), d.cancelledAt(), now).name(),
                d.sessions().stream().map(s -> s.withSaleStatus(
                        ConcertEntity.saleStatus(s.startsAt(), d.bookingOpenAt(), s.cancelledAt(), now).name())).toList());
    }

    /**
     * N2 - 공연 상세 + 공연장 + 판매 상태 + 예매 오픈 시각 (08 §7)
     *
     * @param id 공연 ID
     */
    @Transactional(readOnly = true)
    public ConcertDetail get(long id) {
        ConcertEntity c = concertRepository.findById(id).orElseThrow(() -> new GeneralException(CommonErrorCode.NOT_FOUND));
        VenueEntity v = venueRepository.findById(c.getVenueId()).orElseThrow();
        OffsetDateTime now = OffsetDateTime.now(clock);
        List<SessionView> sessions = sessionRepository.findByConcertIdOrderByStartsAtAsc(id).stream()
                .map(s -> new SessionView(s.getId(), s.getStartsAt(),
                        ConcertEntity.saleStatus(s.getStartsAt(), c.getBookingOpenAt(), s.getCancelledAt(), now).name(),
                        s.getCancelledAt())).toList();
        return new ConcertDetail(c.getId(), c.getTitle(), c.getType().name(), c.getGenre(), lineupReader.of(c.getId()),
                c.getStartsAt(), c.getLastStartsAt(), c.getEndsAt(), c.getPrice(), c.saleStatus(now).name(),
                c.getBookingOpenAt(), c.isQueueEnabled(), c.getMaxSeatsPerUser(),
                new VenueView(v.getId(), v.getName(), v.getRegion().name(), v.getAddress(), v.getCapacity()),
                c.getDescription(), c.getTerms(), c.getRequirements(), c.getPosterUrl(), c.getImageUrls(), sessions, c.getCancelledAt());
    }

    /**
     * 월별 공연 일정을 조회합니다.
     *
     * @param month 조회할 연월(yyyy-MM)
     * @param artistIds 대상 아티스트 ID 목록
     */
    @Transactional(readOnly = true)
    public ConcertCalendar calendar(String month, List<Long> artistIds) {
        YearMonth ym;
        try {
            ym = YearMonth.parse(month);
        } catch (DateTimeParseException e) {
            throw new GeneralException(CommonErrorCode.INVALID_REQUEST, "month 는 yyyy-MM 형식입니다");
        }
        OffsetDateTime from = startOfDay(ym.atDay(1));
        OffsetDateTime to = startOfDay(ym.plusMonths(1).atDay(1));
        List<ConcertEntity> rows = concertRepository.findForCalendar(from, to, artistIds);
        Map<Long, ConcertSummary> byConcert = summaries(rows).stream().collect(Collectors.toMap(ConcertSummary::id, Function.identity()));
        Map<Long, ConcertEntity> concerts = rows.stream().collect(Collectors.toMap(ConcertEntity::getId, Function.identity()));
        OffsetDateTime now = OffsetDateTime.now(clock);
        Map<LocalDate, List<ConcertSummary>> byDay = new TreeMap<>();
        for (ConcertSessionEntity session : sessionRepository.findByConcertIdInOrderByStartsAtAsc(concerts.keySet())) {
            if (session.getStartsAt().isBefore(from) || !session.getStartsAt().isBefore(to)) continue;
            if (session.isCancelled()) continue;   // 취소, 연기한 회차는 달력에서 뺍니다 (연기는 새 회차로 보임)
            ConcertSummary c = byConcert.get(session.getConcertId());
            String status = ConcertEntity.saleStatus(session.getStartsAt(), concerts.get(c.id()).getBookingOpenAt(), null, now).name();
            byDay.computeIfAbsent(session.getStartsAt().atZoneSameInstant(zone).toLocalDate(), d -> new ArrayList<>())
                    .add(new ConcertSummary(c.id(), c.title(), c.type(), c.genre(), c.artists(), session.getStartsAt(), c.lastStartsAt(),
                            session.getId(), c.price(), status, c.venue(), c.posterUrl()));
        }
        return new ConcertCalendar(ym.toString(), byDay.entrySet().stream().map(e -> new CalendarDay(e.getKey(), e.getValue())).toList());
    }

    private List<ConcertSummary> summaries(List<ConcertEntity> rows) {
        Map<Long, VenueEntity> venues = venueRepository.findAllById(rows.stream().map(ConcertEntity::getVenueId).distinct().toList())
                .stream().collect(Collectors.toMap(VenueEntity::getId, Function.identity()));
        Map<Long, List<ArtistRef>> lineups = lineupReader.of(rows.stream().map(ConcertEntity::getId).toList());
        OffsetDateTime now = OffsetDateTime.now(clock);
        return rows.stream().map(c -> {
            VenueEntity v = venues.get(c.getVenueId());
            return new ConcertSummary(c.getId(), c.getTitle(), c.getType().name(), c.getGenre(),
                    lineups.getOrDefault(c.getId(), List.of()), c.getStartsAt(), c.getLastStartsAt(), null, c.getPrice(),
                    c.saleStatus(now).name(), new VenueRef(v.getId(), v.getName(), v.getRegion().name()), c.getPosterUrl());
        }).toList();
    }

    private OffsetDateTime startOfDay(LocalDate date) {
        return date.atStartOfDay(zone).toOffsetDateTime();
    }
}
