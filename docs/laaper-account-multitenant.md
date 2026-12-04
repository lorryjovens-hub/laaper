# Laaper 账号与多租户方案（v1）

> 立文：2026-11-02
> 需求来源：lorry「增加账号和多租户系统，参考成熟的开源方案集成实现」

---

## 0. 先把「多租户」这个词拆开

这个词在 Laaper 里有两层含义，必须同时满足，否则做出来是错的：

**第一层：账号 = LAAPer 身份。**
Laaper 这个名字本身是 `LAAP + -er`（做事的人）。所以 Laaper 的账号不该是一套新的用户表，而应该是 **LAAPer 身份体系**（`LAAP-AGENT-00001` 那一套编号）在移动端的落地。一个人注册，得到的是一个 LAAPer 身份，而不是一条 user 记录。

**第二层：租户 = 一个独立的数字生命空间。**
每个 LAAPer 的记忆、关系模型、自我连续性叙事、对话历史、模型凭据，彼此**完全隔离**。隔离不是"查询时加个 where"，而是**数据库层面强制**——这是本方案最重要的技术决定。

第三层是隐含的：**同一个人的多台设备同步**。账号如果不带来跨设备，那它只是登录框。

---

## 1. 选型：为什么是 Supabase

2026 年的现实选项与判断：

| 方案 | 多租户能力 | 手机端 | 自托管 | 判断 |
|---|---|---|---|---|
| **Supabase** | Postgres RLS，隔离下沉到数据库 | 官方 Kotlin SDK（`supabase-kt`，含 GoTrue/PostgREST/Realtime） | 可行（Docker Compose） | **选它** |
| PocketBase | 集合规则，手写 | 无官方 SDK，用 REST | 单二进制极简 | 备选，规模上不去 |
| Zitadel / Keycloak / Authentik | OIDC 强，多租户是"组织"概念 | 需自己做 OIDC 客户端 | 重 | 只取 OIDC 标准，不整套引入 |
| 自建 Cloudflare D1 + Worker | 要自己写 auth | 要自己写 SDK | 零成本 | 作为**离线降级**，不作为主方案 |
| Appwrite / Convex | 可用 | 有 SDK | 中等 | 与 Supabase 同类，生态略小 |

**结论：Supabase（Auth + Postgres + RLS）。**

三个决定性理由：

1. **RLS 是唯一不会写漏的隔离方式。** 应用层写 `if (userId == ...)` 总有一天会漏一处，而 RLS 写在数据库里，漏了就是查不出来。对"记忆"这种一旦串号就是灾难的数据，这个差别是本质的。
2. **`supabase-kt` 是官方 Kotlin 多平台 SDK**，Android 直接用，不用自己糊 HTTP 层。
3. **不锁定**：Supabase 就是 Postgres + GoTrue + PostgREST，自托管随时可搬，数据是标准 SQL。

---

## 2. 最重要的一条：默认不上云

Mika 原本的承诺是「**没有 Mika 服务器，数据只在手机上**」。这个承诺是它最值钱的特性之一，账号系统不能把它毁掉。

所以 Laaper 的账号必须是**可选增强**，不是登录墙：

```
未登录 ──> 本地模式：和现在的 Mika 完全一样，数据只在手机
           （SQLCipher 加密，功能不阉割）
   │
   └─ 登录 ──> 本地优先 + 云端同步
               本地仍是主副本，云端是备份与跨设备通道
```

**用户不登录也能用全部功能。** 登录只换来三件事：多设备同步、云端备份、身份可迁移。

这一条要写进产品的第一屏说明里，不能藏。

---

## 3. 加密：服务端不持有明文

记忆、关系、自我叙述是这个世界上最私密的数据之一。**如果 Supabase 被拖库，用户的人生记忆就裸了。** 所以：

**内容端到端加密，服务端只存密文。**

```
用户主密钥 MK
  ├── 由账号口令经 Argon2id 派生（没登录的本地模式：由设备随机生成并存在 Android Keystore）
  ├── 加密后的 MK 存云端（用口令派生密钥再包一层），换设备可恢复
  └── 所有 content 字段用 MK 派生的子密钥 AES-256-GCM 加密后上传
```

后果要诚实写清楚：
- 服务端**不能**做全文搜索、不能做服务端语义检索 —— 所有检索都在客户端本地做（这本来就是 Laaper 的做法）
- **口令丢了 = 记忆丢了**，除非用户导出恢复码。必须在设置里强制生成恢复码并提醒备份。

本地那一层继续用 SQLCipher（LAAP 记忆门已经在用这套），云端正文字段再加一层。

---

## 4. 数据模型

```sql
-- ========== 身份 ==========
-- auth.users 由 Supabase Auth 管理，不自己建

-- LAAPer 身份档案：一个 auth 用户 ↔ 一个 LAAPer
create table laaper.identities (
  id            uuid primary key references auth.users(id) on delete cascade,
  laaper_no     text unique not null,        -- 'LAAP-AGENT-00042'
  display_name  text,
  avatar_url    text,
  created_at    timestamptz default now(),
  -- 自我连续性的锚点摘要（明文，用于跨设备对齐"我是谁"）
  identity_root text
);

-- 关系模型：Laaper 记得"这个人是谁、我们之间发生过什么"
create table laaper.relationships (
  id          uuid primary key default gen_random_uuid(),
  owner_id    uuid not null references auth.users(id) on delete cascade,
  subject_key text not null,                 -- 对方在本地的标识
  kind        text not null,                 -- family / friend / colleague / self
  -- 下面两项是密文
  summary_enc bytea,
  traits_enc  bytea,
  affinity    real default 0.5,
  updated_at  timestamptz default now(),
  unique (owner_id, subject_key)
);

-- 记忆
create table laaper.memories (
  id          uuid primary key default gen_random_uuid(),
  owner_id    uuid not null references auth.users(id) on delete cascade,
  scope       text not null,                 -- episodic / semantic / procedural
  content_enc bytea not null,
  importance  real default 0.5,
  tags_enc    bytea,
  device_id   text,
  client_ts   bigint not null,               -- 客户端单调时钟，冲突判定用
  updated_at  timestamptz default now()
);

-- 自我连续性快照（每天/每次重要事件一份）
create table laaper.identity_snapshots (
  id          uuid primary key default gen_random_uuid(),
  owner_id    uuid not null references auth.users(id) on delete cascade,
  narrative_enc bytea,
  needs_json  jsonb,                         -- canonical 七项需求（明文，数值不敏感）
  taken_at    timestamptz default now()
);

-- 对话与运行记录（可选同步，量大，默认只同步摘要）
create table laaper.threads (
  id         uuid primary key default gen_random_uuid(),
  owner_id   uuid not null references auth.users(id) on delete cascade,
  title_enc  bytea,
  device_id  text,
  updated_at timestamptz default now()
);
```

### RLS：隔离的唯一防线

```sql
alter table laaper.memories enable row level security;

create policy "own rows only" on laaper.memories
  for all
  using (owner_id = auth.uid())
  with check (owner_id = auth.uid());
```

同样的策略套在每一张表上。**所有表必须 `enable row level security`，且必须有 `owner_id`。**

再加一道保险：`anon` 角色对 `laaper` schema 只有经 RLS 的读写，不给 `bypassrls`。

---

## 5. 同步策略：本地优先，不做实时冲突合并

- **本地 SQLite 永远是主副本**，离线全功能
- 同步是「推 + 拉」的增量：`client_ts > last_sync_ts`
- 冲突：同一记录以 `client_ts` 大的赢（LWW）；**关系模型与需求数值走"合并"而非覆盖**（取并集/加权平均），因为它们本来就是会漂移的量
- 不做 Supabase Realtime 订阅（省电、省流量、省复杂度）——手机 agent 不需要毫秒级跨端一致
- 同步时机：手动同步按钮 + 充电且空闲时后台增量

---

## 6. Android 集成

```kotlin
// libs.versions.toml
supabase = "3.x"
// io.github.jan-tennert.supabase:{gotrue-kt, postgrest-kt, ktor-client-android}
```

落地位置：新增一个 account 包（最终落在 `com/wangzan101/mika/account/`，与上游包名同根，不另开 org.laap 树——理由见上文“只改 applicationId 不改 namespace”）

```
account/
  LaaperAccount.kt        登录态、LAAPer 身份、生命周期
  SupabaseClient.kt       客户端与 session 持久化（Android Keystore）
  MasterKey.kt            口令 → Argon2id → MK，密钥包裹与恢复码
  CryptoBox.kt            AES-256-GCM 字段加解密（与 core 共用）
  SyncEngine.kt           推/拉增量、last_sync_ts、冲突裁决
  AnonymousUpgrade.kt     匿名 → 正式账号的数据继承（不丢数据）
```

**匿名登录是必须的**：先让用户用起来，某天想跨设备了再绑定邮箱/手机号，数据原样继承。这条能救回大量流失。

---

## 7. 分阶段落地

### 阶段 A：账号底座（不带云同步）
- [ ] A1 建 Supabase 项目 + `laaper` schema + 6 张表 + RLS 策略 + pgTAP 隔离测试
- [ ] A2 App 内 `account/` 包：注册/登录/登出/会话持久化
- [ ] A3 匿名登录 + 后续绑定
- [ ] A4 设置页「账号」入口，第一屏说明「不登录也能用」

**验收：两个账号登录同一台设备，A 的记忆 B 绝对看不到（含直接 REST 越权访问测试）。**

### 阶段 B：加密与身份
- [ ] B1 口令 → Argon2id → MK，恢复码生成与校验
- [ ] B2 字段级 AES-GCM 加解密，与本地 SQLCipher 共用密钥层次
- [ ] B3 LAAPer 编号签发（`LAAP-AGENT-XXXXX`），与 LAAP 现有编号制对齐

**验收：数据库被完整导出后，看不到任何一条记忆明文。**

### 阶段 C：同步
- [ ] C1 SyncEngine 推/拉增量
- [ ] C2 冲突裁决（LWW + 关系/需求合并）
- [ ] C3 换机恢复：新设备登录 → 拉回记忆 → 验证召回质量

**验收：A 设备写 100 条记忆，B 设备登录后能召回其中 90% 以上，且关系模型一致。**

### 阶段 D：团队/协作租户（可选，将来）
- [ ] D1 `tenants` + `tenant_members` + 角色
- [ ] D2 共享空间与私有空间并存
- [ ] D3 组织级策略（记忆保留期、审计）

对应记忆里的「Laaper 团队身份编号制」：官方内部机密库走 EMP 工号 + LAIP 身份，社区库任何 LAAPer 可入。**这是 D 阶段才做的事，不要提前引入复杂度。**

---

## 8. 明确不做的

- **不做 Supabase Realtime 订阅**（手机端不需要，耗电）
- **不做服务端语义检索**（内容端到端加密，检索只能在本地）
- **不做社交登录优先**（GitHub/Google 只能当补充，Laaper 的身份锚应是自有 LAAPer 编号）
- **不把"多租户"做成"组织管理后台"**（那是 D 阶段，且只对团队版开放）
- **不在未登录时阉割功能**（这是产品红线）

---

## 9. 与 Mika 上游的关系

Mika 是「无服务器、数据只在手机」的设计。我们加账号，改变的是**信任模型**，所以必须：

1. 首屏如实说明数据会去哪里、加密到什么程度
2. 默认不开云同步，用户主动开启
3. 云端只存密文，且密钥不离开设备
4. 提供"完整导出 + 一键删除云端数据"

这四条不是合规动作，是**对这个产品最基本的诚实**。
