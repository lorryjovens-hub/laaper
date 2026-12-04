-- =====================================================================
-- Laaper · 迁移 0002：让 LAAPer 编号进入 user_metadata
--
-- 为什么需要：
--   0001 的触发器把编号写进 laaper.identities，但客户端登录后从 GoTrue
--   响应里只能拿到 user_metadata，拿不到 laaper_no。客户端若要显示编号，
--   就得再发一次 PostgREST 请求（还得先把这个 schema 暴露给 PostgREST）。
--   两种做法都可以，但「登录响应里直接带编号」更省事，也少一个失败点。
--
-- 做法：在同一个 AFTER INSERT 触发器里顺手回写 auth.users.raw_user_meta_data。
-- 注意：这是 AFTER INSERT 触发器里的 UPDATE，不会递归触发自己（只在 INSERT 上触发）。
-- =====================================================================

create or replace function laaper.on_auth_user_created()
returns trigger
language plpgsql
security definer
set search_path = laaper, public, auth
as $$
declare
  no text;
begin
  no := laaper.next_laaper_no();

  insert into laaper.identities (id, laaper_no, display_name)
  values (
    new.id,
    no,
    coalesce(new.raw_user_meta_data ->> 'display_name', split_part(coalesce(new.email, ''), '@', 1))
  )
  on conflict (id) do nothing;

  -- 把编号写进用户元数据：客户端登录后直接读 user_metadata.laaper_no
  update auth.users
     set raw_user_meta_data = coalesce(raw_user_meta_data, '{}'::jsonb) || jsonb_build_object('laaper_no', no)
   where id = new.id;

  return new;
end;
$$;

-- 给已经存在的用户补上编号（幂等）
do $$
declare
  r record;
begin
  for r in
    select u.id, i.laaper_no
      from auth.users u
      join laaper.identities i on i.id = u.id
     where coalesce(u.raw_user_meta_data ->> 'laaper_no', '') = ''
  loop
    update auth.users
       set raw_user_meta_data = coalesce(raw_user_meta_data, '{}'::jsonb)
                                || jsonb_build_object('laaper_no', r.laaper_no)
     where id = r.id;
  end loop;
end $$;
