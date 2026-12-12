create table if not exists volunteer (
    id bigserial not null primary key,
    login varchar(255) not null unique,
    password_hash varchar(255) not null,
    can_access boolean not null default false,
    can_manage boolean not null default false
);

create table if not exists balloon (
    id bigserial not null primary key,
    problem_id varchar(255) not null,
    team_id varchar(255) not null,
    volunteer_id bigint references volunteer (id),
    delivered boolean not null default false,
    unique (problem_id, team_id)
);

create table if not exists duplicate_report (
    id bigserial not null primary key,
    team_id varchar(255) not null,
    color varchar(7) not null,
    reported_by varchar(255) not null,
    unique (team_id, color)
);

create table if not exists secret_key (
    data binary(32) not null
);

alter table balloon add column if not exists batch_id varchar(36);
-- The physical stock used at pickup survives later changes to contest results and colors.
alter table balloon add column if not exists track_stock boolean;
alter table balloon add column if not exists stock_color varchar(7);

-- The current delivery session is bound to one Counter and physical palette.
-- A live reset retires its ID so a delayed snapshot cannot seed the next contest.
create table if not exists counter_state (
    id int primary key check (id = 1),
    session_id varchar not null,
    palette_version varchar not null,
    snapshot clob,
    last_sync_ms bigint,
    contest_started boolean not null default false
);

create table if not exists retired_counter_session (
    session_id varchar primary key
);

create table if not exists counter_receipt (
    operation_id uuid primary key,
    snapshot clob not null,
    accepted boolean not null
);

-- Losses on the way to a team belong to delivery. A lost balloon reopens the
-- request but never re-enters the free stock when its reservation is released.
create table if not exists transit_loss (
    pickup_id uuid primary key,
    color varchar(7) not null,
    recorded_at timestamp with time zone not null default current_timestamp,
    volunteer_id bigint not null,
    team_id varchar(255) not null,
    problem_id varchar(255) not null
);
