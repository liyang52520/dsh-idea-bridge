package com.yg.dsh.idea.bridge

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * 投递结果判定（契约 §6）：只有 ack（消息文件消失）才算"已发送"。
 *
 * 这里刻意不碰 IDE 平台：只用临时目录里的 `<id>.json` / `<id>.claim` 复现
 * DSH 侧三种真实结果——没人领取、领取后确认、领取后石沉大海——以及 v1.4 的
 * 错投识别（领取标记里的项目与消息的 projectPath 不一致）。
 */
class IdeaBridgeOutcomeTest {

    @TempDir
    lateinit var dir: Path

    private fun message(id: String, projectPath: String? = "/Users/liyang/Projects/foo"): Pair<IdeaBridge.Result, Path> {
        val target = dir.resolve("$id.json")
        Files.writeString(target, """{"id":"$id"}""")
        return IdeaBridge.Result(
            ok = true,
            inboxDir = dir,
            bridgeDetected = true,
            projectPath = projectPath,
            messageId = id,
            target = target,
        ) to target
    }

    private fun claim(target: Path, body: String): Path {
        val marker = target.resolveSibling(target.fileName.toString().removeSuffix(".json") + ".claim")
        Files.writeString(marker, body)
        return marker
    }

    @Test
    fun `no claim is a failure and the untouched message is withdrawn`() {
        val (result, target) = message("unclaimed")
        val delivery = IdeaBridge.awaitOutcomes(listOf(result), timeoutMillis = 50)
        assertEquals(IdeaBridge.Outcome.UNADJUSTED, delivery.outcome)
        assertFalse(Files.exists(target), "an unclaimed message must be withdrawn")
    }

    @Test
    fun `an acked message is delivered`() {
        val (result, target) = message("acked")
        Files.delete(target)
        val delivery = IdeaBridge.awaitOutcomes(listOf(result), timeoutMillis = 50)
        assertEquals(IdeaBridge.Outcome.DELIVERED, delivery.outcome)
    }

    @Test
    fun `a claim without an ack is not reported as delivered`() {
        val (result, target) = message("claimed")
        claim(target, """{"pid":1,"at":2,"sessionId":"session-a","project":"/Users/liyang/Projects/foo"}""")
        val delivery = IdeaBridge.awaitOutcomes(listOf(result), timeoutMillis = 50)
        assertEquals(IdeaBridge.Outcome.CLAIMED, delivery.outcome)
        assertEquals("session-a", delivery.claimedSessionId)
        assertEquals("/Users/liyang/Projects/foo", delivery.claimedProject)
        assertTrue(Files.exists(target), "a claimed message must not be withdrawn")
    }

    @Test
    fun `a v13 text claim is recognised but carries no provenance`() {
        val (result, target) = message("legacy")
        claim(target, "12345\n1798000000000\n")
        val delivery = IdeaBridge.awaitOutcomes(listOf(result), timeoutMillis = 50)
        assertEquals(IdeaBridge.Outcome.CLAIMED, delivery.outcome)
        assertNull(delivery.claimedProject)
        assertNull(delivery.claimedSessionId)
    }

    @Test
    fun `a claim from another project is reported as misrouted`() {
        val (result, target) = message("misrouted")
        claim(target, """{"pid":1,"at":2,"sessionId":"session-b","project":"/Users/liyang/Projects/other"}""")
        val delivery = IdeaBridge.awaitOutcomes(listOf(result), timeoutMillis = 50)
        assertEquals(IdeaBridge.Outcome.MISROUTED, delivery.outcome)
        assertEquals("/Users/liyang/Projects/other", delivery.foreignProject)
        assertTrue(Files.exists(target), "a misrouted message must not be withdrawn silently")
    }

    @Test
    fun `a misrouted message is still reported after it was acked`() {
        // v1.4: ack deletes the message but keeps the claim receipt, so a wrong
        // delivery cannot hide behind "the file is gone".
        val (result, target) = message("misrouted-acked")
        claim(target, """{"pid":1,"at":2,"sessionId":"session-b","project":"/Users/liyang/Projects/other"}""")
        Files.delete(target)
        val delivery = IdeaBridge.awaitOutcomes(listOf(result), timeoutMillis = 50)
        assertEquals(IdeaBridge.Outcome.MISROUTED, delivery.outcome)
        assertEquals("/Users/liyang/Projects/other", delivery.foreignProject)
    }

    @Test
    fun `claim provenance tolerates a trailing slash and letter case`() {
        val (result, target) = message("same-project")
        claim(target, """{"pid":1,"at":2,"project":"/users/liyang/projects/FOO/"}""")
        val delivery = IdeaBridge.awaitOutcomes(listOf(result), timeoutMillis = 50)
        assertEquals(IdeaBridge.Outcome.CLAIMED, delivery.outcome)
    }
}
