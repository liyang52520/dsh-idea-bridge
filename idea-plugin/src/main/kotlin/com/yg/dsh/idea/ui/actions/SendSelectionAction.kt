package com.yg.dsh.idea.ui.actions

import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.yg.dsh.idea.bridge.BridgeSettings
import com.yg.dsh.idea.bridge.IdeaBridge
import com.yg.dsh.idea.bridge.SelectionText
import com.yg.dsh.idea.i18n.I18nBundle
import com.yg.dsh.idea.util.LanguageDetector
import com.yg.dsh.idea.util.Notifications

/**
 * 把当前编辑器选区（无选区时为整个文件）以固定格式投递给**用户已经开着的** DSH。
 *
 * 同一个动作也出现在项目树右键菜单里（ProjectViewPopupMenu）：没有编辑器时，把项目树中
 * 选中的文件/文件夹路径（多选时逐条）以同样的固定格式发出去；快捷键 Ctrl+Alt+K 在项目树
 * 获得焦点时同样生效。
 *
 * 插件不启动任何 DSH 进程：投递方式是往 `$DSH_HOME/idea-bridge/inbox` 写一个 JSON 文件，
 * 由 DSH 侧的 `dsh-idea-bridge` 插件写进 composer（契约 docs/idea-bridge-contract.md）。
 * 任何一步失败都回退到剪贴板，保证不丢内容。
 */
class SendSelectionAction : AnAction(I18nBundle.message("action.sendSelection")) {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        // 模式判定只看“有没有编辑器数据”，**不要**看 LangDataKeys.IDE_VIEW。
        //
        // 平台会通过全局 `<uiDataRule>`（TextEditorPsiDataRule）给**编辑器上下文**也合成一个
        // IdeView，因此 `e.getData(LangDataKeys.IDE_VIEW) != null` 在编辑器里同样成立。
        // 2.1.2 用它判断“项目树模式”，结果每次在编辑器里按 Ctrl+Alt+K 都走了项目树分支：
        // editor 被强制置 null、行号永远是 0，只发出整文件引用（用户实测的 bug）。
        //
        // 项目树右键菜单 / 焦点在项目树时，数据上下文里没有 EDITOR；所以 editor == null
        // 才是可靠的“项目树模式”判据。
        val editor = e.getData(CommonDataKeys.EDITOR)
        if (editor != null) {
            e.presentation.text = I18nBundle.message("action.sendSelection")
            e.presentation.isEnabledAndVisible = editor.selectionModel.hasSelection() ||
                editor.document.text.isNotBlank()
            return
        }
        // 没有编辑器 = 从项目树（ProjectViewPopupMenu）或焦点在项目树时按快捷键触发。
        val files = selectedSendableFiles(e)
        e.presentation.text = I18nBundle.message("action.sendPath")
        e.presentation.isEnabledAndVisible = files.isNotEmpty()
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        // 见 update()：不能用 LangDataKeys.IDE_VIEW 判断项目树模式（编辑器上下文里它也为非空）。
        val editor = e.getData(CommonDataKeys.EDITOR)
        // DataContext 只在 EDT 上可靠：这里同步抓出 VirtualFile 列表，后台线程只使用已拿到的对象。
        val files = if (editor == null) selectedSendableFiles(e) else emptyList()
        if (editor == null && files.isEmpty()) return

        // actionPerformed 跑在 EDT 上，而 NonBlockingReadAction.executeSynchronously() 带
        // @RequiresBlockingContext（在 EDT 上调用属于违规）。因此整条链路都放到后台线程：
        // 读选区/文件信息 → 写投递文件；只有气泡通知回到 EDT。
        ApplicationManager.getApplication().executeOnPooledThread {
            // 整条链路都在 try 里：契约 §6 要求"任何失败都回退剪贴板"，这必须是结构性的
            // 而不是靠"已知分支都返回 ok=false"。任何逃逸的异常都收敛成一次剪贴板兜底。
            var texts: List<String> = emptyList()
            try {
                val selections = if (editor != null) {
                    listOfNotNull(collectEditorSelection(project, editor))
                } else {
                    collectPathSelections(project, files)
                }
                if (selections.isEmpty()) {
                    LOG.warn("selection has no VirtualFile (untitled/scratch?); nothing to send")
                    ApplicationManager.getApplication().invokeLater {
                        Notifications.show(project, I18nBundle.message("sendSelection.noFile"), NotificationType.WARNING)
                    }
                    return@executeOnPooledThread
                }

                texts = selections.map {
                    SelectionText.format(it.filePath, it.lineStart, it.lineEnd, it.isDirectory)
                }
                // 直接把真正投递出去的引用格式（含行号）写进 idea.log：排查“只发文件、不带行号”
                // 时不用再抓收件箱或装调试包（信息级，随 Help → Show Log 即可看到）。
                LOG.info(
                    "sending ${texts.size} reference(s) via " +
                        (if (editor != null) "editor selection" else "project view") +
                        ": " + texts.joinToString(" | "),
                )
                val settings = BridgeSettings.getInstance()
                val results = selections.zip(texts).map { (data, text) ->
                    data to IdeaBridge.send(
                        IdeaBridge.Selection(
                            projectPath = data.projectPath,
                            filePath = data.filePath,
                            language = data.language,
                            lineStart = data.lineStart,
                            lineEnd = data.lineEnd,
                            text = text,
                            isDirectory = data.isDirectory,
                        ),
                        submit = settings.submit,
                    )
                }
                val payloads = results.map { it.second }
                // 严格路由：只有项目与 `projectPath` 一致的那个 DSH 会话才会取走消息。
                // 等它**确认写入**（ack）——只看 .claim 会把"领走但没写"报成已发送。
                val pending = payloads.filter { it.ok && it.bridgeDetected }
                val delivery = if (pending.isEmpty()) null else IdeaBridge.awaitOutcomes(pending)
                val sentTexts = texts
                ApplicationManager.getApplication().invokeLater {
                    val failed = payloads.firstOrNull { !it.ok }
                    val bridgeMissing = payloads.firstOrNull { it.ok && !it.bridgeDetected }
                    when {
                        failed != null -> {
                            Notifications.copyToClipboard(sentTexts.joinToString("\n"))
                            Notifications.show(
                                project,
                                I18nBundle.message("sendSelection.failed", failed.error ?: ""),
                                NotificationType.WARNING,
                            )
                        }

                        bridgeMissing != null -> {
                            // 写入成功，但没发现 DSH 侧桥接插件：消息可能不会被消费，因此留一份在剪贴板。
                            Notifications.copyToClipboard(sentTexts.joinToString("\n"))
                            Notifications.show(
                                project,
                                I18nBundle.message(
                                    "sendSelection.bridgeMissing",
                                    bridgeMissing.inboxDir?.toString() ?: "",
                                ),
                                NotificationType.WARNING,
                            )
                        }

                        delivery?.outcome == IdeaBridge.Outcome.MISROUTED -> {
                            // 领取标记里的项目与本次项目不符：引用进了别的项目的会话。
                            // 这是必须显式报警的投递错误，绝不能显示成"已发送"。
                            Notifications.copyToClipboard(sentTexts.joinToString("\n"))
                            Notifications.show(
                                project,
                                I18nBundle.message(
                                    "sendSelection.misrouted",
                                    delivery.foreignProject ?: "",
                                    project.name,
                                ),
                                NotificationType.WARNING,
                            )
                        }

                        delivery?.outcome == IdeaBridge.Outcome.CLAIMED -> {
                            // 会话领走了消息，却没有在超时内确认写入——引用可能卡在别处。
                            Notifications.copyToClipboard(sentTexts.joinToString("\n"))
                            Notifications.show(
                                project,
                                I18nBundle.message(
                                    "sendSelection.claimedNotDelivered",
                                    delivery.claimedProject ?: delivery.claimedSessionId ?: "",
                                ),
                                NotificationType.WARNING,
                            )
                        }

                        delivery?.outcome == IdeaBridge.Outcome.UNADJUSTED -> {
                            // 没有会话的工作目录等于本项目：消息已被撤回，内容兜底到剪贴板。
                            Notifications.copyToClipboard(sentTexts.joinToString("\n"))
                            Notifications.show(
                                project,
                                I18nBundle.message("sendSelection.noMatchingSession", project.name),
                                NotificationType.WARNING,
                            )
                        }

                        else -> {
                            Notifications.show(project, I18nBundle.message("sendSelection.sent"))
                            if (settings.focusDshAfterSend) IdeaBridge.focusDsh()
                        }
                    }
                }
            } catch (t: Throwable) {
                LOG.warn("send selection failed before delivery", t)
                val fallbackTexts = texts
                ApplicationManager.getApplication().invokeLater {
                    if (fallbackTexts.isNotEmpty()) Notifications.copyToClipboard(fallbackTexts.joinToString("\n"))
                    Notifications.show(
                        project,
                        I18nBundle.message("sendSelection.failed", t.message ?: t.javaClass.simpleName),
                        NotificationType.WARNING,
                    )
                }
            }
        }
    }

    /**
     * 项目树（或任何没有编辑器的文件列表）里可投递的选中项：本地文件系统上仍然有效的
     * 文件或目录。jar 内的条目等非本地路径无法作为 `@/abs/path` 引用，直接跳过。
     */
    private fun selectedSendableFiles(e: AnActionEvent): List<VirtualFile> {
        val array = e.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY)
        val candidates = if (!array.isNullOrEmpty()) {
            array.asList()
        } else {
            listOfNotNull(e.getData(CommonDataKeys.VIRTUAL_FILE))
        }
        return candidates.filter { it.isValid && it.fileSystem.protocol == "file" }
    }

    private fun collectEditorSelection(project: Project, editor: Editor): SelectionData? =
        ReadAction.nonBlocking<SelectionData?> {
            val doc = editor.document
            val sel = editor.selectionModel
            val vf = FileDocumentManager.getInstance().getFile(doc) ?: return@nonBlocking null
            val hasSelection = sel.hasSelection()
            SelectionData(
                projectPath = project.basePath?.replace('\\', '/'),
                filePath = vf.path.replace('\\', '/'),
                language = LanguageDetector.languageOf(vf, project),
                // 无选区时行号为 0 → 文本退化为整文件引用 `@/path/to/File.kt `
                lineStart = if (hasSelection) doc.getLineNumber(sel.selectionStart) + 1 else 0,
                lineEnd = if (hasSelection) doc.getLineNumber(sel.selectionEnd) + 1 else 0,
            )
        }.executeSynchronously()

    private fun collectPathSelections(project: Project, files: List<VirtualFile>): List<SelectionData> =
        ReadAction.nonBlocking<List<SelectionData>> {
            files.map { vf ->
                val isDirectory = vf.isDirectory
                SelectionData(
                    projectPath = project.basePath?.replace('\\', '/'),
                    filePath = vf.path.replace('\\', '/'),
                    // 目录没有语言；文件仍按 PSI/扩展名给出语言，仅供 DSH 侧提示。
                    language = if (isDirectory) null else LanguageDetector.languageOf(vf, project),
                    // 文件/文件夹路径引用不带行号：文件 `@/path/to/Thing `，
                    // 目录 `@/path/to/folder/ `（尾随斜杠是 DSH 的目录标记，见 SelectionText）。
                    lineStart = 0,
                    lineEnd = 0,
                    isDirectory = isDirectory,
                )
            }
        }.executeSynchronously()

    private data class SelectionData(
        val projectPath: String?,
        val filePath: String,
        val language: String?,
        val lineStart: Int,
        val lineEnd: Int,
        val isDirectory: Boolean = false,
    )

    companion object {
        private val LOG = Logger.getInstance(SendSelectionAction::class.java)
    }
}
