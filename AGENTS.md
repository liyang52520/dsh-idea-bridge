# AGENTS.md — DeepSeek Harness Bridge（IDEA ↔ DSH 桥接插件）

## Project Overview

一个 Kotlin IntelliJ Platform 插件，**只做一件事**：把编辑器里的选中代码 / 项目树里选中的文件或
文件夹以固定引用格式 `@<绝对路径>#L<起>[-<止>]`（文件为 `@<绝对路径>`，目录为 `@<绝对路径>/`——尾随斜杠是 DSH 的目录标记）投递到
**用户已经打开着的** DeepSeek Harness（桌面客户端或网页）。

它**不启动、不内嵌、不管理**任何 DSH 进程：没有 Node.js/DSH 路径设置，没有 JCEF 浏览器，
没有 MCP 端点，没有 API Key，也不读 `~/.dsh/.credentials.yaml`。

投递方式是往 `$DSH_HOME/idea-bridge/inbox` 写一个很小的 JSON 文件（原子写、0600），
由同仓库的 DSH 侧插件 `dsh-plugin/`（npm 包名仍为 `@local/dsh-idea-bridge`）读取并写进 composer。
**字段级契约见 [`docs/idea-bridge-contract.md`](docs/idea-bridge-contract.md)（v1.4，冻结）**——
改任何一侧的字段都必须同步改契约并在两侧同时改。

## Build & Test

### Prerequisites

- macOS arm64（首要目标；`sendSelection` 的"聚焦 DSH 窗口"仅在 macOS 生效，其余跨平台）
- JDK 17+
- IntelliJ IDEA Ultimate 2026.3（build 263.7307.200）at `/Applications/IntelliJ IDEA.app/Contents`
- Gradle toolchain：IDE 自带的 JBR（2026.3 为 JBR 25；`.../jbr/Contents/Home`）需通过
  `~/.gradle/gradle.properties` 的 `org.gradle.java.installations.paths` 注册 —— IPGP 2.12+
  会把平台 Java（IDEA 2026.3 = Java 25）映射到编译任务上。
- **不需要** Node.js / DSH 安装路径（已随战略收敛删除）

### Build

```bash
cd idea-plugin
./gradlew test buildPlugin --console=plain --no-daemon \
  -PlocalIdePath="/Applications/IntelliJ IDEA.app/Contents"
```

产物：`idea-plugin/build/distributions/dsh-idea-plugin-<version>.zip`（当前 2.2.0）

沙箱提示：Gradle 必须写 `~/.gradle`（wrapper 锁、依赖缓存、toolchain）。若会话是
workspace-write 沙箱，这条命令会被拒；需要 danger-full-access。

### Release / 从 GitHub 更新

- `.github/workflows/release.yml`：推送 `v*` tag 时在 GitHub Actions 上跑 `test buildPlugin`
  （CI 没有本地 IDE，不传 `-PlocalIdePath`，由 `build.gradle.kts` 下载
  `intellijIdeaCommunity(2024.1.7)`，与 `since-build 241` 对应），创建 GitHub Release
  （附 zip + 索引），然后把 `docs/updatePlugins.xml`（+ `docs/downloads/<zip>`，只留最新版）
  和仓库根 `updatePlugins.xml` 提交回 `main`，由 GitHub Pages 发布（站点根 = `main` 的 `docs/`）。
  也支持 `workflow_dispatch`（`-f tag=v<version>`）为已有 tag 重跑发布。
- **tag 必须与 `idea-plugin/build.gradle.kts` 的 `version` 一致**，不一致 workflow 直接失败；
  发版流程：改 version → commit/push → `git tag v<version> && git push origin v<version>`。
- IDEA 里填的仓库 URL（**推荐**，走 Fastly）：
  `https://liyang52520.github.io/dsh-idea-bridge/updatePlugins.xml`。
  不要用 raw/github.com 作为主地址：本机实测 `raw.githubusercontent.com` 会被连接重置、
  `github.com` HTTPS 也经常超时，而 `*.github.io` 可达。仓库根 `updatePlugins.xml` 与
  Release 资产是 raw / github.com 可用时的备用。
- 填完后还需在插件卡片里为 `com.yg.dsh.idea` 选择该更新来源（IDEA 2026.3 起不配置来源会提示
  "Cannot update plugin"）。索引文件由 workflow 维护，不要手改。

### Constraints

- IntelliJ Platform Gradle Plugin **2.18.1**（`org.jetbrains.intellij.platform`），
  **不是** 1.x 的 `org.jetbrains.intellij`（只支持 ≤2024.1）。需要 Gradle 9.0.0+：
  wrapper 是 **Gradle 9.5.1**，Kotlin Gradle Plugin **2.4.10**（KGP 2.0.x 与 Gradle 9 不兼容）。
- **本地构建必须传 `-PlocalIdePath`** —— 否则 Gradle 会从 JetBrains 下载约 1.5GB 的平台 SDK。
  CI（release workflow）相反：没有本地 IDE，故意走下载路径（`intellijIdeaCommunity(2024.1.7)`，
  可用 `-PplatformVersion` 覆盖）。
- 插桩与 searchable options 在 `build.gradle.kts` 的 `intellijPlatform` 扩展里关闭
  （不需要 `-x instrumentCode`）。
- 兼容范围由 `intellijPlatform.pluginConfiguration.ideaVersion` 管理：`since-build` 显式钉在
  241，`until-build` **不设置**（属性缺失 = 不限上限，IDEA 更新大版本后不会再把插件判为
  "requires build 263.* or older"）。不要删这个块，否则 IPGP 会把 `since-build` 默认成本地
  IDE 的 build 号，悄悄收窄支持范围。注意"不限上限"只保证装得上，不保证二进制兼容——平台
  大版本升级后仍应跑一次 `test buildPlugin` 回归（API 变更会在编译期暴露）。
- `compileKotlin`/`compileJava` 的字节码目标显式钉在 **Java 17**（任务级，覆盖 IPGP 的
  平台 Java 25 约定）：`since-build 241` 必须能在 JBR 17/21 的 IDE 上加载。
- 已**不再**依赖 JCEF：`com.intellij.modules.jcef` 依赖、`META-INF/jcef.xml`、
  `compileOnly` 的 JCEF jars 全部删除。重新引入 JCEF 前请先想清楚是否值得。
- `runIde` 在 macOS 上会以 "Index: 1, Size: 1" 失败 —— 手动装 zip。
- 网络：`plugins.gradle.org` 可达（直连，或 `export all_proxy=http://127.0.0.1:7890`）。

## Architecture

```
dsh-idea-bridge/           # 仓库根（GitHub 仓库名 = 本地目录名）
├── .github/workflows/     # release.yml：打 v* tag → 测试/构建/GitHub Release/索引
├── updatePlugins.xml      # 索引副本（raw 备用；Pages 用 docs/updatePlugins.xml）
├── idea-plugin/           # IntelliJ 插件（Gradle 工程根：./gradlew、build.gradle.kts、src/）
├── dsh-plugin/            # DSH 侧插件（npm 包名 @local/dsh-idea-bridge，纯 ESM JS，无构建步骤）
├── docs/                  # 契约/验证 + GitHub Pages 站点根（updatePlugins.xml、downloads/）
├── AGENTS.md / README.md / LICENSE
└── .gitignore
```

```
idea-plugin/src/main/kotlin/com/yg/dsh/idea/
├── bridge/
│   ├── BridgeSettings.kt    # 持久化：inboxDirOverride / submit / focusDshAfterSend（applicationService）
│   ├── IdeaBridge.kt        # 解析收件箱（location.json 握手）→ 原子写消息文件（0600）；focusDsh()
│   ├── SelectionPayload.kt  # 消息文件的 JSON 形状（契约 §3），独立可测
│   └── SelectionText.kt     # 固定引用格式 @path#L10-20；目录 @path/ + 尾随空格
├── i18n/I18nBundle.kt       # DynamicBundle 包装
├── settings/DshBridgeConfigurable.kt  # Settings → Tools → DeepSeek Harness Bridge（3 个开关/字段）
├── ui/actions/SendSelectionAction.kt  # 唯一入口：Ctrl+Alt+K / 编辑器右键 / 项目树右键（文件或文件夹，多选逐条）；失败回退剪贴板
└── util/
    ├── JsonCodec.kt         # 极简 JSON（无 Gson 依赖），写消息 + 读握手文件
    ├── LanguageDetector.kt  # PSI 语言探测
    └── Notifications.kt     # 气泡通知 + 剪贴板
```

```
dsh-plugin/                # DSH 侧插件（纯 ESM JS，无构建步骤）
├── index.js               # host 半：写 location.json + 注册 GET /idea-bridge/pending、
│                          #          POST /idea-bridge/claim、POST /idea-bridge/ack
│                          #          （auth: "required"，由 webServer 做认证）
├── client.js              # client 半：__ModuleLoader__ 模板；占用 conversation.input.dock，
│                          #          轮询 pending → claim → captureInsertion()+insertText()(/submit) → ack
├── cordis.patch.yml       # insert 一条 id/name 记录
└── package.json           # dsh.bundle.patch + dsh.client.inject
```

### 端到端数据流

```
IDEA: Ctrl+Alt+K（或项目树右键发送路径）
  → SendSelectionAction（ReadAction.nonBlocking 取路径/语言/行号；项目树取 VIRTUAL_FILE_ARRAY）
  → SelectionText.format → "@/path/File.kt#L10-20 " / "@/path/to/folder/ "（kind=directory）
  → IdeaBridge.send（SelectionPayload.json，临时文件 + ATOMIC_MOVE，0600）
  → $DSH_HOME/idea-bridge/inbox/<uuid>.json
DSH: host 半 GET /idea-bridge/pending（不消费）
  → client 半**严格路由（失败关闭）**：会话项目身份 = Workspace.path / 投影 workingDirectory / cwd
    任一；身份**未知时不领取、不投递**（等下一轮），已知但不等于 projectPath 则跳过且不 ack
  → POST /idea-bridge/claim（原子领取，防双实例重复投递；带 session/project 来源头）
  → 插入到光标处（绝不覆盖已有草稿；文件/目录都优先插入引用 chip——文件 appearance=file，
    目录 appearance=folder（文件夹 chip）——失败退回纯文本；必要时补分隔空格）
  → submit=true 时再 inputActions.submit()（默认 false＝只填草稿）
  → POST /idea-bridge/ack {ids:[...]} → 删除 <id>.json（幂等）；<id>.claim 作为领取回执保留，
    供 IDEA 侧核对项目，10 分钟后由 sweeper 回收
IDEA: 盯自己的消息文件 ≤3.5s —— **只有 .json 消失（ack）才算已发送**；.claim 出现但未消失
  =领取未确认（警告+剪贴板）；claim 里的 project 与 projectPath 不符=错投（警告+剪贴板）；
  超时无 claim=没有匹配会话（撤回文件 + 剪贴板 + 气泡报错）
```

## 重要约束（不要违反）

1. **不读凭据、不伪造 cookie、不调 `/api/*`。** 曾经可行的"读
   `~/.dsh/.credentials.yaml` 的 `client-connection/browser-session` 密钥离线签 cookie，
   再 POST `/api/session/prompt`"这条路是**被否决的方案**（依赖 DSH 未文档化的内部协议）。
   现方案只使用一方插件在用的公开扩展点（`ctx.webServer.register`、`ctx.slots`）。
2. **不启动任何进程**，唯一例外是 `IdeaBridge.focusDsh()` 里的 `open dsh://open`
   （macOS；`dsh://` 只支持 `open` 这一个深链，不携带任何内容）。
3. **`text` 是唯一进入 composer 的内容**：只发引用，不发代码正文。
4. 收件箱只由本插件写入、由 DSH 侧删除；两侧都会清理超过 10 分钟的滞留文件。
5. DSH 侧路由必须声明 `auth: "required"`（DSH 0.2.2-rc.2 起 `webServer.register` 默认即
   `required`），由 WebServer 完成 Host/Origin 与浏览器会话认证；**不要再用已移除的
   `connection.requestRejection`**。并沿用 `ctx.effect(() => ctx.webServer.register(...))`
  的注册方式。
6. **路由失败必须关闭**：会话项目未知（Workspace/投影/cwd 都拿不到）、消息 `projectPath` 缺失、
   composer actions 不可用时，client **一律不领取**。旧行为"未知就投给当前打开的会话"正是
   A 项目引用跑进 B 工作区会话的路径。
7. **只有 ack 能报"已发送"**：`.claim` 只说明某个会话领走了消息，不说明写进了 composer。
   IDEA 侧的成功判定必须是 `.json` 消失；claim 里的 `project` 与 `projectPath` 不符要报错投。

## Key Paths / Files

| 路径                                         | 用途                                             |
| -------------------------------------------- | ------------------------------------------------ |
| `$DSH_HOME/idea-bridge/location.json`        | DSH 侧握手文件（`inboxDir`、pid、心跳 updatedAt） |
| `$DSH_HOME/idea-bridge/inbox/<uuid>.json`    | 一条待投递消息（契约 §3）                        |
| `docs/idea-bridge-contract.md`               | 冻结的字段级契约 v1.4                            |
| `docs/updatePlugins.xml`                     | 给 IDEA 的索引（Pages 站点根；workflow 维护） |
| `docs/downloads/`                            | Pages 上托管的插件 zip（只保留最新一版） |
| `updatePlugins.xml`                          | 索引副本（raw 备用） |
| `.github/workflows/release.yml`              | `v*` tag → 测试/构建/GitHub Release/更新索引     |
| `idea-plugin/src/test/.../SelectionTextTest.kt`    | 锁死固定格式                                     |
| `idea-plugin/src/test/.../SelectionPayloadTest.kt` | 锁死消息 JSON 的键集合与取值                     |
| `~/.dsh/profiles/{desktop,web}/package.json`       | 两个 profile 的 `link:` 必须指向 `.../dsh-idea-bridge/dsh-plugin` |

## Icons

| File                    | Usage              |
| ----------------------- | ------------------ |
| `idea-plugin/src/main/resources/icons/deepseek-16.png` | 菜单动作图标 16×16 |
| `idea-plugin/src/main/resources/META-INF/pluginIcon.svg` | 插件图标         |

## i18n

`idea-plugin/src/main/resources/messages/DshBundle.properties`（英文）与
`DshBundle_zh_CN.properties`（中文）。键名一一对应，只保留实际用到的。

## Troubleshooting

### 按了 Ctrl+Alt+K 没反应 / 提示 "bridge plugin was not detected"

1. **握手文件是否存在**：`ls -l ~/.dsh/idea-bridge/location.json`。不存在 = DSH 侧插件没装成
   或 DSH 没重启；按 `dsh-plugin/README.md` 检查 link（路径应为
   `link:/Users/liyang/IdeaProjects/dsh-idea-bridge/dsh-plugin`）。
2. **收件箱里有没有文件**：`ls -l ~/.dsh/idea-bridge/inbox/`。
   - 文件**还在、也没有 `.claim`** → 没有会话的项目等于该消息的 `projectPath`，或者打开着的
     会话项目身份还没加载（DSH 刚重载）。严格路由**失败关闭**：未知也不投。在 DSH 里打开该
     项目后重发。
   - 文件在但 DSH 页面没反应，且**有 `.claim`** → 客户端半领了但没写进 composer（或没 ack）；
     看 `.claim` 里的 `sessionId`/`project` 和 DSH 控制台。
3. **路由是否活着**：`curl -i http://127.0.0.1:<port>/idea-bridge/pending` 返回 401 是正常的
   （闸门要求页面的同源 cookie）；返回 404 说明 host 半没注册。
4. **IDEA 侧**：`Settings → Tools → DeepSeek Harness Bridge` 里会显示解析到的收件箱目录与
   "DSH bridge detected/not detected"。
5. **DSH_HOME 不一致**：DSH 侧与 IDEA 侧各自解析 `$DSH_HOME`（默认 `~/.dsh`）。
   不等时以 `location.json` 为准；也可以在设置里直接覆盖收件箱目录。
6. **投递结果判定**：IDEA 侧写完后会盯自己的文件 ≤3.5s。只有 `.json` 消失（ack）才提示
   "已发送"；有 `.claim` 但文件未消失 = "领取未确认"；claim 的 `project` 与本次项目不符 =
   "错投"（会明确提示进了哪个项目）；超时无 claim = 无匹配会话。

### 选中了代码，但发出去只有文件、没有行号

**先看 `idea.log`**（Help → Show Log in Finder）里 `#com.yg.dsh.idea.bridge`/`SendSelectionAction` 的
`INFO ... sending N reference(s) via editor selection|project view: <text>` 行：`text` 就是真正写进
收件箱的引用，带不带 `#L` 一眼可见。若显示 `via project view`，说明动作被判成了项目树模式。

**不要用 `LangDataKeys.IDE_VIEW` 判断“项目树上下文”**：平台通过全局 `<uiDataRule>`
（`TextEditorPsiDataRule`，`intellij.platform.lang.impl.jar`）给**编辑器上下文也合成一个
IdeView**，所以编辑器里 `e.getData(LangDataKeys.IDE_VIEW) != null` 同样成立。2.1.2 用这个判据
导致每次 Ctrl+Alt+K 都走项目树分支（`lineStart=0`、只发 `@/path `）——2.1.3 已改为
`CommonDataKeys.EDITOR == null` 才是项目树模式。要复现/验证：用 5ms 轮询盯
`~/.dsh/idea-bridge/inbox/*.json`（在 DSH claim 之前把它拷走），直接看 `lineStart`/`lineEnd`/`text`。

## Known Issues

- **已真机验证（2026-10-27）**：`dsh-idea-bridge` 装进 `~/.dsh/profiles/{desktop,web}` 后由 DSH
  运行时热加载；IDEA 侧 Ctrl+Alt+K 的引用确实进入了 DSH 会话的 composer（本会话先后收到过
  用户投递的 `SpecHandler.java#L56-57` 与 `#L54-56` 两条引用）。host 路由在活体实例上
  401（闸门生效）/ 未注册路径 404 / `location.json` 60s 心跳。
- 桌面客户端的 `dsh-app://app` 页面代理：`main.js:12406-12415` 把非静态路径全部转发，
  `:8268-8299` 删掉 `host/origin/cookie/sec-fetch-site` 再注入宿主 cookie → 闸门放行。
- 严格路由下 `@` 引用的可解析性由"会话工作目录 == 项目根"保证；跨项目时插件会报错而不是硬塞。
- **已修复（2026-12-16，DSH 0.3.0-rc.2）**：`connection.requestRejection` 在 0.2.2-rc.2 被移除，
  host 半旧代码在 handler 里调用它会抛错，页面 fetch `/idea-bridge/pending` 得到 500，IDEA 侧
  约 1.2s 后看到消息仍在就撤回（日志 `no session claimed`）。三条路由现改用
  `auth: "required"` 交给 WebServer 认证；在 0.3.0-rc.2 上实测 inbox 消息约 120ms 内被
  claim 并 ack。
- **已修复（2026-12-23，v2.2.0 / 契约 v1.4）**：IDEA 提示"已发送"但 DSH 没显示、引用却出现在
  另一个工作区的会话里。两个叠加缺陷：① client 的严格路由是**失败开放**的（"cwd 未知 → 照常
  投递"，契约 v1.3 原文如此），于是一次页面 reload、会话目录尚未加载、或一个没有 `cwd` 的
  subagent 会话行，都会把**任意项目**的消息领走并插进当前打开的会话；② IDEA 把 `.claim` 当成功，
  领取后没写进 composer（例如 composer actions 还没就绪）也报"已发送"。现在：项目未知一律扣住
  不领取；身份取 Workspace.path / 投影 workingDirectory / cwd 任一；claim 带
  `x-idea-bridge-session`/`x-idea-bridge-project` 并写进 `<id>.claim`（JSON）；IDEA 只有 ack
  才算成功，项目不符报"错投"。
- **已修复（2026-12-25，v1.4 client 追加）**：IDEA 提示"成功"但 DSH 输入框无反应。
  DSH 切走会话后旧会话的 `conversation.input.dock` 仍挂载并轮询；仅按 `projectPath` 匹配时
  同项目的**隐藏**会话会先 claim（它的 composer 已不可用），消息卡在 `.claim`。现在只有
  `uiWorkspace.selection.getSnapshot().sessionId`（当前主会话，`dsh.sessions.current`）
  等于本 `sessionId` 的 dock 才能 claim；client `inject` 多了 `uiWorkspace`。另外插入后必须
  观察到 `draftRev` 变化才 `settled`/ack，`insertText` 说 "applied" 但什么都没改就不 ack。
  活体复现/验证命令思路与证据见 `docs/verification.md` 的「v1.4 追加（2026-12-25）」。
- Windows/Linux 与 `focusDsh` 的非 macOS 行为未验证。
- 独立验证报告与可复现脚本见 `docs/verification.md` 与 `docs/verification/`（`run-all.sh`）。
