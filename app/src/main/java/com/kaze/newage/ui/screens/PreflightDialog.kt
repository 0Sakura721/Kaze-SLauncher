package com.kaze.newage.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.kaze.newage.core.i18n.t
import com.kaze.newage.core.server.ServerPreflightCheck
import com.kaze.newage.ui.components.M3ECard
import com.kaze.newage.ui.components.M3ECardVariant
import com.kaze.newage.ui.theme.M3Shape

/**
 * 启动前体检的对话框：把「这样起不来」的原因和**修复按钮**摆出来。
 *
 * 设计取舍：
 * - 只列**阻塞项**（WARN 不拦启动，列出来只会让用户以为是必须处理的）；
 * - 每条有 fix 的给一个按钮，点了直接执行并重试启动 —— 不让用户自己去翻设置；
 * - 保留「仍然启动」：极少数情况下我们的判断可能不准（比如自定义 jar），
 *   不能因为体检把用户锁死在门外；
 * - 修复执行期间**禁用所有按钮**：修复要写配置再重新启动，几百毫秒到几秒；
 *   没有反馈时用户会连点，旧实现每点一次都走一遍修复（重复写配置、
 *   重复提交启动，第二次被"已在启动中"挡掉，看起来像点了没反应）。
 */
@Composable
fun PreflightDialog(
    instanceName: String,
    issues: List<ServerPreflightCheck.Issue>,
    onFix: (ServerPreflightCheck.Fix) -> Unit,
    onStartAnyway: () -> Unit,
    onDismiss: () -> Unit,
    /** 正在执行修复：按钮全部禁用并显示进度，避免连点 */
    fixing: Boolean = false,
    /** 队列里还排着几个实例（>0 时提示用户后面还有） */
    pendingCount: Int = 0,
    /**
     * 「不再提示」：关闭启动前体检并直接启动当前实例。
     *
     * null = 不显示这个出口（测试/特殊调用保持旧行为）。
     * 用户在 issue #17 里明确要求这个入口：同一台机器每次点启动都被同一条
     * 无 jar 提示拦住，只能反复点「仍然启动」。
     */
    onNeverAskAgain: (() -> Unit)? = null,
) {
    val blockers = issues.filter { it.severity == ServerPreflightCheck.Severity.BLOCKER }

    AlertDialog(
        onDismissRequest = { if (!fixing) onDismiss() },
        shape = M3Shape.extraLarge,
        title = { Text(t("启动前发现 %s 个问题", blockers.size)) },
        text = {
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    t("实例「%s」现在启动一定会失败。修好后再启动，比等它自己退出来快得多。", instanceName),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                if (fixing) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            t("正在应用修复并重新启动…"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }

                blockers.forEach { issue ->
                    val fix = issue.fix
                    if (fix == null) {
                        M3ECard(
                            variant = M3ECardVariant.Outlined,
                            title = issue.title,
                            supporting = issue.detail.ifBlank { null },
                        )
                    } else {
                        M3ECard(
                            variant = M3ECardVariant.Outlined,
                            title = issue.title,
                            supporting = issue.detail.ifBlank { null },
                        ) {
                            TextButton(
                                onClick = { onFix(fix) },
                                enabled = !fixing,
                                modifier = Modifier.align(Alignment.End),
                            ) {
                                Text(fixLabel(fix))
                            }
                        }
                    }
                }

                if (pendingCount > 0) {
                    // 队列提示：别的实例也在等，用户知道关掉这个还有下一个
                    Text(
                        t("还有 %s 个实例在排队等待启动", pendingCount),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (onNeverAskAgain != null) {
                    // 明确写出后果：关闭的是「启动前体检」本身，可在设置里重新打开
                    TextButton(
                        onClick = onNeverAskAgain,
                        enabled = !fixing,
                        modifier = Modifier.align(Alignment.End),
                    ) {
                        Text(t("不再提示"))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onStartAnyway, enabled = !fixing) { Text(t("仍然启动")) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !fixing) { Text(t("取消")) }
        },
    )
}

/** 修复按钮的文案：比 `Fix.label` 更具体（带上目标值），用户点之前就知道会改成什么 */
private fun fixLabel(fix: ServerPreflightCheck.Fix): String = when (fix) {
    is ServerPreflightCheck.Fix.SetJava -> t("改成 Java %s", fix.major)
    is ServerPreflightCheck.Fix.SetMemory -> t("改成 %s MB", fix.mb)
    is ServerPreflightCheck.Fix.SetPort -> t("改用端口 %s", fix.port)
    ServerPreflightCheck.Fix.WriteEula -> t("同意 EULA")
    ServerPreflightCheck.Fix.RedownloadCore -> t("清理损坏的核心")
}
