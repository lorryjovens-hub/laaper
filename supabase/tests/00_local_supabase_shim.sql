-- =====================================================================
-- Laaper · 本地 Supabase 兼容层（shim）
--
-- 目的：在没有 Supabase 的本地 PostgreSQL 上，用与 Supabase 等价的
--       auth.users / auth.uid() / 角色，验证 0001 迁移与 0002 隔离测试。
--
-- 与真实 Supabase 的对应关系（逐条对齐，不是"近似"）：
--   auth.users                → Supabase 托管表，这里只建测试需要的列
--   auth.uid()                → 与 Supabase 官方定义一致：读 request.jwt.claims
--   authenticated / anon      → Supabase 内置角色（无 LOGIN，仅用于 SET ROLE）
--   service_role              → 绕过 RLS 的运维角色
--
-- 注意：这个文件只在本地用；部署到 Supabase 时不要执行它。
-- =====================================================================

create schema if not exists auth;

-- ---------- auth.users（Supabase 托管，这里建最小可用子集） ----------
create table if not exists auth.users (
  id                 uuid primary key,
  email              text unique,
  encrypted_password text,
  raw_user_meta_data jsonb default '{}'::jsonb,
  is_anonymous       boolean not null default false,
  created_at         timestamptz not null default now()
);

-- ---------- auth.uid()：与 Supabase 官方实现一致 ----------
-- 真机上的定义见 supabase/auth 仓库；这里等价实现：
--   优先读 request.jwt.claim.sub（旧版），否则读 request.jwt.claims ->> 'sub'
create or replace function auth.uid()
returns uuid
language sql
stable
as $$
  select coalesce(
    nullif(current_setting('request.jwt.claim.sub', true), ''),
    nullif(current_setting('request.jwt.claims', true), '')::jsonb ->> 'sub'
  )::uuid
$$;

create or replace function auth.jwt()
returns jsonb
language sql
stable
as $$
  select coalesce(nullif(current_setting('request.jwt.claims', true), '')::jsonb, '{}'::jsonb)
$$;

-- ---------- 角色（Supabase 内置，这里补齐） ----------
do $$
begin
  if not exists (select 1 from pg_roles where rolname = 'anon') then
    create role anon nologin noinherit;
  end if;
  if not exists (select 1 from pg_roles where rolname = 'authenticated') then
    create role authenticated nologin noinherit;
  end if;
  if not exists (select 1 from pg_roles where rolname = 'service_role') then
    create role service_role nologin noinherit bypassrls;
  end if;
end $$;

-- PostgREST 在 Supabase 里以 authenticator 身份连接，再 SET ROLE 到目标角色
do $$
begin
  if not exists (select 1 from pg_roles where rolname = 'authenticator') then
    create role authenticator nologin;
  end if;
end $$;
grant anon, authenticated, service_role to authenticator;

-- 基础权限：Supabase 默认给 public schema 的用法权限
grant usage on schema public to anon, authenticated, service_role;

\echo '[shim] 本地 Supabase 兼容层就绪：auth.users / auth.uid() / anon / authenticated / service_role'
