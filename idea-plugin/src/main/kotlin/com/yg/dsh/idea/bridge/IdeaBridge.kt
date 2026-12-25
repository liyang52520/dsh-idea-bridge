package com.yg.dsh.idea.bridge

import com.intellij.openapi.diagnostic.Logger
import com.yg.dsh.idea.util.JsonCodec
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID

/**
 * IDEA → DSH 的单向投递：把一条"发送选区"写成收件箱里的一个 JSON 文件。
 *
 * 插件**不再启动、也不再管理**任何 DSH 进程；投递目标是用户自己开着的 DSH
 * （桌面客户端或浏览器页面），由 DSH 侧的桥接插件 `dsh-idea-bridge` 读取本文件
 * 并写入其 composer。契约见 docs/idea-bridge-contract.md（v1）。
 *
 * 本类刻意只做两件事：解析收件箱目录、原子写文件。任何失败都由调用方回退剪贴板。
 */
object IdeaBridge {

    private val LOG = Logger.getInstance(IdeaBridge::class.java)

    /** 契约版本，写入每条消息。 */
    const val CONTRACT_VERSION = 1

    private const val BRIDGE_DIR = "idea-bridge"
    private const val INBOX_DIR = "inbox"
    private const val LOCATION_FILE = "location.json"

    /** 自己清理超过该时长的滞留消息，避免 DSH 侧一直没消费时无限堆积。 */
    private const val STALE_AFTER_MILLIS = 10 * 60 * 1000L

    /**
     * 等待 DSH 侧**确认写入**（ack，即消息文件消失）的上限。
     *
     * 不能只看 `.claim`：领取只证明某个会话把消息拿走了，不证明它写进了 composer。
     * 因此要等 ack；3.5s 是契约 §6 的值，也给"DSH 刚重载、会话目录还没加载完"留出
     * 时间——DSH 侧在会话项目未知时会先扣住消息，等目录到达后再路由，绝不乱投。
     */
    private const val DELIVERY_TIMEOUT_MILLIS = 3500L

    /** 等待期间检查收件箱的间隔。 */
    private const val DELIVERY_POLL_MILLIS = 100L

    data class Selection(
        val projectPath: String?,
        val filePath: String,
        val language: String?,
        val lineStart: Int,
        val lineEnd: Int,
        val text: String,
        /**
         * true = 选中的是项目树里的**目录**（契约 §3 的 `kind: "directory"`）。
         * 目录没有行号，`text` 带尾随斜杠（DSH 的目录标记）；DSH 侧据此插入文件夹 chip。
         */
        val isDirectory: Boolean = false,
    )

    data class Result(
        val ok: Boolean,
        val inboxDir: Path?,
        /** 是否检测到 DSH 侧桥接插件（握手文件存在）。false 时消息仍会写入，但可能不会被消费。 */
        val bridgeDetected: Boolean,
        /** 这条消息声明的项目根（`projectPath`）；用于核对领取标记里的项目。 */
        val projectPath: String? = null,
        /** 本次写入的消息 id（用于判定投递结果）。 */
        val messageId: String? = null,
        /** 本次写入的消息文件；DSH 侧 ack 后会消失。 */
        val target: Path? = null,
        val error: String? = null,
    )

    /** 一条消息的投递结果（严格模式下没投递成功就要如实报告，而不是静默）。 */
    enum class Outcome {
        /** 已被某个会话写入 composer 并 ack（文件已删除）。**唯一可以宣称"已发送"的结果。** */
        DELIVERED,

        /** 已被某个会话领取，但超时仍没有 ack——不能当成已发送。 */
        CLAIMED,

        /** 领取标记里的项目与消息的 `projectPath` 不一致：引用进了别的项目的会话。 */
        MISROUTED,

        /** 超时仍无人领取；已尝试撤回自己的消息文件。 */
        UNADJUSTED,
    }

    /** `.claim` 标记里记录的领取来源（契约 §4 v1.4；旧版标记没有来源信息）。 */
    data class ClaimSource(
        val sessionId: String? = null,
        val project: String? = null,
    )

    /** [awaitOutcomes] 的完整结果：聚合结论 + 领取来源（用于日志和"错投到哪"的提示）。 */
    data class Delivery(
        val outcome: Outcome,
        /** 领取消息的会话 id / 项目（能读到来源时）。 */
        val claimedSessionId: String? = null,
        val claimedProject: String? = null,
        /** [Outcome.MISROUTED] 时，消息实际进去的那个项目。 */
        val foreignProject: String? = null,
    )

    /**
     * 等待 DSH 侧把 [result] 描述的那条消息**写进 composer 并 ack**。
     *
     * 判定完全依赖收件箱里的文件，不需要任何新接口：
     * - `<id>.json` 消失 → 已被 ack，引用确实写进了输入框（[Outcome.DELIVERED]）；
     * - `<id>.claim` 出现但文件没消失 → 某个会话领取了却没确认写入（[Outcome.CLAIMED]）；
     * - 领取标记里的 `project` 与消息的 `projectPath` 不一致（[Outcome.MISROUTED]）；
     * - 超时仍无人领取 → 没有会话匹配这个项目（[Outcome.UNADJUSTED]），此时才撤回文件。
     *
     * 只把 `.claim` 当成功是曾经的缺陷：DSH 侧在会话项目未知时会错误地领取，
     * 或者在还没有 composer 时就领取，IDEA 却已经提示"已发送"。
     */
    fun awaitOutcome(result: Result, timeoutMillis: Long = DELIVERY_TIMEOUT_MILLIS): Delivery =
        awaitOutcomes(listOf(result), timeoutMillis)

    /**
     * [awaitOutcome] 的多条消息版本：一次发送多个文件/文件夹（项目树多选）时等**全部**
     * 消息都有结果，并按最坏情况聚合：
     * 错投 > 已领取但未确认 > 无人领取 > 已投递。
     */
    fun awaitOutcomes(results: List<Result>, timeoutMillis: Long = DELIVERY_TIMEOUT_MILLIS): Delivery {
        val byTarget = results.mapNotNull { result -> result.target?.let { it to result } }.toMap()
        val targets = byTarget.keys.toList()
        if (targets.isEmpty()) return Delivery(Outcome.UNADJUSTED)
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (true) {
            // 唯一真正的成功：每条消息的 .json 都消失了（DSH 已 ack）。
            if (targets.none { Files.exists(it) }) break
            if (System.currentTimeMillis() >= deadline) break
            try {
                Thread.sleep(DELIVERY_POLL_MILLIS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }

        /*
         * 领取回执在 ack 之后仍然存在（v1.4：ack 只删 .json），所以这里能读到
         * "消息已被哪个会话/哪个项目领走"，即使消息本身已经投递完成。
         */
        val claimed = targets.mapNotNull { target ->
            readClaimSource(target)?.let { source -> target to source }
        }
        /*
         * 领取来源与消息声明的项目不一致 = 引用进了别的项目的会话。这是必须让用户
         * 看见的失败，绝不能落到"已发送"分支——即使消息已经被 ack（错误地投递成功）。
         */
        val misrouted = claimed.firstOrNull { (target, source) ->
            val claimedProject = source.project
            val expected = byTarget[target]?.projectPath
            claimedProject != null && !expected.isNullOrBlank() && !sameProject(claimedProject, expected)
        }
        if (misrouted != null) {
            val (target, source) = misrouted
            LOG.warn(
                "reference ${byTarget[target]?.messageId} was claimed by session ${source.sessionId} " +
                    "of project ${source.project} (expected ${byTarget[target]?.projectPath})",
            )
            return Delivery(
                outcome = Outcome.MISROUTED,
                claimedSessionId = source.sessionId,
                claimedProject = source.project,
                foreignProject = source.project,
            )
        }
        if (targets.none { Files.exists(it) }) return Delivery(Outcome.DELIVERED)
        if (claimed.isNotEmpty()) {
            val (_, source) = claimed.first()
            LOG.info(
                "reference ${results.map { it.messageId }} claimed by session ${source.sessionId} " +
                    "of ${source.project} but not acked within ${timeoutMillis}ms",
            )
            return Delivery(Outcome.CLAIMED, source.sessionId, source.project)
        }

        // 没有人领取：撤回自己的消息文件（有 claim 的绝不撤回，留给对方完成写入）。
        // 每个文件撤回前再看一眼：客户端可能就在判定的一瞬间领取成功。
        var lateClaim: ClaimSource? = null
        for (target in targets) {
            if (!Files.exists(target)) continue
            val late = readClaimSource(target)
            if (late != null) {
                lateClaim = lateClaim ?: late
                continue
            }
            try {
                if (Files.deleteIfExists(target)) {
                    LOG.info("no session claimed ${results.map { it.messageId }}; withdrew a message file")
                }
            } catch (e: Exception) {
                LOG.warn("failed to withdraw unused message ${results.map { it.messageId }}", e)
            }
        }
        val claimedLate = lateClaim
        if (claimedLate != null) {
            LOG.info(
                "reference ${results.map { it.messageId }} claimed while reporting; " +
                    "session ${claimedLate.sessionId} of ${claimedLate.project}",
            )
            return Delivery(Outcome.CLAIMED, claimedLate.sessionId, claimedLate.project)
        }
        return Delivery(Outcome.UNADJUSTED)
    }

    /**
     * 读取 `<id>.claim` 里的领取来源。
     *
     * v1.4 的标记是 JSON（`{pid, at, sessionId?, project?}`）；v1.0–v1.3 是两行文本
     * （`<pid>\n<at>\n`）。两者都必须能读：旧 DSH 侧仍会写旧格式，读不出来只说明
     * "没有来源可核对"，不代表没被领取。
     */
    private fun readClaimSource(target: Path): ClaimSource? {
        val claim = claimPathFor(target)
        if (!Files.isRegularFile(claim)) return null
        val text = try {
            Files.readString(claim, StandardCharsets.UTF_8).trim()
        } catch (e: Exception) {
            LOG.debug("failed to read claim marker $claim: ${e.message}")
            return ClaimSource()
        }
        if (!text.startsWith("{")) return ClaimSource()
        return try {
            val json = JsonCodec.decodeObject(text)
            ClaimSource(
                sessionId = (json["sessionId"] as? String)?.takeIf { it.isNotBlank() },
                project = (json["project"] as? String)?.takeIf { it.isNotBlank() },
            )
        } catch (e: Exception) {
            LOG.debug("unreadable claim marker $claim: ${e.message}")
            ClaimSource()
        }
    }

    /** 两个项目根是否是同一个（忽略尾部斜杠与大小写，与 DSH 侧 `sameProject` 一致）。 */
    private fun sameProject(left: String, right: String): Boolean {
        val a = left.trimEnd('/', '\\')
        val b = right.trimEnd('/', '\\')
        return a.equals(b, ignoreCase = true)
    }

    private fun claimPathFor(target: Path): Path =
        target.resolveSibling(target.fileName.toString().removeSuffix(".json") + ".claim")

    /** DSH 的 home：`$DSH_HOME`，否则 `~/.dsh`。前导 `~/` 与 `~` 按 DSH 侧同样的规则展开。 */
    fun defaultDshHome(): Path {
        val env = System.getenv("DSH_HOME")?.trim()
        if (!env.isNullOrEmpty()) {
            expandHome(env)?.let { return it }
        }
        return Paths.get(System.getProperty("user.home"), ".dsh").toAbsolutePath().normalize()
    }

    /**
     * 解析收件箱目录（契约 §2）：
     * 1. 用户在设置里的覆盖值；
     * 2. `$DSH_HOME/idea-bridge/location.json` 里的 `inboxDir`（DSH 侧握手文件）；
     * 3. `~/.dsh/idea-bridge/location.json`（DSH_HOME 未导出时的常见情形）；
     * 4. 兜底 `$DSH_HOME/idea-bridge/inbox`。
     *
     * 本函数**不抛异常**：非法路径（例如设置里填了奇怪的字符串）按"该候选不可用"处理并继续降级。
     */
    fun resolveInboxDir(): Path {
        val override = BridgeSettings.getInstance().inboxDirOverride.trim()
        if (override.isNotEmpty()) {
            expandHome(override)?.let { return it }
        }
        for (home in candidateHomes()) {
            val location = home.resolve(BRIDGE_DIR).resolve(LOCATION_FILE)
            val dir = readInboxDirFromLocation(location)
            if (dir != null) return dir
        }
        return defaultDshHome().resolve(BRIDGE_DIR).resolve(INBOX_DIR)
    }

    /** 是否检测到 DSH 侧桥接插件（任一回手文件的 DSH home 里存在 location.json）。 */
    fun isBridgeDetected(): Boolean = runCatching {
        candidateHomes().any { Files.isRegularFile(it.resolve(BRIDGE_DIR).resolve(LOCATION_FILE)) }
    }.getOrDefault(false)

    /**
     * 写入一条投递消息。**任何**异常都被收敛成 [Result.ok] = false（契约 §6：调用方据此回退剪贴板），
     * 所以本函数不会向外抛。
     */
    fun send(selection: Selection, submit: Boolean): Result {
        var inbox: Path? = null
        var detected = false
        return try {
            inbox = resolveInboxDir()
            detected = isBridgeDetected()
            val id = UUID.randomUUID().toString()
            Files.createDirectories(inbox)
            chmodDir(inbox)
            cleanupStale(inbox)
            val payload = SelectionPayload.json(
                id = id,
                createdAt = System.currentTimeMillis(),
                submit = submit,
                selection = selection,
            )
            val target = inbox.resolve("$id.json")
            val tmp = inbox.resolve("$id.json.tmp")
            Files.write(tmp, payload.toByteArray(StandardCharsets.UTF_8))
            chmodFile(tmp)
            // 同目录 move 才是原子的：DSH 侧要么看到完整文件，要么什么也看不到。
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE)
            } catch (e: IOException) {
                LOG.warn("atomic move failed, falling back to replace", e)
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
            }
            Result(
                ok = true,
                inboxDir = inbox,
                bridgeDetected = detected,
                projectPath = selection.projectPath,
                messageId = id,
                target = target,
            )
        } catch (e: Exception) {
            LOG.warn("failed to write selection to $inbox", e)
            Result(ok = false, inboxDir = inbox, bridgeDetected = detected, error = e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * 把 DSH 桌面客户端带到前台。仅 macOS 有效；`dsh://open` 是客户端唯一支持的深链
     * （它只做 focus，不携带任何内容），客户端未运行时该命令会把它启动起来。
     */
    fun focusDsh() {
        if (!isMac()) return
        try {
            ProcessBuilder("open", "dsh://open")
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        } catch (e: Exception) {
            LOG.warn("failed to focus DSH window", e)
        }
    }

    private fun isMac(): Boolean =
        System.getProperty("os.name")?.lowercase()?.contains("mac") == true

    /**
     * 把前导 `~` / `~/` / `~\` 展开成用户 home —— 与 DSH 侧
     * `@deepseek-ai/dsh-home-paths` 的规则一致，否则 `DSH_HOME=~/xxx` 时
     * 两侧会算出不同的目录，消息写进去永远没人消费。非法路径返回 null。
     */
    private fun expandHome(raw: String): Path? = try {
        val home = System.getProperty("user.home")
        val expanded = when {
            raw == "~" -> home
            raw.startsWith("~/") || raw.startsWith("~\\") -> Paths.get(home, raw.substring(2)).toString()
            else -> raw
        }
        Paths.get(expanded).toAbsolutePath().normalize()
    } catch (e: Exception) {
        LOG.warn("ignoring unusable path: $raw (${e.message})")
        null
    }

    private fun candidateHomes(): List<Path> {
        val env = defaultDshHome()
        val conventional = Paths.get(System.getProperty("user.home"), ".dsh").toAbsolutePath().normalize()
        return if (env == conventional) listOf(env) else listOf(env, conventional)
    }

    private fun readInboxDirFromLocation(location: Path): Path? {
        if (!Files.isRegularFile(location)) return null
        return try {
            val json = Files.readString(location, StandardCharsets.UTF_8)
            val dir = JsonCodec.decodeObject(json)["inboxDir"] as? String
            if (dir.isNullOrBlank()) null else Paths.get(dir).toAbsolutePath().normalize()
        } catch (e: Exception) {
            LOG.warn("failed to read $location", e)
            null
        }
    }

    /** 删除自己写下的、超过 10 分钟仍未被消费的消息（以及残留的 .tmp）。 */
    private fun cleanupStale(inbox: Path) {
        val cutoff = System.currentTimeMillis() - STALE_AFTER_MILLIS
        try {
            Files.newDirectoryStream(inbox) { it.fileName.toString().endsWith(".json") || it.fileName.toString().endsWith(".tmp") }
                .use { stream ->
                    for (path in stream) {
                        try {
                            if (Files.getLastModifiedTime(path).toMillis() < cutoff) Files.deleteIfExists(path)
                        } catch (e: IOException) {
                            LOG.debug("stale cleanup skipped $path: ${e.message}")
                        }
                    }
                }
        } catch (e: IOException) {
            LOG.debug("stale cleanup skipped for $inbox: ${e.message}")
        }
    }

    private fun chmodFile(path: Path) = chmod(path, "rw-------")

    private fun chmodDir(path: Path) = chmod(path, "rwx------")

    private fun chmod(path: Path, perms: String) {
        try {
            if (path.fileSystem.supportedFileAttributeViews().contains("posix")) {
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(perms))
            }
        } catch (e: Exception) {
            LOG.debug("chmod failed for $path: ${e.message}")
        }
    }
}
