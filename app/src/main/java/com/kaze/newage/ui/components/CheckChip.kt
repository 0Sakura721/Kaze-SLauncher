package com.kaze.newage.ui.components

import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import com.kaze.newage.ui.theme.AppThemeMode
import com.kaze.newage.ui.theme.LocalAppTheme

/**
 * 可选中的勾选 Chip（M3 FilterChip / MIUIX HyperOS 小圆角标签）。
 * 改编自 ZalithLauncher2 ui/components/_Chips.kt CheckChip（GPL-3.0，动画简化为条件显示）。
 *
 * 两个细节：
 *  1. [leadingIcon] 槽位在未选中时必须传 **null**：若传非 null 空 lambda，M3 FilterChip
 *     仍会按「带前置图标」测量一个空占位槽并切换 contentPadding，导致未选中态左右留白
 *     不对称、选中态槽位/内边距双重跳变。
 *  2. MIUIX 主题下走 [M3ECategoryChip] 的 HyperOS 标签分支，不露出 Material 全圆 FilterChip。
 */
@Composable
fun CheckChip(
    selected: Boolean,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (LocalAppTheme.current == AppThemeMode.MIUIX) {
        M3ECategoryChip(
            selected = selected,
            label = label,
            onClick = onClick,
            modifier = modifier,
        )
        return
    }
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = {
            Text(
                label,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        leadingIcon = if (selected) {
            {
                Icon(
                    Icons.Filled.Check,
                    contentDescription = null,
                    modifier = Modifier.size(FilterChipDefaults.IconSize),
                )
            }
        } else {
            null
        },
        modifier = modifier,
    )
}
