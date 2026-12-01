-- RAG 6-3 E: 문장 템플릿 버전을 장부에 기록한다.
--
-- text_hash 는 sha256(RENDER_VERSION + 문장)이라 템플릿을 바꾸면(RENDER_VERSION 증가) 같은 이벤트도 hash 가 달라진다. 그런데 due 는
-- SQL 이라 hash 를 다시 계산할 수 없다 → 어떤 템플릿으로 렌더링했는지를 따로 적어 두고, 현재 RENDER_VERSION 과 다르면 텍스트 할
-- 일로 낸다(6-3 C 의 프로필 version 비교와 같은 경로 — 다시 렌더링해 hash 가 같으면 기록만, 다르면 재임베딩).
--
-- 기존 행은 null → 배포 직후 한 번 모든 인덱싱 이벤트가 다시 렌더링된다(RENDER_VERSION ko-1 → ko-2 의 의도된 1회 비용 — D5 실측
-- 텍스트 전체 재처리 2,685건 ≈ 163 s, 그동안 질의 p95 ≈ 1.65 s [실측-노트북]). backfill 없음.
-- resetPoint·resetAll 은 다른 text 기록과 함께 비운다.
alter table event_index add column text_render_version text;
