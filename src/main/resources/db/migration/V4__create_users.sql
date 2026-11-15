-- REST API 로그인 계정. 1인 프로젝트라 관리자 1명으로 시작하지만 다중 사용자로 확장 가능한 형태.

create table users (
    id              bigint      generated always as identity primary key,
    username        text        not null unique,
    -- DelegatingPasswordEncoder 형식: "{bcrypt}$2a$10$..." — 접두어가 알고리즘을 기록하므로
    -- 나중에 해시 알고리즘을 바꿔도 기존 행과 공존 가능
    password_hash   text        not null,
    role            text        not null default 'ADMIN' check (role in ('ADMIN', 'USER')),
    created_at      timestamptz not null default now()
);