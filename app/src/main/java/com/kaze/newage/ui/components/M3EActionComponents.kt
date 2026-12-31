package com.kaze.newage.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.kaze.newage.core.i18n.t
import com.kaze.newage.ui.theme.M3Shape
import com.kaze.newage.ui.theme.M3Spacing

/**
 * 统一的图标 + 文字按钮 / 相连按钮组 / 圆按钮 / 弹窗 / 底部安全区组件。
 *
 * 为什么要有这一层：
 *  - 页面里手写 `Surface + Icon + Spacer + Text` 时经常**忘了把 enabled 传给 Surface**，
 *    结果按钮画成禁用灰却仍然可点（建服向导甚至因此绕过 EULA 门槛）。
 *  - 图标尺寸（16/18/20/22/24dp）与图标文字间距（4/6/8/10dp 或前导两个空格）各处不一。
 *  - 主行动按钮高度混用 40/48/56dp，相连按钮组间隙 2/3dp 混用。
 */

enum class M3EButtonVariant { Filled, Tonal, Outlined, Text }

/** 按钮内标准图标尺寸与图标文字间距（对齐 M3 Button 规范） */
val M3EButtonIconSize: Dp = 18.dp
val M3EButtonIconGap: Dp = 8.dp
/** 主行动胶囊按钮标准高度（主页 / 服务端 / 新建向导 / 实例详情统一） */
val M3EPrimaryButtonHeight: Dp = 56.dp

/** 统一图标 + 文字按钮。图标尺寸、间距、单行省略都在这里收口，调用方不要再传带前导空格的 text。 */
@Composable
fun M3EIconTextButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    variant: M3EButtonVariant = M3EButtonVariant.Outlined,
    enabled: Boolean = true,
    /** 危险动作传 `MaterialTheme.colorScheme.error`；null 用各变体默认色 */
    contentColor: Color? = null,
    height: Dp? = null,
) {
    val iconSize = M3EButtonIconSize
    val content: @Composable RowScope.() -> Unit = {
        if (icon != null) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(iconSize))
            Spacer(Modifier.width(M3EButtonIconGap))
        }
        Text(text, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    val sized = if (height != null) modifier.height(height) else modifier
    when (variant) {
        M3EButtonVariant.Filled -> Button(
            onClick = onClick,
            modifier = sized,
            enabled = enabled,
            colors = if (contentColor != null) ButtonDefaults.buttonColors(contentColor = contentColor) else ButtonDefaults.buttonColors(),
            content = content,
        )
        M3EButtonVariant.Tonal -> androidx.compose.material3.FilledTonalButton(
            onClick = onClick,
            modifier = sized,
            enabled = enabled,
            colors = if (contentColor != null) ButtonDefaults.filledTonalButtonColors(contentColor = contentColor) else ButtonDefaults.filledTonalButtonColors(),
            content = content,
        )
        M3EButtonVariant.Outlined -> OutlinedButton(
            onClick = onClick,
            modifier = sized,
            enabled = enabled,
            colors = if (contentColor != null) ButtonDefaults.outlinedButtonColors(contentColor = contentColor) else ButtonDefaults.outlinedButtonColors(),
            content = content,
        )
        M3EButtonVariant.Text -> TextButton(
            onClick = onClick,
            modifier = sized,
            enabled = enabled,
            colors = if (contentColor != null) ButtonDefaults.textButtonColors(contentColor = contentColor) else ButtonDefaults.textButtonColors(),
            content = content,
        )
    }
}

/** 相连按钮组里的一项动作（主项 primary 或默认色调 tonal 由调用方用 primary 标记） */
data class M3EGroupAction(
    val label: String,
    val onClick: () -> Unit,
    val icon: ImageVector? = null,
    val enabled: Boolean = true,
    /** true = primary 填充（通常给组内主行动），false = secondaryContainer 色调 */
    val primary: Boolean = false,
)

/**
 * Material 3 Expressive 相连按钮组（间隙 2dp、外角胶囊、内角 8dp、默认高 56dp）。
 * **enabled 真实生效**（传给 Surface 的 enabled，禁用时不可点且无障碍读作 disabled）。
 */
@Composable
fun M3EConnectedButtonGroup(
    actions: List<M3EGroupAction>,
    modifier: Modifier = Modifier,
    height: Dp = M3EPrimaryButtonHeight,
) {
    if (actions.isEmpty()) return
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        actions.forEachIndexed { i, action ->
            val shape = when {
                actions.size == 1 -> M3Shape.groupSingle(height.value)
                i == 0 -> M3Shape.groupFirst(height.value)
                i == actions.lastIndex -> M3Shape.groupLast(height.value)
                else -> M3Shape.groupMiddle()
            }
            val container = when {
                !action.enabled -> scheme.surfaceContainerHighest
                action.primary -> scheme.primary
                else -> scheme.secondaryContainer
            }
            val contentColor = when {
                !action.enabled -> scheme.onSurfaceVariant.copy(alpha = 0.38f)
                action.primary -> scheme.onPrimary
                else -> scheme.onSecondaryContainer
            }
            Surface(
                onClick = action.onClick,
                modifier = Modifier.weight(1f).height(height).clip(shape),
                shape = shape,
                color = container,
                contentColor = contentColor,
                enabled = action.enabled,
            ) {
                Row(
                    Modifier.fillMaxSize().padding(horizontal = 8.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (action.icon != null) {
                        Icon(action.icon, contentDescription = null, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(
                        action.label,
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** 统一圆底图标按钮（替换各屏私有 ConsoleAction / HomeSecondaryAction / RoundActionButton） */
@Composable
fun M3ERoundActionButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    active: Boolean = false,
    enabled: Boolean = true,
    size: Dp = 48.dp,
    containerColor: Color? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val bg = containerColor ?: if (active) scheme.secondaryContainer else scheme.surfaceContainerHigh
    Surface(
        onClick = onClick,
        modifier = modifier.size(size).clip(CircleShape),
        shape = CircleShape,
        color = if (!enabled) scheme.surfaceContainerHighest else bg,
        contentColor = when {
            !enabled -> scheme.onSurfaceVariant.copy(alpha = 0.38f)
            active -> scheme.onSecondaryContainer
            else -> scheme.onSurfaceVariant
        },
        enabled = enabled,
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = contentDescription, modifier = Modifier.size(22.dp))
        }
    }
}

/** 主题感知的标题 +（可选）说明 + 右侧 Switch 行：整行 toggleable，Switch 不再二次触发 */
@Composable
fun M3ESwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    supporting: String? = null,
    enabled: Boolean = true,
) {
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .toggleable(value = checked, onValueChange = onCheckedChange, enabled = enabled, role = Role.Switch)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
            if (supporting != null) {
                Text(
                    supporting,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        M3ESwitch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

/** 轻量分组标题（卡片外的文字标题，统一 titleMedium + onSurface，可选右侧动作） */
@Composable
fun M3ESectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    Row(
        modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        trailing?.invoke(this)
    }
}

/**
 * 统一简单确认弹窗：28dp 圆角、默认 AlertDialog 标题字阶、confirmButton 固定右主位、
 * 破坏性操作自动使用 error 色。
 */
@Composable
fun M3EAlertDialog(
    onDismissRequest: () -> Unit,
    title: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    modifier: Modifier = Modifier,
    dismissLabel: String? = t("取消"),
    onDismiss: () -> Unit = onDismissRequest,
    destructive: Boolean = false,
    confirmEnabled: Boolean = true,
    text: (@Composable () -> Unit)? = null,
) {
    val dismissSlot: (@Composable () -> Unit)? = if (dismissLabel != null) {
        { TextButton(onClick = onDismiss) { Text(dismissLabel) } }
    } else {
        null
    }
    AlertDialog(
        onDismissRequest = onDismissRequest,
        modifier = modifier,
        shape = M3Shape.extraLarge,
        title = { Text(title) },
        text = text,
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = confirmEnabled) {
                Text(
                    confirmLabel,
                    color = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                )
            }
        },
        dismissButton = dismissSlot,
    )
}

/**
 * 主 Tab 底部悬浮栏占位高度（不含底栏本体，只算内容底部该留多少）：
 * 底栏顶边距屏底 = navInset + 8dp + 64dp(栏高) = navInset + 72dp（MIUIX 56dp 栏高更矮）。
 * 再加 8dp 呼吸余量 → navInset + 80dp。
 * 原先固定 `bottomBarSpace`(96dp) 在三键导航(navInset≈48dp)下会少算 24dp，底栏盖住最后一行按钮。
 */
@Composable
fun bottomBarClearance(): Dp =
    WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 80.dp

/** 非底栏子页面底部安全留白：系统导航栏 inset + 额外缓冲 */
@Composable
fun safeBottomSpace(extra: Dp = M3Spacing.betweenGroups): Dp =
    WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + extra

/** 「回到底部」悬浮胶囊（ConsoleScreen 与 AiScreen 共用一份实现） */
@Composable
fun M3EJumpToBottomPill(
    visible: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    label: String = t("回到底部"),
) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier,
    ) {
        Surface(
            modifier = Modifier.clip(M3Shape.groupSingle(36f)),
            shape = M3Shape.groupSingle(36f),
            color = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            onClick = onClick,
        ) {
            Row(
                Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(Icons.Filled.ArrowDownward, contentDescription = null, modifier = Modifier.size(16.dp))
                Text(label, style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}
