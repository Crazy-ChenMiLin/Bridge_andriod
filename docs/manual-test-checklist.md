# 手动测试清单（Manual Test Checklist）

本清单用于真机/模拟器上验证 `AnkiDroid MCP Bridge` 的端到端行为。
单元测试（`app/src/test`）覆盖协议与仓库逻辑，但以下项目需要与 **真实 AnkiDroid** 联调。

> 测试前准备：
> 1. 安装 AnkiDroid 并至少打开一次（生成数据库）。
> 2. 在 AnkiDroid 中开启「设置 → 高级 → 允许 API 访问」。
> 3. 安装本应用 Debug/Release APK，打开后点击「启动服务」。
> 4. 确认首页显示「固定调试 Token」为 `1356`，端口默认为 8766。

---

## A. 应用基础

- [ ] 应用首页正常显示，无崩溃。
- [ ] 「固定调试 Token」严格显示 `1356`。
- [ ] UI 中不存在任何 Token 刷新按钮或隐藏入口。
- [ ] 点击「复制到 RakaHub」后，剪贴板内容严格等于 `Bearer 1356`，不含换行、前后空格、引号、冒号或 `Authorization:`。
- [ ] 状态显示 `AnkiDroid 已安装 = true`、`权限已授权 = true`。
- [ ] 点击「启动服务」后，状态栏出现常驻通知。
- [ ] 点击通知的「停止」或首页「停止服务」后，通知消失，服务停止。

## B. 健康检查（`GET /health`，无需 Token）

- [ ] `curl http://127.0.0.1:8766/health` 返回
      `{"status":"ok","service":"ankidroid-mcp-bridge","version":"<当前 APK 版本>"}`。

## C. MCP 协议（`POST /mcp`，需 `Authorization: Bearer 1356`）

可用 `python3 scripts/smoke_test.py` 或 `curl` 验证。未授权访问应返回 401。

- [ ] `initialize`：返回 `protocolVersion=2024-11-05`、`capabilities.tools`、`serverInfo.version=0.3.0`。
- [ ] `tools/list`：**无需先 initialize** 即可返回 52 个工具，并包含 `delete_notes`、`list_operations`、`undo_last_operation`、`permanently_delete_notes`。
- [ ] `bridge_status`：返回 `serverRunning=true`、端口、版本信息（`version` 与 `appVersion` 均为 `BuildConfig.VERSION_NAME`，另有 `apiHostSpecVersion`）。
- [ ] `list_decks`：返回当前 AnkiDroid 牌组列表（含数量）。
- [ ] `ensure_deck`：传入不存在的牌组名 → 创建成功（`created=true`）；再次传入同名 → 返回已有牌组（`created=false`）。
- [ ] `add_basic_note`：成功写入一张卡片，返回 `success=true` 与 `noteId`；在 AnkiDroid 中可见该卡片位于目标牌组。

## D. 业务错误（应返回 `isError=true` 的工具结果，而非 JSON-RPC error）

- [ ] `add_basic_note` 传入空白 `front` → 结果 `isError=true`，`code=INVALID_FRONT`。
- [ ] `add_basic_notes` 传入空 `notes` 数组 → 结果 `isError=true`。
- [ ] `add_basic_notes` 单次超过 100 张 → 结果 `isError=true`，`code=BATCH_TOO_LARGE`。
- [ ] 关闭 AnkiDroid 的「允许 API 访问」后调用 `add_basic_note` → 结果 `isError=true`，`code=ANKI_PERMISSION_DENIED`。
- [ ] 卸载 AnkiDroid 后调用 `add_basic_note` → 结果 `isError=true`，`code=ANKIDROID_NOT_INSTALLED`。

## E. 批量添加与错误索引映射

- [ ] 首次调用 `add_basic_notes` / `add_notes` 只返回 `status=preview`、`affectedCount`、`target` 与 `confirmationToken`，AnkiDroid 数量不变。
- [ ] 修改参数后携带旧 Token → `isError=true`、`code=CONFIRMATION_INVALID`，数据不变。
- [ ] 用原参数和 Token 再调用 → 执行成功；同一个 Token 第三次调用会被拒绝。
- [ ] `add_basic_notes` 传入 3 张：第 1 张正常、第 2 张 `front` 为空、第 3 张正常。
      - `requested=3`、`submitted=2`、`succeeded=2`、`failed=1`。
      - `errors[0].index == 1`（指向原始第 2 张），`errors[0].code == INVALID_FRONT`。
      - `noteIds` 含 2 个可查询 ID、`noteIdsAvailable=true`。
      - AnkiDroid 中实际新增 2 张卡片，均精确位于目标牌组。
- [ ] 全部成功时：结果 `isError=false`，`submitted == succeeded == 请求数`，`noteIdsAvailable=true`，所有 ID 均能由 `notesInfo` 查到。
- [ ] 批量 `addTags`、`changeDeck`、`suspend` 在影响 2 条以上时同样先预览；单条修改直接执行。
- [ ] `multi` 中包含任意修改 action 会被拒绝，不能绕过确认。

## F. 回收站、操作记录与撤销

- [ ] 创建一张带标签的卡片并暂停，记录原牌组、标签和暂停状态。
- [ ] 调用 `delete_notes`：首次仅预览；确认后笔记仍可由 `notesInfo` 查到，全部卡片位于 `MCP::Trash`，原标签和暂停状态仍保留。
- [ ] `list_operations` 能看到 `trash` 记录，且不包含 Front/Back 等正文。
- [ ] `undo_last_operation` 首次返回待撤销操作的 ID、类型与影响数量；确认后恢复原牌组、原标签和暂停状态。
- [ ] 未进入回收区的笔记调用 `permanently_delete_notes` 会被拒绝。
- [ ] 手工移动到 `MCP::Trash` 并伪造 `mcp-trash::...` 标签仍会被拒绝；必须存在真实、完整的回收操作记录。
- [ ] 已安全回收的笔记经第二次确认后可永久删除，随后 `notesInfo` 查不到，且该操作不可撤销。
- [ ] 添加、字段编辑、标签修改、移动、回收分别执行一次，`list_operations` 均有对应记录。

## G. 测试脚本（add_test_note.py）

- [ ] 默认（无 `--confirm`）仅打印请求体，**不写入**任何卡片（预览模式）。
- [ ] `python3 scripts/add_test_note.py --confirm`（需先 `export ANKI_MCP_TOKEN=...`）→ 真正写入 1 张测试卡片，返回 `success=true` 与 `noteId`；AnkiDroid 中可见该卡片（带 `mcp-bridge-test` 标签）。

## H. 日志与 UI 联动

- [ ] 启动/停止服务后，首页「运行日志」中出现对应日志（说明前台服务与 UI 共享同一日志实例）。
- [ ] 复制 Token、刷新状态、测试健康检查等按钮均正常工作。

## I. 兼容性

- [ ] 在 Android 8.0（API 26）及以上机型验证可安装并运行（minSdk=26）。
- [ ] 不同厂商系统（华为/小米/OPPO/vivo/三星等）前台服务在后台不被轻易杀掉（参考 README 后台管理建议）。

---

## 快捷验证命令

```bash
# 健康检查（无需 Token）
curl -s http://127.0.0.1:8766/health

# 假设 TOKEN 已导出
export TOKEN="1356"

# initialize
curl -s -X POST http://127.0.0.1:8766/mcp \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2024-11-05","capabilities":{}}}'

# tools/list
curl -s -X POST http://127.0.0.1:8766/mcp \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"jsonrpc":"2.0","id":2,"method":"tools/list"}'

# add_basic_note
curl -s -X POST http://127.0.0.1:8766/mcp \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"add_basic_note","arguments":{"deck":"MCP测试","front":"问题?","back":"答案"}}}'
```
