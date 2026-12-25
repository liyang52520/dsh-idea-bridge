# IDEA ⇄ DSH 桥接契约 v1.4（冻结）

> 版本历史：v1.0 只有 `pending` + `ack` 两条路由，client 无单飞 → 双标签页/双会话会重复投递（见
> `docs/verification.md` D2）。v1.1 新增 `claim` 做原子领取，并规定**跨版本降级**行为（D6）。
> v1.2 消息新增**可选**字段 `kind`（`file` | `directory`）：IDEA 侧从项目树发送文件夹路径时置为
> `directory`。旧读取方忽略未知字段，旧 IDEA 插件不写该字段 → client 按 `file` 处理，因此消息形状
> 仍向后兼容，`version` 保持 1。
> v1.3 目录引用改用 DSH 自己的目录语法：`text` 为 `@<绝对路径>/ `（**尾随斜杠**是目录标记，见
> `@deepseek-ai/dsh-file-reference` 的 `formatFileMention` 与模型提示词 "A trailing slash marks
> a directory"）；client 对目录优先插入 `appearance: "folder"` 的引用 chip（DSH 的文件夹 chip，
> 不可按文件打开），失败再退回带斜杠的纯文本。消息形状与 `version` 都不变：v1.2 的 IDEA 插件
> （目录 `text` 无斜杠）仍被新 client 归一化后投递，v1.3 的 `text` 在旧 client 里只是纯文本，
> 发送后同样会按文件夹渲染。
> v1.4 修两个"看起来成功、实际错了"的缺陷：① client 的严格路由改为**失败关闭**——会话项目
> **未知时绝不领取**（旧行为是"未知就投给当前打开的会话"，正是把 A 项目引用送进 B 工作区会话的
> 路径）；项目身份也从只看 `cwd` 扩为 Workspace `path` / 投影 `workingDirectory` / `cwd` 任一。
> ② IDEA 侧只有 **ack（消息文件消失）** 才算"已发送"；`claim` 只是"被领走"，并且 v1.4 的
> `claim` 请求携带 `x-idea-bridge-session` / `x-idea-bridge-project`，host 写进 `<id>.claim`
> （JSON），IDEA 侧据此识别"被别的项目的会话领走"（错投）。消息文件形状不变，`version` 仍为 1。
> v1.4 追加（2026-12-25，不改消息/路由字段）：DSH 会保留被切走的会话视图，同项目的隐藏
> dock 仍会轮询。现在只有 `uiWorkspace.selection` 指向的**当前主会话**可以 claim；并且
> 插入后 `draftRev` 必须真的变化才 ack（未见变化按失败重试）。这是 client 行为约束，
> 线格式没有变化。

目标：IDEA 插件按下快捷键 → 文本出现在**用户已经开着的** DSH（桌面客户端或浏览器页面）的输入框里并提交。
DSH 不再由 IDEA 插件启动。

## 1. 组件

| 组件 | 位置 | 职责 |
|---|---|---|
| IDEA 插件 | 本仓库 `idea-plugin/src/` | 采集选区 → 写消息文件 → 聚焦 DSH 窗口；失败回退剪贴板 |
| DSH 桥接插件 | 本仓库 `dsh-plugin/` | host 半：把消息文件暴露成本地路由；client 半：轮询路由 → 写入 composer → ack |

**选这条路的原因**：`ctx.webServer.register`（host）与 `ctx.slots`（client）都是一方插件在用的公开扩展点
（参考 `@deepseek-ai/dsh-host-open-in-app` 与 `@deepseek-ai/dsh-experimental-client-ui-voice-input`），
不需要伪造 cookie、不读凭据、不依赖 `/api` 内部信封。

## 2. 目录与握手文件

- 收件箱目录：`$DSH_HOME/idea-bridge/inbox`（`DSH_HOME` 默认 `~/.dsh`）
- host 半启动时写入 `$DSH_HOME/idea-bridge/location.json`（原子写、0600）：

```json
{
  "version": 1,
  "inboxDir": "/Users/liyang/.dsh/idea-bridge/inbox",
  "endpoint": "/idea-bridge/pending",
  "claimEndpoint": "/idea-bridge/claim",
  "ackEndpoint": "/idea-bridge/ack",
  "pid": 53158,
  "updatedAt": 1793000000000
}
```

- `inboxDir` 是 IDEA 侧唯一**必须**理解的字段；其余字段供人读与排障，IDEA 侧对未知字段一律忽略。
- `claimEndpoint` 自 v1.1 起出现；它的缺席即表示对方是 v1.0 host（client 半据此降级，见 §5.4）。

IDEA 侧：默认 `~/.dsh/idea-bridge/inbox`；若 `location.json` 可读则以其中 `inboxDir` 为准；
用户可在设置里覆盖。`location.json` 不存在 = 桥接插件未安装，IDEA 侧仍写文件（无害）并提示。
两侧对 `DSH_HOME` 的前导 `~` / `~/` / `~\` 采用**同一**展开规则（展开成用户 home），
否则 `DSH_HOME=~/x` 时两侧会算出不同目录、消息永远没人消费。

## 3. 消息文件（IDEA → DSH）

路径 `<inboxDir>/<uuid>.json`，UTF-8，原子写（临时文件 + rename），权限 0600：

```json
{
  "version": 1,
  "id": "8f1c...uuid",
  "createdAt": 1793000000000,
  "source": "idea-selection",
  "kind": "file",
  "submit": true,
  "projectPath": "/Users/liyang/IdeaProjects/foo",
  "file": "/Users/liyang/IdeaProjects/foo/src/Bar.kt",
  "language": "kotlin",
  "lineStart": 10,
  "lineEnd": 20,
  "text": "@/Users/liyang/IdeaProjects/foo/src/Bar.kt#L10-20 "
}
```

- `kind`（v1.2 起，可选，缺省按 `file` 处理）：`file` = 编辑器选区/整文件，`directory` = 项目树里
  选中的文件夹。目录消息的 `language` 为 `null`、`lineStart`/`lineEnd` 为 0，`text` 为
  `@<绝对路径>/ `（无行号，**尾随斜杠标记目录**）。client 对 `directory` 插入
  `appearance: "folder"` 的引用 chip（DSH 的文件夹 chip，不可按文件打开）；chip 通道不可用时
  退回 `insertText`，且文本仍必须是带尾随斜杠的形式。
- `text` 是**唯一**会被写进 composer 的内容，格式固定为 `@<绝对路径>#L<起>[-<止>]` + 一个尾随空格；
  无选区（整文件）或文件路径引用时为 `@<绝对路径> `；**目录为 `@<绝对路径>/ `**（尾随斜杠）。
  路径含空白时按 DSH mention 语法加引号：`@"<绝对路径>"#L<起>[-<止>] ` / 目录 `@"<绝对路径>/" `。
- `file`/`lineStart`/`lineEnd`/`language`/`projectPath` 仅供桥接侧匹配会话与提示；v1.3 起 client
  还会用 `file` 归一化旧版 IDEA 插件的目录 `text`（补尾随斜杠，§5.3），其余不进入 composer。

## 4. 本地路由（同一 DSH 进程内，走 `ctx.webServer`）

三条路由都由 host 半通过 `ctx.webServer.register` 注册，并显式声明 `auth: "required"`。
自 DSH 0.2.2-rc.2 起，`webServer.register` 默认就是 `required`，Host/Origin 校验与浏览器会话
凭据由 WebServer 在进入 handler 前完成（该版本移除了旧的 `connection.requestRejection`，见
DSH 升级指南 `connection-page-peer`）。页面同源 fetch 自带会话凭据会被放行；没有凭据的
`curl` 得到 401/403 是正常的。

- `GET /idea-bridge/pending`
  → `200 {"items":[<消息文件内容>...]}`，**不消费**。按 `createdAt` 升序，最多 20 条；丢弃超过 10 分钟的。
- `POST /idea-bridge/claim`，body `{"ids":["...","..."]}`，可选请求头
  `x-idea-bridge-session: <sessionId>` 与 `x-idea-bridge-project: <URI 编码的项目根>`
  → `200 {"claimed":["..."]}`。**原子领取**：host 对每个 id 以 `O_CREAT|O_EXCL` 创建
  `<inboxDir>/<id>.claim` 标记文件，只有创建成功的 id 才算领取成功并出现在 `claimed` 里；
  已被别的实例（另一个标签页 / 另一个 DSH 进程）领走的 id 不出现在结果里。
  客户端**只能投递自己领取成功的 id**，因此同一条消息永远不会被两个 UI 实例各投一次。
  幂等：对同一个 id 重复 claim 只有第一次成功。
  标记文件是 JSON（v1.4）：
  `{"pid":53158,"at":1798000000000,"sessionId":"session-…","project":"/Users/…/foo"}`
  ——`sessionId`/`project` 只有在请求头里给出时才存在，旧版标记是 `<pid>\n<at>\n` 两行文本。
  来源字段**只用于排障与错投核对**，不参与领取判定；读取方必须同时兼容两种标记。
- `POST /idea-bridge/ack`，body `{"ids":["...","..."]}`
  → `200 {"ok":true,"removed":2}`，删除 `<id>.json`（幂等，缺失不算错）。**`<id>.claim` 不删**
  （v1.4）：它是领取回执，IDEA 侧在消息消失后仍要读它核对项目；由下面的 10 分钟清理回收。
- 其余方法 → 405；未注册路径 → 交给既有 fallback。

`.claim` 标记文件（含已 ack 的回执）由 host 的清理定时器按 mtime 回收（超过 10 分钟），
防止客户端领取后崩溃导致消息永远卡住，也避免回执无限堆积。

## 5. 客户端半行为

注入 `conversation.input.dock`（`id: "idea-bridge"`，`order` 取一个不冲突的值），组件接收
`sessionId`、`inputActions`（`captureInsertion()` / `insertText(text, span)` / `submit()`）
、`useInput`（读 `state.draft`）、`useSessions` 与 `useWorkspaces`（读会话身份），按以下顺序：

1. 仅在 `document.visibilityState === "visible"` 时轮询，间隔 400ms（首次启动延迟 300ms）。
2. 对每条 item：
   - **严格路由（失败关闭，v1.4）**：本会话的**项目身份**取以下三者中任一（按优先级）——
     `useWorkspaces` 里包含本 `sessionId` 的 Workspace 的 `path`、`useSessions` 投影的
     `workingDirectory`、会话行的 `cwd`。
     - **三者都不可得 = 身份未知** → **本轮不领取、不投递、不 ack**，留给下一轮（DSH 刚重载时
       会话目录通常几百毫秒内到达）。**绝不允许"未知就投给当前打开的会话"**——旧行为正是把
       A 项目的引用送进 B 工作区会话的路径。
   - 已知且与 `projectPath` 不一致 → **跳过，永不投递**，也不 ack；`projectPath` 缺失/为空
     的消息同样不投递。
     - 理由：`@/绝对路径#Lxx` 这类引用只有在会话自己的工作区里才能被 agent 解析，投给别的项目
       会话等于送进去一个读不到的引用。**没有匹配会话时本插件什么都不做，由 IDEA 侧负责报错**
       （见 §6「投递结果判定」），绝不允许"看起来成功、实际没人接"。
   - **只有当前主会话可以领取（v1.4 追加，2026-12-25）**：DSH 会保留被切走的会话视图及其
     `conversation.input.dock` cell；旧 dock 仍在每 400ms 轮询。仅按 `projectPath` 匹配时，
     同项目的隐藏会话可能先 claim（但其 composer 已不可见/不可用，消息卡在 `.claim`，用户
     眼前的输入框毫无反应）。所以还要求 `sessionId === uiWorkspace.selection.getSnapshot().sessionId`
     （DSH 的当前主会话，localStorage 键 `dsh.sessions.current`）。`uiWorkspace` 是 client
     模块的 inject 依赖；若旧版 DSH 没有这个 selection API，则回退到仅项目匹配的旧行为，
     不因升级停摆。
   - 匹配且 `inputActions` 可用 → `POST /idea-bridge/claim` 领取；**只有领取成功（`held`）的 id
     才允许投递**。没有 composer actions 时**不领取**（旧代码先领取再放弃，IDEA 侧只看到
     `.claim` 就会误报"已发送"）。领取请求带 `x-idea-bridge-session` /
     `x-idea-bridge-project`（URI 编码），host 写进 `<id>.claim`。
   - **投递方式是"插入"，不是"覆盖"**（§5.3）：`captureInsertion()` 取光标位置（若有选区则
     折叠到选区末尾，**绝不删除用户已选中的文字**）。**禁止使用 `setDraft()`**——它的语义是
     整体替换草稿，会清掉用户已经输入的内容。
   - **优先插入真正的引用 chip**（与手输 `@` 选择器的产物一致，视觉上折叠成一个文件标签）：
     `sessionScope.bail('slash/input-insert-reference', { reference, span })`，`reference` 形状
     同官方选择器 —— `{ source: 'reference', ref, label: <文件名>, appearance: 'file', clipboardText: ref }`。
     `ref` **必须是可直接解析的真实路径**（`@/abs/path`，不带 `#L`）——chip 被点击/预览时
     DSH 会拿 `ref` 去掉前导 `@` 当路径打开，带上 `#L` 会得到"文件不存在"。
     chip 的模型形式就是 `ref`（`codec.serialize(ref) = ref`），**结构化引用里没有行号**，
     因此**行号必须在 chip 之后作为独立文本插入**：最终草稿是
     `[📄 文件名] #L<起>[-<止>]`（chip 插入自带一个尾随空格，故两者之间恰好一个空格）。
     这是"折叠 + 可点击 + 行号不丢"三者唯一的组合方式。
     注意 `span` 必须是折叠后的光标位置（chip 插入不会带前导空格），且 chip 的
     `insertReference` 自带尾随空格。
   - **目录（`kind: "directory"`）走 `appearance: "folder"` 的 chip**：`ref` 是带尾随斜杠的
     mention（`@/path/to/folder/`；含空格时用**闭合**引号 `@"path with spaces/"`——DSH 的 `@`
     选择器在补全过程中用未闭合引号以便继续下钻，这里是一次性完整引用，闭合形式与 DSH 的
     拖拽插入一致且能被 `folderReferenceRule` 解析），`label` 是 `<目录名>/`，`clipboardText`
     同上。DSH 渲染文件夹图标，且 `openReference` 对非 `file` 外观直接返回 false，因此不会变成
     "文件不存在"的死引用。chip 通道不可用时退回 `insertText`，文本取 `@<绝对路径>/ `（若旧
     IDEA 插件发的 `text` 缺斜杠，client 依 `file` 归一化后再插）。
   - **降级**：chip 通道不存在 / 返回非 `true` / 抛错 → 退回 `insertText(纯文本, span)`。
     两条路径都失败才算这一轮失败（不 settled、不 ack，下一轮重试）。
   - 分隔规则：若插入点前面有字符且不是空白 → 先单独插入一个空格（chip 与纯文本都要），
     再放引用；草稿为空或插入点在位置 0 → 不补。绝不产生双空格。
   - **插入成功必须让 `draftRev` 真的变化**：chip / `insertText` 返回成功后再调一次
     `captureInsertion()`；若 revision 没离开插入前的值，说明这次 "applied" 没改动 composer，
     不能 `settled`、不能 ack，按失败在下一轮重试。否则就是"IDEA 已成功、输入框无反应"。
   - **插入成功后立即记 `settled`**，然后再尝试 `submit()`；`submit` 抛错也必须只吞掉错误、
     **绝不回退 `settled`**（否则下一轮会重复插入同一个引用，草稿里堆出多个 chip）。
     提交失败时引用留在草稿里，用户自己回车即可。
   - 上述成功（含 revision 变化）后 `POST /idea-bridge/ack` 带上已消费的 id。
3. 渲染上不得遮挡 composer：该 dock 组件默认渲染 `null` 或一个不占位的状态点。
4. **跨版本降级（不得静默停摆）**：若 `claim` 返回 404/405（对方是 v1.0 host，没有这条路由），
   client 必须退回 v1.0 语义——跳过 claim 直接投递，并且至少给出一次可见的一次性提示。
   任何"领取失败"都不得让消息永远躺在收件箱里而用户毫无感知。
   v1.4 的来源头/JSON 标记对旧版是**纯增量**：v1.4 client + v1.3 host → host 忽略未知请求头，
   写旧的两行文本标记；v1.3 client + v1.4 host → 标记没有 `sessionId`/`project`。这两种混合
   状态的投递仍能成功（IDEA 按 ack 报 `DELIVERED`），只是**无法核对来源**；v1.3 client 仍然
   是失败开放路由，必须把 client 一起升级才算修掉错投。

## 6. IDEA 侧对外行为

- `Ctrl+Alt+K` / 编辑器右键 "Send Selection to DSH"：有选区发选区，无选区发整文件。
- 项目树右键 "Send File/Folder Path to DSH" / 项目树获得焦点时按 `Ctrl+Alt+K`：把选中的
  本地文件/文件夹路径按同样格式发出去（多选时每个条目一条消息，`kind` 分别为 `file`/`directory`）。
  目录没有行号，文本带尾随斜杠（`@/path/to/folder/ `），在 DSH 里显示为文件夹 chip。
- **默认只填草稿**（`submit = false`）：引用放进 DSH 输入框，用户自己补话并回车。
  设置里可开启"自动提交"。
- **投递结果判定（严格路由的配套，v1.4）**：写入后 IDEA 侧**盯自己那个消息文件**最多 3.5s
  （不需要任何新接口）。**只有 `.json` 消失（已 ack = 引用确实写进 composer）才报"已发送"**：
  - `.json` 消失 = 已投递（`DELIVERED`）→ 气泡"已发送"；
  - `.claim` 是 v1.4 JSON 且 `project` 与消息的 `projectPath` 不一致 = **错投**（`MISROUTED`）→
    警告"引用进了项目 X 的会话" + 复制到剪贴板，**绝不报成功**；
  - `.claim` 出现但 `.json` 未消失 = 被领取但未确认写入（`CLAIMED`）→ 警告 + 剪贴板，
    不撤回（留给对方完成或由 10 分钟清理回收）；
  - 超时且没有 `.claim` = 没有任何会话匹配该项目（`UNADJUSTED`）→ 撤回消息文件 + 复制到
    剪贴板 + 气泡"DeepSeek Harness 里没有工作目录为项目 X 的会话"。撤回前逐个文件重看
    `.claim`，避免把刚被领取的消息删掉。
- 成功 → 气泡 "已发送"；默认还会 `open dsh://open` 把桌面客户端带到前台（仅 macOS）。
- **任何**失败（目录不可写、DSH 桥接未安装、无匹配会话、错投、领取未确认）→ 复制 `text`
  到剪贴板 + 气泡提示。
- 删除：进程管理、JCEF 页面、工具窗口、MCP、评审/快照、Provider 配置、凭据同步、日志解释。

## 7. 明确不做

- 不读 `~/.dsh/.credentials.yaml`，不伪造 cookie，不调用 `/api/*`。
- 不启动、不管理任何 DSH 进程。
- 不修改 DSH 侧任何既有文件（桥接插件独立安装，见其 README）。
