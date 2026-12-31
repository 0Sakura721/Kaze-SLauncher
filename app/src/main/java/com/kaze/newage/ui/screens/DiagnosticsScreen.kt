package com.kaze.newage.ui.screens

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.kaze.newage.ui.AppViewModel
import com.kaze.newage.ui.components.M3EButtonVariant
import com.kaze.newage.ui.components.M3ECard
import com.kaze.newage.ui.components.M3ECardVariant
import com.kaze.newage.ui.components.M3EIconTextButton
import com.kaze.newage.ui.components.M3EScreenHeader
import com.kaze.newage.ui.theme.M3Spacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.kaze.newage.core.i18n.t

/**
 * 复制到剪贴板的文本：把页面上看到的两段（应用日志 + 环境自检）合成一份，
 * 各带一个标题，粘贴进反馈里一眼能分清哪段是哪段。
 *
 * 与界面同样「所见即所得」：空日志的占位提示、尚未生成的说明也照原样带上，
 * 而不是悄悄给一段空白。
 */
internal fun buildDiagnosticsCopyText(appLog: String, envCheck: String): String = buildString {
    appendLine("════════ ${t("应用日志")} ════════")
    appendLine(appLog.trimEnd('\n'))
    appendLine()
    appendLine("════════ ${t("环境自检")} ════════")
    appendLine(envCheck.trimEnd('\n'))
}

/**
 * 诊断日志：应用自身的 logcat 落盘（由 [com.kaze.newage.core.log.AppLogStore] 采集）
 * 与环境自检（diagnostics.txt）合在一页，方便出问题时直接看、直接发出来。
 *
 * 放在应用内的原因：Android 的 logcat 只在内存环形缓冲里，一崩/一重启就没了，
 * 而普通用户不会为了提个 bug 去装 adb。「诊断日志」把这两样都留在盘上。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DiagnosticsScreen(viewModel: AppViewModel, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var text by remember { mutableStateOf(t("读取中…")) }
    var envText by remember { mutableStateOf("") }
    var reload by remember { mutableStateOf(0) }
    var confirmClear by remember { mutableStateOf(false) }
    // 两段都读完才允许复制：否则会把「读取中…」或空的环境自检当内容存进剪贴板
    var loading by remember { mutableStateOf(true) }
    val appLog = viewModel.appLog
    // 触发一次重读（刷新按钮 / 清空后）
    val tick by remember(reload) { mutableStateOf(reload) }

    LaunchedEffect(tick) {
        loading = true
        text = appLog.tail(1200).ifBlank { t("（暂无日志）") }
        envText = withContext(Dispatchers.IO) {
            runCatching {
                val f = viewModel.prootEnv.diagnosticsFile()
                if (f.isFile) f.readText().takeLast(4000) else t("（尚未生成，应用启动时会写入一次）")
            }.getOrDefault(t("（读取失败）"))
        }
        loading = false
    }

    Column(Modifier.fillMaxSize().navigationBarsPadding()) {
        M3EScreenHeader(
            title = t("诊断日志"),
            subtitle = t("应用日志 · 环境自检"),
            leading = {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = t("返回"))
                }
            },
        )
        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = M3Spacing.screenMargin)
                .padding(bottom = M3Spacing.betweenGroups)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(M3Spacing.betweenParts),
        ) {
            // FlowRow：多了一个「复制」后，窄屏/大字体下 4 颗按钮一行放不下，自动换行而不是被裁掉
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                M3EIconTextButton(
                    text = t("刷新"),
                    icon = Icons.Filled.Refresh,
                    variant = M3EButtonVariant.Outlined,
                    onClick = { reload++ },
                )
                M3EIconTextButton(
                    text = t("复制"),
                    icon = Icons.Filled.ContentCopy,
                    variant = M3EButtonVariant.Outlined,
                    enabled = !loading,
                    onClick = {
                        // 复制当前页显示的「应用日志 + 环境自检」（不是只复制应用日志文件）
                        val payload = buildDiagnosticsCopyText(text, envText)
                        runCatching {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(android.content.ClipData.newPlainText(t("诊断日志"), payload))
                        }.onSuccess {
                            android.widget.Toast.makeText(
                                context,
                                t("已复制诊断日志"),
                                android.widget.Toast.LENGTH_SHORT,
                            ).show()
                        }.onFailure { e ->
                            android.util.Log.w("KazeApp", t("复制日志到剪贴板失败"), e)
                            android.widget.Toast.makeText(
                                context,
                                t("复制失败：%s", e.message ?: e.javaClass.simpleName),
                                android.widget.Toast.LENGTH_LONG,
                            ).show()
                        }
                    },
                )
                M3EIconTextButton(
                    text = t("分享"),
                    icon = Icons.Filled.Share,
                    variant = M3EButtonVariant.Outlined,
                    onClick = {
                    // 分享当前日志文件：走 FileProvider（file:// 会被系统直接拒绝）
                    scope.launch {
                        runCatching {
                            val f = appLog.currentFile().takeIf { it.isFile } ?: appLog.files().firstOrNull()
                            val target = f ?: error(t("还没有日志文件"))
                            val uri = androidx.core.content.FileProvider.getUriForFile(
                                context,
                                "${context.packageName}.fileprovider",
                                target,
                            )
                            val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(android.content.Intent.EXTRA_STREAM, uri)
                                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            context.startActivity(
                                android.content.Intent.createChooser(intent, t("分享诊断日志"))
                                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                            )
                        }.onFailure {
                            android.widget.Toast.makeText(
                                context,
                                t("分享失败：%s", it.message),
                                android.widget.Toast.LENGTH_LONG,
                            ).show()
                        }
                    }
                },
            )
                M3EIconTextButton(
                    text = t("清空"),
                    icon = Icons.Filled.Delete,
                    variant = M3EButtonVariant.Outlined,
                    contentColor = MaterialTheme.colorScheme.error,
                    onClick = { confirmClear = true },
                )
            }
            // 清空不可撤销，而且这些日志正是"崩溃前那一段"的唯一现场 ——
            // 本页其它破坏性操作（实例/备份）都有二次确认，这里不能一点就没
            if (confirmClear) {
                androidx.compose.material3.AlertDialog(
                    onDismissRequest = { confirmClear = false },
                    title = { Text(t("清空应用日志？")) },
                    text = {
                        Text(
                            t("已落盘的诊断日志将被永久删除，无法恢复。") +
                                t("如果正准备反馈问题，建议先点「分享」或「复制」把当前日志发出去。")
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            confirmClear = false
                            scope.launch {
                                appLog.clear()
                                reload++
                            }
                        }) { Text(t("清空"), color = MaterialTheme.colorScheme.error) }
                    },
                    dismissButton = {
                        TextButton(onClick = { confirmClear = false }) { Text(t("取消")) }
                    },
                )
            }

            M3ECard(
                variant = M3ECardVariant.Outlined,
                title = t("应用日志"),
                supporting = t("logcat 只存在内存里（重启即失），这里留存最近 %s 天；分享可得全文，复制会带上本页两段", com.kaze.newage.core.log.AppLogStore.KEEP_FILES),
            ) {
                // 高度必须有界：tail(1200) 满载约 19000dp，不设上限会把「环境自检」卡
                // 挤出几屏之外、根本触达不到。内滚 + 「分享」拿全文。
                SelectionContainer {
                    Text(
                        text,
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 320.dp)
                            .verticalScroll(rememberScrollState()),
                    )
                }
            }

            M3ECard(
                variant = M3ECardVariant.Outlined,
                title = t("环境自检"),
                supporting = t("rootfs 关键文件、权限、容器 DNS、execve 实测（复制会连同上方应用日志一起带走）"),
            ) {
                SelectionContainer {
                    Text(
                        envText,
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 280.dp)
                            .verticalScroll(rememberScrollState()),
                    )
                }
            }
        }
    }
}
