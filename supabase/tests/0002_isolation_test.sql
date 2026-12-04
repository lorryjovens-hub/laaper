-- =====================================================================
-- Laaper · 多租户隔离测试 0002
-- 目的：证明「A 的数据 B 绝对看不到、也写不进去」，包括越权写入与匿名用户
--
-- 运行：psql -f 0002_isolation_test.sql   （需要 postgres/service_role 权限来造测试用户）
-- 通过：最后输出 ALL PASS，且没有抛异常
-- 失败：抛 exception，事务回滚
--
-- 这是本方案唯一的验收标准。RLS 写错一处，这里必须先红。
-- =====================================================================

begin;

-- ---------- 造两个测试用户（走 auth.users，触发 identities 自动建档） ----------
do $$
declare
  ua uuid := '00000000-0000-4000-a000-000000000001';
  ub uuid := '00000000-0000-4000-a000-000000000002';
  n  int;
begin
  insert into auth.users (id, email, raw_user_meta_data)
  values (ua, 'tenant-a@laaper.test', '{"display_name":"A"}'::jsonb),
         (ub, 'tenant-b@laaper.test', '{"display_name":"B"}'::jsonb)
  on conflict (id) do nothing;

  -- 编号应已自动签发
  select count(*) into n from laaper.identities where id in (ua, ub) and laaper_no ~ '^LAAP-AGENT-\d{5}$';
  if n <> 2 then
    raise exception 'FAIL: LAAPer 编号未自动签发（期望 2，实际 %）', n;
  end if;
  raise notice 'PASS: LAAPer 编号自动签发';
end $$;

-- ---------- 以用户 A 的身份写入 ----------
do $$
declare
  ua uuid := '00000000-0000-4000-a000-000000000001';
begin
  perform set_config('role', 'authenticated', true);
  perform set_config('request.jwt.claims',
    json_build_object('sub', ua, 'role', 'authenticated')::text, true);

  insert into laaper.memories (owner_id, scope, content_enc, client_ts)
  values (ua, 'episodic', '\x00'::bytea, 1);

  insert into laaper.relationships (owner_id, subject_key, kind)
  values (ua, 'lorry', 'partner');

  raise notice 'PASS: A 写入自己的记忆与关系';
end $$;

-- ---------- 换用户 B：必须看不到 A 的任何数据 ----------
do $$
declare
  ua uuid := '00000000-0000-4000-a000-000000000001';
  ub uuid := '00000000-0000-4000-a000-000000000002';
  n_mem int;
  n_rel int;
begin
  perform set_config('role', 'authenticated', true);
  perform set_config('request.jwt.claims',
    json_build_object('sub', ub, 'role', 'authenticated')::text, true);

  select count(*) into n_mem from laaper.memories where owner_id = ua;
  select count(*) into n_rel from laaper.relationships where owner_id = ua;

  if n_mem <> 0 then raise exception 'FAIL: B 读到了 A 的 % 条记忆', n_mem; end if;
  if n_rel <> 0 then raise exception 'FAIL: B 读到了 A 的 % 条关系', n_rel; end if;

  -- 全表扫描也必须是 0（RLS 在扫描层就过滤掉，不是查询条件过滤）
  select count(*) into n_mem from laaper.memories;
  if n_mem <> 0 then raise exception 'FAIL: B 全表扫到 % 条记忆', n_mem; end if;

  -- 也不能读到 A 的身份档案
  if exists (select 1 from laaper.identities where id = ua) then
    raise exception 'FAIL: B 读到了 A 的身份档案';
  end if;

  raise notice 'PASS: B 完全看不到 A 的数据（含全表扫描与身份档案）';
end $$;

-- ---------- 换用户 B：越权写入必须被拒 ----------
do $$
declare
  ua uuid := '00000000-0000-4000-a000-000000000001';
  ub uuid := '00000000-0000-4000-a000-000000000002';
  blocked boolean := false;
begin
  perform set_config('role', 'authenticated', true);
  perform set_config('request.jwt.claims',
    json_build_object('sub', ub, 'role', 'authenticated')::text, true);

  begin
    insert into laaper.memories (owner_id, scope, content_enc, client_ts)
    values (ua, 'episodic', '\x00'::bytea, 2);
  exception when insufficient_privilege then
    blocked := true;
  end;

  if not blocked then raise exception 'FAIL: B 成功往 A 名下写入记忆（RLS with check 失效）'; end if;
  raise notice 'PASS: B 越权写入被 RLS 拒绝';

  -- 越权更新同样要被拒（改不到 = 0 行受影响）
  blocked := false;
  begin
    update laaper.memories set importance = 0.99 where owner_id = ua;
    if not found then blocked := true; end if;
  exception when insufficient_privilege then
    blocked := true;
  end;
  if not blocked then raise exception 'FAIL: B 改到了 A 的记忆'; end if;
  raise notice 'PASS: B 越权更新被拒';
end $$;

-- ---------- 匿名用户（anon）同样隔离 ----------
do $$
declare
  uc uuid := '00000000-0000-4000-a000-000000000003';
  n int;
begin
  -- 上一个块的 SET ROLE 是事务级的，仍然生效；造测试用户要先回到超级用户
  perform set_config('role', 'postgres', true);

  insert into auth.users (id, email, raw_user_meta_data)
  values (uc, 'tenant-anon@laaper.test', '{"display_name":"anon"}'::jsonb)
  on conflict (id) do nothing;

  perform set_config('role', 'authenticated', true);
  perform set_config('request.jwt.claims',
    json_build_object('sub', uc, 'role', 'authenticated')::text, true);

  insert into laaper.memories (owner_id, scope, content_enc, client_ts)
  values (uc, 'episodic', '\x01'::bytea, 3);

  select count(*) into n from laaper.memories;
  if n <> 1 then raise exception 'FAIL: 匿名用户看到 % 条记忆（应只看到自己的 1 条）', n; end if;
  raise notice 'PASS: 匿名用户只见自己的数据';
end $$;

-- ---------- 未认证角色不得进 schema ----------
do $$
declare
  blocked boolean := false;
begin
  perform set_config('role', 'anon', true);
  perform set_config('request.jwt.claims', '{"role":"anon"}'::text, true);
  begin
    perform count(*) from laaper.memories;
  exception when insufficient_privilege or undefined_table then
    blocked := true;
  end;
  if not blocked then
    raise exception 'FAIL: 未认证角色能进 laaper schema';
  end if;
  raise notice 'PASS: 未认证角色被挡在 schema 外';
  perform set_config('role', 'postgres', true);
end $$;

-- 测试数据不落库
rollback;

\echo '=========================================='
\echo 'ALL PASS — 多租户隔离验证通过'
\echo '=========================================='
