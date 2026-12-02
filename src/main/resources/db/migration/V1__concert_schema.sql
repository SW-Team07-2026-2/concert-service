-- concert 스키마 (구조) — 테이블 · 키 · 인덱스. 값 목록(CHECK)은 V2__concert_values.sql 에 있습니다.
-- 공연 · 공연장 배치는 관리자(Studio)를 거쳐서만 들어옵니다 (수집기 직접 적재 경로 없음).
--   공연장 배치  venue ─< floor ─< section ─< seat            (무대 그리기 결과 · 공연장에 한 번 등록 · 위치만)
--   회차        concert ─< concert_session                   (11/27 · 공연 하나에 날짜 · 시각이 다른 회차 여러 개)
--   판매        concert_session ─< concert_seat >─ seat      (회차마다 좌석 상태 · 가격은 공연 단위로 모든 회차에 같게)
--   예매        booking ─< booking_seat >─ concert_seat      (회차마다 1인 N매 · concert.max_seats_per_user)
--   라인업      concert ─< concert_artist >─ artist          (artist 는 Catalog artist.updated 복제)
-- 스키마 간 FK 없음 — user_id 는 member.users 를 가리키지만 FK 를 걸지 않습니다
-- 🔴 마이그레이션은 이 파일(V1 구조)과 V2(값) 두 개만 둡니다 — 구조를 바꾸면 이 파일을 고치고 DB 스키마를 비운 뒤 다시 올립니다.
--    적용된 뒤에 파일만 고치면 Flyway 체크섬 검증에 걸려 서비스가 뜨지 않습니다.

-- ── 공연장 배치 (위치) ─────────────────────────────────────────
CREATE TABLE venue (
    id       BIGSERIAL PRIMARY KEY,
    name     VARCHAR(100) NOT NULL,
    region   VARCHAR(16)  NOT NULL,                      -- SEOUL · GYEONGGI … (V2 ck_venue_region)
    address  VARCHAR(255),
    capacity INTEGER CHECK (capacity > 0),
    CONSTRAINT uq_venue_name UNIQUE (name)
);
CREATE INDEX idx_venue_region ON venue(region);

CREATE TABLE floor (
    id       BIGSERIAL PRIMARY KEY,
    venue_id BIGINT      NOT NULL REFERENCES venue(id),
    name     VARCHAR(16) NOT NULL,                       -- '1F' · '2F' (무대 그리기 값 그대로)
    CONSTRAINT uq_floor UNIQUE (venue_id, name)          -- venue_id 로 시작 — FK 조회도 이 인덱스로
);

-- shape · x · y 는 무대 그리기 캔버스 기준 0~1 비율, angle 은 무대 기준 기울기(도) — 프론트가 실제 배치 모양 그대로 그립니다
CREATE TABLE section (
    id       BIGSERIAL PRIMARY KEY,
    floor_id BIGINT       NOT NULL REFERENCES floor(id),
    name     VARCHAR(16)  NOT NULL,
    shape    JSONB        NOT NULL,                      -- [[x, y], ...] 꼭짓점 3개 이상
    angle    NUMERIC(5,1) NOT NULL,
    CONSTRAINT uq_section UNIQUE (floor_id, name),
    CONSTRAINT ck_section_shape CHECK (jsonb_typeof(shape) = 'array' AND jsonb_array_length(shape) >= 3)
);

CREATE TABLE seat (
    id         BIGSERIAL PRIMARY KEY,
    section_id BIGINT       NOT NULL REFERENCES section(id),
    row_no     INTEGER      NOT NULL CHECK (row_no > 0),
    seat_no    INTEGER      NOT NULL CHECK (seat_no > 0),
    x          NUMERIC(5,4) NOT NULL CHECK (x BETWEEN 0 AND 1),
    y          NUMERIC(5,4) NOT NULL CHECK (y BETWEEN 0 AND 1),
    angle      NUMERIC(5,1) NOT NULL,
    CONSTRAINT uq_seat_position UNIQUE (section_id, row_no, seat_no)
);

-- ── 공연 · 라인업 ──────────────────────────────────────────────
-- Catalog artist.updated 복제 — 라인업 API 는 id 만 받고 이름 · 장르는 여기서 (장르는 Catalog Genre 코드 하나로 통일)
CREATE TABLE artist (
    id         BIGINT       PRIMARY KEY,                 -- catalog.artist.id (스키마 간 FK 없음 · 값만 복제)
    name       VARCHAR(100) NOT NULL,
    genre      VARCHAR(32),                              -- 대표 장르 (INDIE_ROCK …) · 없으면 NULL (V2 ck_artist_genre)
    updated_at TIMESTAMPTZ  NOT NULL
);

CREATE TABLE concert (
    id                 BIGSERIAL PRIMARY KEY,
    venue_id           BIGINT       NOT NULL REFERENCES venue(id),
    title              VARCHAR(200) NOT NULL,
    type               VARCHAR(16)  NOT NULL,            -- SOLO | FESTIVAL (V2 ck_concert_type)
    genre              VARCHAR(32),                      -- SOLO = 그 아티스트 장르 (artist.updated 로 함께 갱신) · FESTIVAL = 관리자가 지정
    starts_at          TIMESTAMPTZ  NOT NULL,            -- 첫 회차 시작 (concert_session 의 가장 이른 시각 · 서비스가 맞춤) — 목록 정렬 · 알림
    last_starts_at     TIMESTAMPTZ  NOT NULL,            -- 마지막 회차 시작 (11/27) — 판매 · 대기열은 이 시각까지
    ends_at            TIMESTAMPTZ,                      -- 공연 기간 끝 (표시용 · 모르면 NULL)
    price              INTEGER CHECK (price >= 0),       -- 목록에 보여 줄 대표 가격 · 결제 금액은 concert_seat.price
    booking_open_at    TIMESTAMPTZ,                      -- NULL = 미정
    queue_enabled      BOOLEAN      NOT NULL DEFAULT TRUE,
    max_seats_per_user INTEGER      NOT NULL CHECK (max_seats_per_user BETWEEN 1 AND 10),   -- 1인 N매
    description        TEXT,                             -- 공연 상세 (마크다운)
    terms              TEXT,                             -- 예매 약관 · 유의사항
    requirements       TEXT,                             -- 관람 요구사항 (연령 · 신분증 등)
    poster_url         VARCHAR(512),                     -- 대표 이미지
    image_urls         VARCHAR(512)[] NOT NULL DEFAULT '{}',   -- 상세 이미지 (보여 줄 순서대로)
    source             VARCHAR(32),                      -- 수집 원본 (관리자가 수집 데이터로 등록할 때만) — 같은 공연 두 번 등록 방지
    external_id        VARCHAR(128),
    cancelled_at       TIMESTAMPTZ,                      -- 12/02 모든 회차가 취소된 시각 (판매 종료로 보임 · 새 회차를 더하면 NULL)
    updated_at         TIMESTAMPTZ  NOT NULL,
    CONSTRAINT ck_concert_ends_after_start CHECK (ends_at > starts_at),
    CONSTRAINT ck_concert_open_before_start CHECK (booking_open_at < starts_at),
    CONSTRAINT ck_concert_last_after_first CHECK (last_starts_at >= starts_at),
    CONSTRAINT ck_concert_source CHECK ((source IS NULL) = (external_id IS NULL))
);
CREATE UNIQUE INDEX uq_concert_source ON concert(source, external_id) WHERE source IS NOT NULL;
CREATE INDEX idx_concert_starts ON concert(starts_at);
CREATE INDEX idx_concert_last_starts ON concert(last_starts_at);   -- 목록 기본 조건 '아직 남은 회차가 있는 공연'
CREATE INDEX idx_concert_venue ON concert(venue_id, starts_at);
CREATE INDEX idx_concert_genre ON concert(genre, starts_at);

-- 회차 (11/27) — 좌석 재고 · 예매 · 입장 QR 시간 · 취소 마감은 회차 기준. 공연 정보 · 대기열 · 예매 오픈은 공연 기준
CREATE TABLE concert_session (
    id         BIGSERIAL   PRIMARY KEY,
    concert_id BIGINT      NOT NULL REFERENCES concert(id),
    starts_at  TIMESTAMPTZ NOT NULL,
    cancelled_at     TIMESTAMPTZ,   -- 12/02 회차 취소 · 연기 — 판매 중지, 예매는 정리 작업이 전액 환불
    cancel_notice_id BIGINT,        -- 환불이 끝나면 알림을 보낼 공지 (concert_notice · FK 없음 — 공지는 지울 수 있음) · 보내면 NULL
    CONSTRAINT uq_concert_session UNIQUE (concert_id, starts_at) DEFERRABLE INITIALLY DEFERRED
    -- concert_id 로 시작 — 공연의 회차 조회도 이 인덱스로. 커밋 때 검사 — 관리자 회차 목록 교체(지우기 · 시각 바꾸기 · 더하기)를 한 번에 해도 순서에 걸리지 않게
);
CREATE INDEX idx_concert_session_starts ON concert_session(starts_at);   -- 검표 화면(지금 입장이 열린 회차) · 캘린더

CREATE TABLE concert_artist (
    concert_id    BIGINT  NOT NULL REFERENCES concert(id),
    artist_id     BIGINT  NOT NULL REFERENCES artist(id),
    billing_order INTEGER NOT NULL CHECK (billing_order > 0),   -- 라인업 순서 (1 = 헤드라이너)
    PRIMARY KEY (concert_id, artist_id),                        -- 같은 아티스트가 두 번 들어가지 않게
    CONSTRAINT uq_concert_artist_order UNIQUE (concert_id, billing_order)
);
CREATE INDEX idx_concert_artist_artist ON concert_artist(artist_id, concert_id);   -- 아티스트별 공연 · 캘린더 · 장르 갱신

-- 공연 변경 공지 (11/18) — 일정 · 장소 · 출연진 · 예매 일정 변경, 취소 등. 공연 값 자체는 공연 수정으로 바꾸고, 여기는 회원에게 알리는 글
CREATE TABLE concert_notice (
    id         BIGSERIAL PRIMARY KEY,
    concert_id BIGINT       NOT NULL REFERENCES concert(id),
    kind       VARCHAR(16)  NOT NULL,                    -- SCHEDULE | VENUE | LINEUP | BOOKING | CANCEL | ETC (V2 ck_concert_notice_kind)
    title      VARCHAR(200) NOT NULL,
    body       TEXT         NOT NULL,
    created_at TIMESTAMPTZ  NOT NULL,
    updated_at TIMESTAMPTZ  NOT NULL
);
CREATE INDEX idx_concert_notice_concert ON concert_notice(concert_id, id DESC);

-- ── 예매 ───────────────────────────────────────────────────────
CREATE TABLE booking (
    id              BIGSERIAL PRIMARY KEY,
    user_id         BIGINT      NOT NULL,                -- member.users (FK 없음)
    concert_id      BIGINT      NOT NULL REFERENCES concert(id),
    session_id      BIGINT      NOT NULL REFERENCES concert_session(id),   -- 11/27 예매한 회차
    status          VARCHAR(16) NOT NULL,                -- PENDING | CONFIRMED | CANCELLED | EXPIRED (V2 ck_booking_status)
    total_price     INTEGER     NOT NULL CHECK (total_price > 0),   -- 담은 좌석 가격의 합
    pg_order_id     VARCHAR(64),                         -- NULL = 결제 준비 전
    hold_expires_at TIMESTAMPTZ,                         -- 선점 서버 마감 (화면 7분 + 유예 179초 · DB now() 기준)
    paying_at       TIMESTAMPTZ,                         -- 결제 승인 시작
    checked_in_at   TIMESTAMPTZ,                         -- NULL = 아직 입장 전
    checked_in_by   BIGINT,                              -- member.admin_account (FK 없음)
    withdrawn_at    TIMESTAMPTZ,                         -- 11/27 회원 탈퇴 — 정리(환불 · 만료)할 예매 표시. 정리가 끝나면 상태가 닫힘
    created_at      TIMESTAMPTZ NOT NULL
);
CREATE INDEX idx_booking_user ON booking(user_id, id DESC);
CREATE INDEX idx_booking_hold ON booking(hold_expires_at) WHERE status = 'PENDING';
-- ★ 1인 1예매 — 진행 중 · 확정 예매는 회차당 1건 (그 안에 좌석 최대 max_seats_per_user 개 · 11/27 공연당 → 회차당)
CREATE UNIQUE INDEX uq_booking_active ON booking(session_id, user_id) WHERE status IN ('PENDING', 'CONFIRMED');
CREATE INDEX idx_booking_concert ON booking(concert_id, user_id) WHERE status IN ('PENDING', 'CONFIRMED');   -- 공지 알림 · 탈퇴 정리
CREATE INDEX idx_booking_session ON booking(session_id);   -- 회차를 지워도 되나 (예매 기록이 있으면 못 지움)
CREATE INDEX idx_booking_withdrawn ON booking(id) WHERE withdrawn_at IS NOT NULL AND status IN ('PENDING', 'CONFIRMED');   -- 탈퇴 정리 재시도

-- ── 공연 좌석 (판매 상태) ───────────────────────────────────────
CREATE TABLE concert_seat (
    id              BIGSERIAL PRIMARY KEY,
    concert_id      BIGINT      NOT NULL REFERENCES concert(id),
    session_id      BIGINT      NOT NULL REFERENCES concert_session(id),   -- 11/27 회차마다 좌석 한 벌
    seat_id         BIGINT      NOT NULL REFERENCES seat(id),
    price           INTEGER     NOT NULL CHECK (price > 0),
    status          VARCHAR(16) NOT NULL,                -- AVAILABLE | HELD | PAYING | SOLD (V2 ck_concert_seat_status)
    held_by         BIGINT,                              -- member.users (FK 없음)
    hold_expires_at TIMESTAMPTZ,
    booking_id      BIGINT REFERENCES booking(id),       -- 지금 이 좌석을 쥔 예매 (취소 · 다음 사람 선점 때 바뀜)
    CONSTRAINT uq_concert_seat UNIQUE (concert_id, session_id, seat_id)   -- concert_id 로 시작 — 공연 전체 · 회차 좌석 화면 조회도 이 인덱스로
);
CREATE INDEX idx_concert_seat_seat ON concert_seat(seat_id);   -- 배치를 쓰는 공연 좌석 확인(409) · seat FK 검사
CREATE INDEX idx_concert_seat_holder ON concert_seat(concert_id, held_by) WHERE status = 'HELD';
CREATE INDEX idx_concert_seat_expiry ON concert_seat(hold_expires_at) WHERE status = 'HELD';
CREATE INDEX idx_concert_seat_booking ON concert_seat(booking_id);

CREATE TABLE booking_seat (                              -- 예매가 잡았던 좌석 이력 (concert_seat.booking_id 는 덮어써지므로 여기 남김)
    booking_id      BIGINT NOT NULL REFERENCES booking(id),
    concert_seat_id BIGINT NOT NULL REFERENCES concert_seat(id),
    PRIMARY KEY (booking_id, concert_seat_id)
);
CREATE INDEX idx_booking_seat_seat ON booking_seat(concert_seat_id);   -- 좌석 → 예매 이력 · FK 검사

-- ── 대기열 스냅샷 ──────────────────────────────────────────────
CREATE TABLE queue_entry (
    id          BIGSERIAL   PRIMARY KEY,
    concert_id  BIGINT      NOT NULL REFERENCES concert(id),
    user_id     BIGINT      NOT NULL,                    -- member.users (FK 없음)
    seq         BIGINT      NOT NULL,                    -- ★ Redis score 와 동일 (순서의 진실)
    status      VARCHAR(12) NOT NULL,                    -- WAITING | ADMITTED | LEFT (V2 ck_queue_entry_status)
    entered_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    admitted_at TIMESTAMPTZ,
    entry_token VARCHAR(64),                             -- ADMITTED 일 때만 — Redis 복구 원천
    CONSTRAINT uq_queue_user UNIQUE (concert_id, user_id)
);
CREATE INDEX idx_queue_rebuild ON queue_entry(concert_id, status, seq, user_id);   -- ★ 커버링 — 복구 쿼리가 Index Only Scan

-- ── outbox ─────────────────────────────────────────────────────
CREATE TABLE outbox (
    id           BIGSERIAL PRIMARY KEY,
    event_id     UUID        NOT NULL UNIQUE,
    event_type   VARCHAR(64) NOT NULL,
    payload      JSONB       NOT NULL,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    published_at TIMESTAMPTZ                             -- NULL = 미발행
);
CREATE INDEX idx_outbox_unpublished ON outbox(id) WHERE published_at IS NULL;  -- ★ 부분 인덱스
