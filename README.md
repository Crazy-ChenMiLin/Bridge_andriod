# AnkiDroid MCP Bridge

一个安装在 Android 手机上的本地 MCP Server APK，让 RakaHub 等支持 Streamable HTTP 的 MCP Client 通过本机 localhost 调用 MCP 工具，使用 AnkiDroid ContentProvider API 安全地创建、查询和管理卡片。

## 这个项目解决什么问题

传统方式在手机上向 AnkiDroid 添加卡片需要：
- 电脑常驻（通过 AnkiConnect）
- Windows/Linux 服务器
- Termux 环境
- ADB 调试

**AnkiDroid MCP Bridge** 实现纯手机方案：
- ✅ 不需要电脑常驻
- ✅ 不需要服务器
- ✅ 不需要 Termux
- ✅ 不需要 ADB
- ✅ 不使用无障碍模拟点击
- ✅ 不直接读写 AnkiDroid 数据库
- ✅ 不在 APK 中调用大模型 API

## 架构图

```
RakaHub (MCP Client)
    │
    │ Streamable HTTP MCP
    │ Authorization: Bearer 1356
    ▼
http://127.0.0.1:8766/mcp
    │
    ▼
AnkiDroid MCP Bridge APK
    │  ┌──────────────────────┐
    │  │  Ktor HTTP Server    │
    │  │  (127.0.0.1:8766)    │
    │  │  ┌────────────────┐  │
    │  │  │ MCP Protocol   │  │
    │  │  │ Handler        │  │
    │  │  │ (JSON-RPC 2.0) │  │
    │  │  └───────┬────────┘  │
    │  │          ▼           │
    │  │  ┌────────────────┐  │
    │  │  │ Tool Registry  │  │
    │  │  │ (52 tools)     │  │
    │  │  └───────┬────────┘  │
    │  └──────────┼───────────┘
    │             ▼
    │  ┌──────────────────────┐
    │  │ SafeAnkiRepository   │
    │  │ history/undo/trash   │
    │  └──────────┬───────────┘
    │             ▼
    │  ┌──────────────────────┐
    │  │ AnkiDroidRepository  │
    │  │ (ContentProvider)    │
    │  └──────────┬───────────┘
    │             │
    ▼             ▼
AnkiDroid ContentProvider
(com.ichi2.anki.flashcards)
```

## 更新日志

### v0.3.0 — 操作记录、撤销、回收站与批量确认

- **统一操作记录**：添加、字段编辑、标签修改、移动和删除均写入应用私有历史；普通历史保留最近 100 条，仍在回收区的有效记录会额外保留；记录列表不返回卡片正文。
- **撤销最近操作**：`undo_last_operation` 可恢复最近一次可逆的添加、字段编辑、标签修改、卡片移动或回收操作，执行前会先返回预览。
- **安全删除**：`delete_notes` / `deleteNotes` 默认把笔记的全部卡片移入 `MCP::Trash`，保留原牌组、原标签与暂停状态；撤销后精确恢复。
- **永久删除隔离**：`permanently_delete_notes` 只接受由本桥接真实移入回收区且仍在回收区的笔记，必须二次确认，成功后不可撤销。
- **批量确认**：批量添加、批量标签、批量移动与批量暂停首次调用只返回影响数量和目标；AI 必须展示预览、等待用户明确确认，再用一次性 Token 执行。参数变化、Token 过期或重复使用都会被拒绝。
- **防绕过**：`multi` 仅允许读取操作，修改操作必须直接调用对应工具完成预览与确认。

### v0.2.3 — 使用固定本机 Token 并移除旧刷新入口

本应用仅供个人在同一台手机上通过 localhost 使用，MCP Server 只监听 127.0.0.1。为避免随机 Token 在 App 重启、服务重启或重新安装后变化导致 RakaHub 需要重新配置，Token 固定为 `1356`：

- **固定 Token**：`Authorization: Bearer 1356`，不再随机生成、不再刷新、不再持久化动态 Token。
- **移除旧刷新入口**：App 内不再提供运行时刷新 Token 的功能；升级、重启、重新安装后 Token 保持不变。
- **清理旧数据**：启动时清除旧版本 `ankimcpbridge_token` SharedPreferences 中的随机 Token 数据。
- **鉴权不变**：`/mcp` 仍需要 `Authorization` 请求头，错误/缺失仍返回 HTTP 401；`/health` 仍无需鉴权。
- **UI 简化**：首页 Token 卡片直接显示 `1356`，提供“复制到 RakaHub”和“复制 MCP 地址”两个按钮。

> 适用范围：该固定 Token 方案仅适用于本机 `127.0.0.1` 个人调试场景，服务不会监听 `0.0.0.0` 或公网地址。

### v0.2.2 — 修复 Agent 写入时牌组参数为空的问题

修复 Agent 在写入时把 `deck` 传空的典型场景（先调 `ensure_deck`，再调 `add_notes` 时沿用空 deck，误以为会“继承”当前牌组）。MCP 工具本身无状态，`ensure_deck` 不会为后续调用保留“当前牌组”：

- **空 deck 明确报错**：`add_note` / `add_notes` / `add_basic_note` / `add_basic_notes` 读取 `deck` 后 `trim()`，若为空（或只含空白字符）立即返回业务错误 `DECK_NAME_EMPTY`（之前会误落到 `INTERNAL_ERROR` 或 `INVALID_NOTE_TYPE_ID`）。
- **JSON Schema 强化**：4 个写入工具的 `deck` 参数均增加 `minLength: 1`，客户端可在发请求前校验。
- **工具描述澄清无状态语义**：`add_note` / `add_notes` / `ensure_deck` 的描述明确“每次写入都必须在参数里显式给出 deck”“推荐流程：list_note_types → get_note_type → add_note/add_notes”，`add_*` 会自动确保牌组存在，多数情况无需先调 `ensure_deck`。
- **返回结果新增牌组信息**：`add_note` / `add_notes` 的返回新增 `deckId` 与 `deckCreated`（true=本次新建牌组，false=复用已有），便于 Agent 确认落点。
- **诊断日志**：4 个写入路径增加“请求参数摘要”日志（仅含 deck 名、noteTypeId、笔记数量，**不含字段内容 / 标签 / Token**）。

> 边界保持不变：`DECK_NAME_EMPTY` 是业务错误（`isError=true`），不改变“牌组会自动创建”的语义——只要在参数里给出非空 `deck`，写入仍会自动建组；本地刷新通知仍非 AnkiWeb 云同步。

### v0.2.1 — 通用批量写入稳定性修复

修复 v0.2.0 通用批量写入（`add_notes`）中的结果统计、混合笔记类型处理、持久化误判与错误返回问题：

- **`failed` 统一定义**：`failed = requested - succeeded`（不再用 `submitted - inserted`）。这样能正确覆盖“全部在预校验阶段失败”的情况（`submitted=0` 但 `failed=requested`）。
- **混合 `noteTypeId` 按模型分组**：`add_notes` 现在先按 `noteTypeId` 分组，再逐个模型单独 `bulkInsert`，并把卡片**只移动到各模型实际插入成功的数量**（修正了“部分插入时误移写入前旧卡片”的问题）。
- **批量持久化验证修正**：回读验证改为按模型检查“实际读回数量 ≥ 实际插入数量”，不再依赖全局总插入数或计划数（best-effort）。
- **`isError` 判定统一**：`failed > 0` / 存在任意错误（含预校验）/ 写入成功但持久化失败 → `isError=true`；**仅 `refreshNotified=false`（本地刷新是 best-effort）不单独判错**。
- **`cardTemplateCount` 不再误用字段数**：无法读取 `NUM_CARDS` 时返回 `0`（表示“不可用/未知”），详细信息由 `get_note_type` 获取。
- **未知 `noteTypeId` 明确报错**：`add_note` / `get_note_type` 查不到类型时统一返回业务错误 `NOTE_TYPE_NOT_FOUND`（不再静默返回 `success=false`）。
- 真实实现与 Fake 测试实现共用同一组纯函数（`calculateBatchFailed` / `executeBatchInsert` / `checkBatchPersisted` / `shouldMarkBatchToolError`），避免“测试通过但真实逻辑仍错”的语义漂移。

> 边界保持不变：`refreshNotified` 不是 AnkiWeb 云同步；批量 `bulkInsert` 不返回单个 noteId；批量持久化验证属于 best-effort 验证，不声称逐条 noteId 精确验证。

### v0.2.0 — 通用笔记类型与写入闭环

- 新增 9 个 MCP 工具中的 4 个通用工具：`list_note_types` / `get_note_type` / `add_note` / `add_notes`；
- 任意笔记类型字段映射、单张回读验证、`notifyChange` 本地刷新；
- 旧 `add_basic_note` / `add_basic_notes` 保留并复用通用写入链路。

## 安装

### 1. 安装 AnkiDroid

从 Google Play 或 [AnkiDroid 官网](https://github.com/ankidroid/Anki-Android/releases) 安装 AnkiDroid。

> 本应用通过 AnkiDroid 官方 `com.ichi2.anki.flashcards` ContentProvider API 交互，
> 该 API 在 AnkiDroid 2.x 各版本中保持稳定。下列版本组合经代码层面核对可行，
> 实际联调请以「手动测试清单」(`docs/manual-test-checklist.md`) 为准。

#### 兼容性参考表

| 项目 | 要求 / 说明 |
|------|-------------|
| AnkiDroid | 2.16+（需开启「设置 → 高级 → 允许 API 访问」） |
| Android 系统 | 8.0（API 26）及以上 |
| MCP 客户端 | 支持 Streamable HTTP（如 RakaHub），与本机同进程/同设备 |
| 传输 | 仅 `http://127.0.0.1`（localhost），不支持 `https`、不支持 `0.0.0.0` |
| 最低应用版本 | v0.3.0 |

### 2. 安装本 APK

下载 `app-debug.apk` 或从 GitHub Actions Artifact 下载，在手机上安装。

### 3. 授予 AnkiDroid 权限

1. 打开本 App
2. 点击「授权 AnkiDroid」按钮，将跳转到 AnkiDroid
3. 在 AnkiDroid 中：设置 → 高级 → 允许 API 访问
4. 返回本 App，点击「刷新」确认权限状态

### 4. 启动 MCP 服务

1. 在本 App 首页点击「启动服务」
2. 服务将在 `127.0.0.1:8766` 上运行
3. 状态栏会显示常驻通知

## 在 RakaHub 中配置

| 配置项 | 值 |
|--------|-----|
| 名称 | AnkiDroid MCP |
| 传输类型 | Streamable HTTP |
| 服务器地址 | `http://127.0.0.1:8766/mcp` |

**自定义请求头**：

| 名称 | 值 |
|------|------|
| Authorization | `Bearer 1356` |

> **不需要手动输入 `Bearer` / 空格 / 横杠。** App 首页“复制到 RakaHub”按钮会一次性把
> `Bearer 1356` 拼好并写入剪贴板，你只需要在 RakaHub 的「请求头值」里长按粘贴即可。
> Token 固定为 `1356`，不会因 App 重启、服务重启或重新安装而变化，RakaHub 只需配置一次。

## 测试提示词

### 提示词 1：状态检查

```
调用 bridge_status，告诉我 AnkiDroid 和 MCP 服务是否正常，不要修改任何卡片。
```

### 提示词 2：读取牌组

```
读取我的 AnkiDroid 牌组列表，不要创建或修改任何内容。
```

### 提示词 3：批量制卡

```
把下面内容拆分成 5 张简洁的问答卡，调用 add_basic_notes，一次性写入「Java面试」牌组。
添加前先向我展示卡片内容，得到确认后再写入。

[你的内容]
```

### 提示词 4：按任意笔记类型写入

```
先调用 list_note_types 看我有哪些笔记类型；如果用户提到的知识点适合「MCP 面试题」，
就调用 get_note_type 拿到字段名，生成 fields 后展示给我确认，确认后再调用 add_note 写入。
不要在我未确认前写入。
```

## MCP 工具

共 52 个工具：13 个安卓版原生工具，以及 39 个可由 AnkiDroid 公开 API 真实实现的 PC/AnkiConnect 兼容别名。无法可靠实现的 PC 能力不会伪装成功。

| 工具名 | 功能 |
|--------|------|
| `bridge_status` | 获取服务状态和 AnkiDroid 连接状态 |
| `list_decks` | 列出所有牌组 |
| `ensure_deck` | 确保牌组存在（自动创建） |
| `add_basic_note` | 添加单张 Basic 卡片（Front/Back） |
| `add_basic_notes` | 批量添加 Basic 卡片（最多 100 张）；首次调用返回预览，确认后逐条写入并返回可验证的 note ID |
| `list_note_types` | 列出本机全部笔记类型（Note Type / Model），含 ID、名称、有序字段、类型（normal/cloze/unknown）与卡片模板数量 |
| `get_note_type` | 获取指定 `noteTypeId` 的完整详情：有序字段、类型、CSS（可能为空）、卡片模板（正面/背面，可能为空列表） |
| `add_note` | 按指定 `noteTypeId` 写入一张**任意字段**笔记；`deck` 不可为空（空值返回 `DECK_NAME_EMPTY`），不存在时自动创建；字段名需与 `list_note_types`/`get_note_type` 一致；未知字段/全空会被拒绝；写入后回读验证持久化并通知 AnkiDroid 本地刷新；返回含 `deckId`/`deckCreated` |
| `add_notes` | 批量按任意笔记类型写入（最多 100 张）；首次调用返回影响数量和目标牌组，确认后逐条写入、回读验证并返回 note ID |
| `delete_notes` | 预览后把指定笔记移入 `MCP::Trash`；不是永久删除，原牌组、标签和暂停状态可恢复 |
| `list_operations` | 列出最近操作的类型、状态、影响数量和 ID，不返回卡片正文 |
| `undo_last_operation` | 预览并撤销最近一次可逆操作 |
| `permanently_delete_notes` | 对已由本桥接移入回收区的笔记执行永久删除；需再次确认且不可撤销 |

> **旧工具保留**：`add_basic_note` / `add_basic_notes` 继续可用，内部已复用通用写入链路（写入 / 卡片移组 / 回读验证 / 刷新通知）。

### 通用写入返回字段（add_note / add_notes）

| 字段 | 含义 |
|------|------|
| `success` | 单张：是否写入成功；批量：整体是否进入批量插入 |
| `noteId` / `noteIds` | 单张成功返回一个 noteId；批量返回每条真实写入且通过回读验证的 noteId |
| `persisted` | 写入后回读验证是否成功（数据已落库可读回）。`persisted=false` 表示写入未通过验证 |
| `refreshNotified` | 是否已发送本地数据变更通知（`ContentResolver.notifyChange`）。**不代表 AnkiWeb 云同步** |
| `failed` / `errors` | 批量：失败数与每条失败的原始下标 `index` + 错误码 `code` |
| `deckId` | 本次写入实际使用的牌组 ID（由 `ensureDeck` 返回） |
| `deckCreated` | 该牌组是否为本次写入**新创建**（true=新建，false=复用已有） |
| `DECK_NAME_EMPTY` | `deck` 为空或只含空白字符时返回的业务错误（`isError=true`）；给出非空 `deck` 即可自动创建牌组 |

### 字段映射规则（add_note / add_notes）

- 实际写入顺序**严格按笔记类型的字段顺序**生成，与请求 `fields` 的 Map 遍历顺序无关；
- 未提供的合法字段写入空字符串；
- 请求中出现**不存在的字段会被拒绝**（返回业务错误 `FIELD_NOT_FOUND`，`isError=true`）；
- 至少有一个非空字段，否则拒绝（`NO_VALID_FIELD`）；
- 字段名匹配优先严格匹配，其次忽略大小写；忽略大小写后一个字段匹配到多个输入键会报歧义（`AMBIGUOUS_FIELD`）；
- Cloze 类型**不强制** Front/Back 规则，底层不会擅自修改用户内容。

## 推荐 Agent 流程（通用写入）

在不知道字段结构时，**不要**直接调用 `add_note`。推荐流程：

1. 调用 `list_note_types`，展示可用笔记类型；
2. 根据用户需求挑选合适的 `noteTypeId`；
3. 调用 `get_note_type` 获取该类型的**有序字段名**；
4. 依据字段名生成 `fields`（键名必须与返回一致）；
5. **写入前向用户展示卡片内容**，获得确认；
6. 用户确认后调用 `add_note`（单张）或 `add_notes`（批量）；
7. 检查返回中的 `persisted` 与 `refreshNotified`：
   - `persisted=true`：数据已确认落库；
   - `refreshNotified=true`：已通知 AnkiDroid 刷新（本地刷新，见下）。

## 关于「同步」的边界

本应用 v0.2.1 的写入闭环包含两步：

1. **确认数据已保存**：写入后通过 ContentProvider 回读验证（`persisted`）；
2. **本地刷新通知**：通过 `ContentResolver.notifyChange` 通知 AnkiDroid 数据变化。

这两步属于**本地刷新通知，不是 AnkiWeb 云同步**。本应用：

- ❌ 不实现 `sync_ankiweb`；
- ❌ 不使用无障碍模拟点击 AnkiDroid 的同步按钮；
- ❌ 不调用未公开或不稳定的私有同步 API；
- ❌ 不直接读写 AnkiDroid 私有数据库。

AnkiWeb 云同步仍由 **AnkiDroid 自身的自动同步或手动同步**负责。Bridge 只负责本地写入与刷新通知；`refreshNotified=true` 仅代表已发送数据变更通知，不保证所有 AnkiDroid 版本当前页面立即刷新。

## 预置笔记类型（手动创建）

本应用仅依赖本地 `com.ichi2.anki.FlashCardsContract` 副本。其公开 API 支持创建「带自定义字段的笔记类型」（写入 `NAME` + `FIELD_NAMES`），**但不支持**创建自定义卡片模板（正面/背面 HTML）或 CSS。因此本应用**不会自动创建**预置模板，也不会操作私有数据库绕过该限制。

你可以在 AnkiDroid 中手动创建以下 4 个笔记类型（字段顺序需与下表一致，否则 `add_note` 会按实际字段名映射）：

| 预置键 | 建议名称 | 有序字段 |
|--------|----------|----------|
| `general` | MCP 通用问答 | 问题、答案、补充、来源 |
| `interview` | MCP 面试题 | 问题、简答、详细回答、案例、追问、来源 |
| `algorithm` | MCP 算法题 | 题目、核心思路、复杂度、Java代码、易错点、来源 |
| `troubleshooting` | MCP 错误排查 | 现象、根因、排查过程、解决方案、预防 |

> 即使不创建这些预置类型，`add_note` / `add_notes` 也完全支持你在 AnkiDroid 中**自行创建**的任意笔记类型——只要先 `list_note_types` 拿到 `noteTypeId` 与字段名即可。

代码定义见 `app/src/main/java/xyz/chenmilin/ankimcpbridge/anki/PresetNoteTypes.kt`（含建议的正面/背面模板，仅作文档与手动创建参考）。

## 批量操作与确认

批量写入现在走已经过真机验证的单条 ContentProvider 写入路径，由服务端串行组成一批。这样每条都能拿到 noteId、回读确认持久化并精确落入目标牌组；整批也会形成一条可撤销的操作记录。

所有批量修改遵循两步流程：

1. 首次调用返回 `status=preview`、`affectedCount`、`target`、`confirmationToken`，此时不会修改 AnkiDroid。
2. AI 把预览展示给用户并等待明确确认，再用完全相同的参数附带该 Token 调用一次。Token 仅可使用一次，10 分钟后过期；参数改变必须重新预览。

返回结构示例：

```json
{
  "status": "preview",
  "requiresUserConfirmation": true,
  "affectedCount": 10,
  "target": "Java面试",
  "confirmationToken": "..."
}
```

确认执行后的批量写入结果包含 `requested/submitted/succeeded/failed`、真实 `noteIds`、`persisted` 与逐项错误下标。若中途失败，PC 兼容 `addNotes` 会回滚本批次已写入的笔记；原生批量接口会准确报告成功项，并可通过操作记录撤销。

## 删除与回退

- `delete_notes` / `deleteNotes` 永远先预览，确认后只移入 `MCP::Trash`，不会直接永久删除。
- 回收时会附加内部标记标签；原标签和暂停状态不变。`undo_last_operation` 会去掉内部标记并恢复每张卡片原来的牌组。
- `permanently_delete_notes` 只有在操作历史能证明该笔记由本桥接回收、且其全部卡片仍位于 `MCP::Trash` 时才允许执行。
- 操作历史保存在应用私有目录；工具最多展示最近 100 条，仍用于验证回收区的记录不会被普通历史清理。清除应用数据或卸载应用会清除历史，因此也会失去对应撤销依据。

## 权限模型

本应用通过 AnkiDroid 官方 `com.ichi2.anki.flashcards` ContentProvider API 交互。
`AndroidManifest.xml` 中已声明权限：

```xml
<uses-permission android:name="com.ichi2.anki.permission.READ_WRITE_DATABASE" />
```

`hasPermission()` 使用正式的 `Context.checkPermission(..., Process.myPid(), Process.myUid())`
校验本应用是否持有该权限。若未授权，请在 AnkiDroid 中开启「设置 → 高级 → 允许 API 访问」，
再于本应用点击「刷新」。

## 发布与签名

Release 工作流（`.github/workflows/release.yml`）在推送 `v*` tag 时触发，产出两个 APK：

- `AnkiDroid-MCP-Bridge-<TAG>-debug.apk`（未签名 debug）
- `AnkiDroid-MCP-Bridge-<TAG>-release.apk`（若提供签名密钥则签名）

版本号由 tag 驱动：`v0.2.0` → `versionName="0.2.0"`、`versionCode=200`
（计算规则 `major*10000 + minor*100 + patch`），无需手动修改 `build.gradle.kts`。

如需产出**签名**的 release APK，在仓库 `Settings → Secrets` 配置以下四个密钥：

| Secret | 说明 |
|--------|------|
| `ANDROID_KEYSTORE_BASE64` | 签名密钥库（JKS）的 Base64 编码 |
| `ANDROID_KEYSTORE_PASSWORD` | 密钥库密码 |
| `ANDROID_KEY_ALIAS` | 密钥别名 |
| `ANDROID_KEY_PASSWORD` | 密钥密码 |

未配置时，release 构建仍会执行但产出**未签名** APK。

## 故障排查

### Connection refused
- 确认已点击「启动服务」
- 检查端口是否正确（默认 8766）
- 查看通知栏是否有「Anki MCP 服务正在运行」

### 401 Unauthorized
- 确认已复制正确的 Token
- Token 固定为 `1356`，不会过期或自动变化
- 请求头格式：`Authorization: Bearer 1356`

### AnkiDroid 未安装
- 从 Google Play 安装 AnkiDroid
- 确认包名为 `com.ichi2.anki`

### 权限不足
- 在 AnkiDroid 设置中启用 API 访问
- 返回本 App 点击「刷新」

### 端口被占用
- 在 App 中修改端口号（服务停止时可修改）
- 检查是否有其他应用占用该端口

### RakaHub 无法访问 HTTP
- RakaHub 必须运行在同一台手机上
- 确认地址为 `http://127.0.0.1:8766/mcp`（不是 `https`）

### App 进入后台后服务停止
- 前台服务通过常驻通知保持运行
- 在系统设置中关闭电池优化对本 App 的限制
- 不同手机品牌的后台管理策略不同，详见下文

### 手机系统杀后台
- **华为/荣耀**：设置 → 应用 → 应用启动管理 → 手动管理（允许自启动、关联启动、后台活动）
- **小米/Redmi**：设置 → 应用设置 → 授权管理 → 自启动管理 → 允许
- **OPPO/一加**：设置 → 电池 → 应用耗电管理 → 不优化
- **vivo/iQOO**：设置 → 电池 → 后台高耗电 → 允许
- **三星**：设置 → 设备维护 → 电池 → 不监控的应用 → 添加
- **原生 Android**：设置 → 应用 → 电池 → 不限制

### 牌组创建失败
- 确认 AnkiDroid API 权限已授予
- 牌组名称不要超过 200 字符

### 找不到 Basic 模型
- 在 AnkiDroid 中确认存在包含 Front 和 Back 字段的基础笔记类型
- 或让 App 自动创建 "MCP Basic" 模型

## 安全说明

- ⚠️ 服务**仅监听 localhost (127.0.0.1)**，不可从其他设备访问
- ⚠️ **不要**修改为 `0.0.0.0`
- ⚠️ **不要**将端口暴露到公网
- ⚠️ **不要把 Token 发给别人**
- ⚠️ 本服务**仅用于本机 localhost 通信**，不实现 TLS
- ⚠️ Token 存储在应用私有目录中

## 构建

```bash
# 设置 Android SDK
export ANDROID_HOME=/path/to/android/sdk

# 构建 Debug APK
./gradlew assembleDebug

# 运行测试
./gradlew testDebugUnitTest

# 运行 Lint
./gradlew lint

# APK 输出路径
# app/build/outputs/apk/debug/app-debug.apk
```

## 技术栈

- Kotlin + Gradle Kotlin DSL
- Jetpack Compose (Material 3)
- Ktor Server (Netty)
- Kotlin Coroutines
- Android Foreground Service
- AnkiDroid ContentProvider API
- JUnit 4

## 许可证

Apache-2.0
