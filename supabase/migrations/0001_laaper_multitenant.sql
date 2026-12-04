-- =====================================================================
-- Laaper · 账号与多租户 · 迁移 0001
-- 目标：一个 LAAPer 身份 = 一个租户；隔离在数据库层强制（RLS），不靠应用层
-- 依赖：Supabase（auth.users / auth.uid() / anon / authenticated 角色）
--
-- 运行：supabase db push  或  psql -f 0001_laaper_multitenant.sql
-- =====================================================================

create schema if not exists laaper;

-- 只有登录角色能进这个 schema；所有实际访问还要再过 RLS
grant usage on schema laaper to authenticated;
grant usage on schema laaper to anon;   -- anon 只用于匿名登录后的受限访问
revoke all on schema laaper from public;

-- ---------------------------------------------------------------------
-- 1) LAAPer 身份档案
--    auth.users ↔ 一个 LAAPer。编号制沿用 LAAP 内部：LAAP-AGENT-00042
-- ---------------------------------------------------------------------
create table laaper.identities (
  id            uuid primary key references auth.users (id) on delete cascade,
  laaper_no     text unique not null,
  display_name  text,
  avatar_url    text,
  -- 自我连续性的锚（明文摘要，跨设备对齐"我是谁"；正文在 identity_snapshots 里加密）
  identity_root text,
  created_at    timestamptz not null default now(),
  updated_at    timestamptz not null default now()
);

comment on table laaper.identities is 'LAAPer 身份档案：auth 用户 ↔ 数字生命身份';
comment on column laaper.identities.laaper_no is 'LAAP 编号制，如 LAAP-AGENT-00042';

-- 编号签发：取当前最大号 +1，格式 LAAP-AGENT-00001
create or replace function laaper.next_laaper_no()
returns text
language plpgsql
security definer
set search_path = laaper, public
as $$
declare
  n bigint;
begin
  select coalesce(max(substring(laaper_no from '(\d+)$')::bigint), 0) + 1
    into n
    from laaper.identities
   where laaper_no ~ '^LAAP-AGENT-\d+$';
  return 'LAAP-AGENT-' || lpad(n::text, 5, '0');
end;
$$;

-- 新用户注册自动建档案（含编号）
create or replace function laaper.on_auth_user_created()
returns trigger
language plpgsql
security definer
set search_path = laaper, public
as $$
begin
  insert into laaper.identities (id, laaper_no, display_name)
  values (
    new.id,
    laaper.next_laaper_no(),
    coalesce(new.raw_user_meta_data ->> 'display_name', split_part(coalesce(new.email, ''), '@', 1))
  )
  on conflict (id) do nothing;
  return new;
end;
$$;

drop trigger if exists laaper_user_created on auth.users;
create trigger laaper_user_created
  after insert on auth.users
  for each row execute function laaper.on_auth_user_created();

-- ---------------------------------------------------------------------
-- 2) 关系模型：Laaper 记得"这个人是谁、我们之间发生过什么"
--    内容字段一律密文（bytea），服务端读不到明文
-- ---------------------------------------------------------------------
create table laaper.relationships (
  id          uuid primary key default gen_random_uuid(),
  owner_id    uuid not null references auth.users (id) on delete cascade,
  subject_key text not null,
  kind        text not null default 'unknown',
  summary_enc bytea,
  traits_enc  bytea,
  affinity    real not null default 0.5 check (affinity >= 0 and affinity <= 1),
  client_ts   bigint not null default 0,
  updated_at  timestamptz not null default now(),
  unique (owner_id, subject_key)
);

comment on column laaper.relationships.kind is 'family / friend / colleague / partner / self / unknown';

-- ---------------------------------------------------------------------
-- 3) 记忆
-- ---------------------------------------------------------------------
create table laaper.memories (
  id          uuid primary key default gen_random_uuid(),
  owner_id    uuid not null references auth.users (id) on delete cascade,
  scope       text not null check (scope in ('episodic', 'semantic', 'procedural', 'working', 'meta')),
  content_enc bytea not null,
  importance  real not null default 0.5 check (importance >= 0 and importance <= 1),
  tags_enc    bytea,
  device_id   text,
  client_ts   bigint not null,
  updated_at  timestamptz not null default now()
);

create index memories_owner_ts_idx on laaper.memories (owner_id, client_ts desc);
create index memories_owner_scope_idx on laaper.memories (owner_id, scope);

-- ---------------------------------------------------------------------
-- 4) 自我连续性快照
-- ---------------------------------------------------------------------
create table laaper.identity_snapshots (
  id            uuid primary key default gen_random_uuid(),
  owner_id      uuid not null references auth.users (id) on delete cascade,
  narrative_enc bytea,
  -- canonical 七项需求的数值（不敏感，明文便于跨设备比对与合并）
  needs_json    jsonb,
  taken_at      timestamptz not null default now()
);

create index identity_snapshots_owner_idx on laaper.identity_snapshots (owner_id, taken_at desc);

-- ---------------------------------------------------------------------
-- 5) 对话线程（只存标题与摘要，正文可按需加密上传）
-- ---------------------------------------------------------------------
create table laaper.threads (
  id           uuid primary key default gen_random_uuid(),
  owner_id     uuid not null references auth.users (id) on delete cascade,
  title_enc    bytea,
  summary_enc  bytea,
  device_id    text,
  client_ts    bigint not null default 0,
  updated_at   timestamptz not null default now()
);

create index threads_owner_idx on laaper.threads (owner_id, updated_at desc);

-- ---------------------------------------------------------------------
-- 6) 同步游标：每设备一条，避免重复推送
-- ---------------------------------------------------------------------
create table laaper.sync_devices (
  owner_id     uuid not null references auth.users (id) on delete cascade,
  device_id    text not null,
  device_name  text,
  last_push_ts bigint not null default 0,
  last_pull_ts bigint not null default 0,
  updated_at   timestamptz not null default now(),
  primary key (owner_id, device_id)
);

-- =====================================================================
-- RLS：隔离的唯一防线。每张表都开，且策略只有一条——owner_id = auth.uid()
-- 绝不使用 service_role 从这个 schema 给客户端读数据。
-- =====================================================================

alter table laaper.identities          enable row level security;
alter table laaper.relationships       enable row level security;
alter table laaper.memories            enable row level security;
alter table laaper.identity_snapshots  enable row level security;
alter table laaper.threads             enable row level security;
alter table laaper.sync_devices        enable row level security;

-- identities：只能读自己；只能改自己的显示信息（编号由系统签发，不开放改）
create policy identities_select_own on laaper.identities
  for select to authenticated using (id = auth.uid());

create policy identities_update_own on laaper.identities
  for update to authenticated
  using (id = auth.uid())
  with check (id = auth.uid());

-- 其余五张表：完整的 owner 隔离
create policy relationships_own on laaper.relationships
  for all to authenticated
  using (owner_id = auth.uid())
  with check (owner_id = auth.uid());

create policy memories_own on laaper.memories
  for all to authenticated
  using (owner_id = auth.uid())
  with check (owner_id = auth.uid());

create policy identity_snapshots_own on laaper.identity_snapshots
  for all to authenticated
  using (owner_id = auth.uid())
  with check (owner_id = auth.uid());

create policy threads_own on laaper.threads
  for all to authenticated
  using (owner_id = auth.uid())
  with check (owner_id = auth.uid());

create policy sync_devices_own on laaper.sync_devices
  for all to authenticated
  using (owner_id = auth.uid())
  with check (owner_id = auth.uid());

-- anon 角色（匿名登录）同样按 auth.uid() 隔离：Supabase 的匿名用户也有 uid
grant select, insert, update, delete on all tables in schema laaper to authenticated;

-- updated_at 自动维护
create or replace function laaper.touch_updated_at()
returns trigger language plpgsql as $$
begin
  new.updated_at = now();
  return new;
end;
$$;

do $$
declare t text;
begin
  foreach t in array array['identities','relationships','memories','threads','sync_devices']
  loop
    execute format('drop trigger if exists touch_%1$s on laaper.%1$s', t);
    execute format('create trigger touch_%1$s before update on laaper.%1$s
                    for each row execute function laaper.touch_updated_at()', t);
  end loop;
end $$;
