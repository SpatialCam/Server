-- 4d-1b: 다중 사용자 (사람 계정 1 : 카메라 N) + 비밀번호 재설정 대비.

-- 개인정보(얼굴 임베딩 = 생체 특징정보) 처리 동의 시각. 가입(USER)은 필수, 초기 관리자는 null.
alter table users add column privacy_consented_at timestamptz;

-- 비밀번호가 마지막으로 바뀐 시각. 이보다 먼저 발급된 토큰은 거부한다 (재설정하면 기존 로그인이 끊긴다).
-- 기존 행은 epoch 로 채운 뒤 기본값을 없앤다 — 새 행은 애플리케이션(JVM 시계)이 반드시 값을 넣는다.
-- DB now() 를 쓰지 않는 이유: 토큰 iat 는 JVM 시계로 찍힌다. DB(컨테이너) 시계가 1~2 초만 앞서도
-- "가입 직후 받은 토큰이 가입 시각보다 이르다" 가 돼 갓 발급한 토큰이 거부된다. 비교 대상끼리 같은 시계를 쓴다.
alter table users add column credentials_changed_at timestamptz not null default 'epoch';
alter table users alter column credentials_changed_at drop default;

-- 카메라(엣지 기기). 출고 시 운영자가 행을 만들고 기기 비밀번호를 발급(인쇄), 사용자가 claim 해서 자기 계정에 붙인다.
-- events / unknowns / profiles 에는 FK 를 걸지 않는다: 출고 전 카메라에서 온 데이터도 받아 두되
-- 주인이 없으니 아무에게도 보이지 않는다 (V2 클립이 메타보다 먼저 올 수 있어 FK 를 안 건 것과 같은 판단).
create table cameras (
    camera_id    text        primary key,
    secret_hash  text        not null,                  -- 기기 비밀번호 ({bcrypt}…). 평문은 출고 응답에 한 번만
    owner_id     bigint      references users (id),     -- null = 아직 주인 없음 (claim 가능)
    created_at   timestamptz not null default now(),
    claimed_at   timestamptz
);

create index cameras_owner_idx on cameras (owner_id);
