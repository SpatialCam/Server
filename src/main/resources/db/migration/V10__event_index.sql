-- RAG 인덱싱 장부 (REQ-03, Docs design/server/rag_design.md 9절). Qdrant(파생 인덱스)에 이벤트가 어디까지 반영됐는지를
-- 원본 쪽(Postgres)에 기록한다. 워커는 Qdrant 쓰기가 성공한 뒤에만 이 행을 갱신한다 — 반대 순서면 Qdrant 쓰기 실패 시
-- "인덱싱됨" 으로 남는다. Qdrant 쓰기는 point id = UUIDv5(event_id) 라 멱등이므로, 장부 갱신이 실패해 다시 해도 안전하다.
--
-- 행이 없다 = 아직 한 번도 시도하지 않음. 기존 이벤트를 채우지 않는다(backfill 없음): sweep 이 events 에서
--   "인덱싱 대상 type 인데 이 표에 행이 없거나, 할 일이 남은" 이벤트를 left join 으로 찾는다(JdbcEventIndexStore.due).
--   그래서 이 마이그레이션은 events 크기와 무관하게 즉시 끝나고(V9 의 socketTimeout 한계 없음), V10 이후 들어온
--   이벤트도 같은 경로로 처리된다(수신 경로는 이 표를 모른다 — 수신 트랜잭션에 RAG 쓰기를 섞지 않는다).
--
-- 텍스트(text 벡터)와 이미지(frame/person 벡터)는 시작점이 다르다(메타 수신 / 클립 수신, 순서 무관) → 상태를 따로 둔다.
-- 실패 backoff 는 이벤트 단위로 하나: 같은 이벤트의 두 작업은 같은 의존 서비스(임베딩·Qdrant)에 막히기 때문이다.
create table event_index (
    event_id              text        primary key
                                      references events (event_id) on delete cascade,
    -- text: 마지막으로 Qdrant 에 쓴 문장. text_hash = sha256(RENDER_VERSION + 문장) — 다시 렌더링해 같으면 재임베딩 생략.
    --   text_hash 가 있으면 포인트가 Qdrant 에 있다(최초 upsert 성공) → 이후 쓰기는 update_vectors(다른 벡터 보존).
    --   text_indexed_at 이 null 인데 hash 가 있으면 "다시 해야 함"(6-3 태그 수정이 null 로 만든다).
    text_hash             text,
    -- 렌더링 당시 camera_profile_versions.version. 6-3 sweep 이 이보다 커진 카메라의 이벤트를 다시 렌더링한다
    --   (이름 변경·연결·삭제를 profile 패키지가 인덱싱을 몰라도 잡기 위함, 9.2절). 프로필이 아직 없는 카메라는 0.
    text_profile_version  bigint,
    text_model            text,       -- 임베딩 서비스 /health 의 text.model — 모델 교체 후 재구축 판단용
    text_indexed_at       timestamptz,
    image_model           text,       -- CLIP 모델 이름
    image_indexed_at      timestamptz, -- 대표 프레임(+사람 crop) 벡터를 쓴 시각. 클립·대표 프레임이 없으면 계속 null
    -- 실패: attempts++ 와 next_attempt_at(지수 backoff, 상한은 워커 설정). 성공하면 0 / null 로 되돌린다.
    attempts              integer     not null default 0,
    next_attempt_at       timestamptz,
    last_error            text,       -- 진단용 요약(길이 제한은 store). 검색어·문장 원문은 넣지 않는다(12절)

    constraint event_index_attempts_nonneg check (attempts >= 0),
    -- "인덱싱됨" 이면 무엇으로 인덱싱했는지가 반드시 남는다 — 재렌더링 비교(hash)·6-3 version 비교·모델 교체 판단의 근거
    constraint event_index_text_complete
        check (text_indexed_at is null
               or (text_hash is not null and text_profile_version is not null and text_model is not null)),
    constraint event_index_image_complete
        check (image_indexed_at is null or image_model is not null)
);

-- 추가 인덱스 없음: sweep 은 events 쪽에서 출발해 event_id(PK)로 이 표를 찾는다(anti-join). 이 표만 훑는 질의가 없다.
-- events 전체를 30 s 마다 훑는 비용은 시연·평가 규모(수천~수만 행)에서 수 ms — 커지면 events (wall_time) 인덱스나
-- 수신 시 행 생성으로 바꾼다.
