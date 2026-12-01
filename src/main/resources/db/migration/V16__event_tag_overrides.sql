-- 사용자가 직접 고친 이벤트 설명(SRS 2.3 "태그 직접 수정", rag_design 9.2 — 6-3 D).
--
-- 있으면 서버 렌더러가 템플릿 문장 대신 이 문장을 쓴다(교체 — 덧붙이면 템플릿의 잘못된 서술이 그대로 남는다, 미결 4). 피드 설명·
-- RAG 텍스트 벡터가 같은 문장이 된다. 행을 지우면(되돌리기) 다시 템플릿.
-- 이름 등 개인정보가 들어갈 수 있는 원본이라 Postgres 에만 둔다 — Qdrant payload·로그에 넣지 않는다(벡터는 이 문장의 임베딩뿐).
-- 저장 값은 검색어·이름과 같은 정규화(TextNormalizer) 뒤 1–200 code point. 이벤트 삭제 시 함께 삭제.
create table event_tag_overrides (
    event_id   text        primary key,
    text       text        not null,
    updated_at timestamptz not null default now(),
    constraint event_tag_overrides_event_fk
        foreign key (event_id) references events (event_id) on delete cascade,
    constraint event_tag_overrides_text_length check (char_length(text) between 1 and 200)
);
