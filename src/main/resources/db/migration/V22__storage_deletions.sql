-- 오브젝트 스토리지 삭제 대기열(outbox) — "행을 지운 트랜잭션이 커밋된 뒤에만 오브젝트를 지운다".
-- 왜: 행 삭제와 S3 삭제는 한 트랜잭션이 될 수 없다. S3 를 먼저(커밋 전에) 지우면 커밋이 실패했을 때 행만 되살아나
--   "행이 있으면 오브젝트도 있다" 가 깨진다(조각 재생 "segment object missing" — 검토 12-07 #1). 지울 key 를 행 삭제와 같은
--   트랜잭션에서 여기 적고, 커밋 뒤 StoragePurger 가 지운다. 실패하면 행이 남아 다시 시도한다(재기동해도 잊지 않는다 —
--   예전 SegmentGc 는 실패 key 를 메모리에만 두었다).
-- 쓰는 곳: SegmentGc(고아 조각). 이벤트 삭제(클립·대표 프레임·스냅샷)가 같은 표를 쓴다(다음 단계).
--
-- kind: 'segment' | 'clip' | 'keyframe' | 'snapshot' — 지우기 직전 "그 key 를 가리키는 살아 있는 행이 있는가" 를 어느 표에서 볼지
--   정한다(재전송으로 같은 key 가 다시 살아났으면 지우지 않는다). check 제약은 두지 않는다 — 종류가 늘 때 마이그레이션 없이 코드만.
-- is_prefix: object_key 가 접두어(조각 run 하나 "segments/<camera>/<run>/")면 true — 그 아래 오브젝트를 모두 지운다.
-- lock_key: 지울 때 잡는 advisory lock 의 문자열 — <b>필수</b>. 그 key 를 다시 살릴 수 있는 수신 경로가 "오브젝트 put → 행 insert" 를
--   같은 잠금 안에서 해야 "행 없음 확인 → 오브젝트 삭제" 와 섞이지 않는다(조각 = run 잠금, SegmentStore.lockKey).
-- camera_id·run_id: 조각(segment)일 때 그 run. 접두어의 생존 확인을 recording_segments PK 앞부분으로 한다
--   (object_key 접두어 비교는 기본 collation 에서 인덱스를 못 탄다). 다른 종류는 null.
create table storage_deletions (
    id               bigint      generated always as identity primary key,
    object_key       text        not null,
    is_prefix        boolean     not null default false,
    kind             text        not null,
    lock_key         text        not null,
    camera_id        text,
    run_id           text,
    enqueued_at      timestamptz not null default now(),
    attempts         integer     not null default 0 check (attempts >= 0),
    next_attempt_at  timestamptz not null default now(),
    unique (object_key, is_prefix),
    check (not is_prefix or (camera_id is not null and run_id is not null))
);

-- 할 일 조회(next_attempt_at <= now). 평소 거의 빈 표라 고른 뒤의 정렬(attempts, next_attempt_at, id)은 작은 집합에서 한다.
create index storage_deletions_due_idx on storage_deletions (next_attempt_at);

-- "그 key 의 조각 행이 살아 있는가" 확인용(key 마다 한 번 — 인덱스가 없으면 조각 전체를 훑는다).
create index recording_segments_object_key_idx on recording_segments (object_key);
