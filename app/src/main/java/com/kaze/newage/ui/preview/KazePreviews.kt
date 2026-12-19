package com.kaze.newage.ui.preview

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.kaze.newage.ui.components.CheckChip
import com.kaze.newage.ui.components.ExpressiveLoadingGlyph
import com.kaze.newage.ui.components.ExpressiveLoadingIndicator
import com.kaze.newage.ui.components.LOADING_SHAPE_NAMES
import com.kaze.newage.ui.components.M3ECard
import com.kaze.newage.ui.components.M3ECardVariant
import com.kaze.newage.ui.components.M3EConnectedList
import com.kaze.newage.ui.components.M3EListItem
import com.kaze.newage.ui.components.M3EMetric
import com.kaze.newage.ui.components.M3EScreenColumn
import com.kaze.newage.ui.components.M3ESegmentedRow
import com.kaze.newage.ui.components.M3EStatusChip
import com.kaze.newage.ui.components.WavyLinearProgress
import com.kaze.newage.ui.theme.AppThemeMode
import com.kaze.newage.ui.theme.NewAgeTheme
import com.kaze.newage.ui.theme.ThemeBackdrop
import com.kaze.newage.ui.theme.statusPalette

/**
 * Compose Preview 入口：给 Android CLI 的 `android preview render` 用，
 * 在 CI 里（.github/workflows/android-preview.yml）无模拟器渲染成 PNG。
 *
 * 与 Roborazzi 截图测试（app/src/test/.../ScreenScreenshotTest 等）的分工：
 *   - 这里只放**纯组件** Preview（假数据、不依赖 AppViewModel/Application），
 *     改组件时快速看亮/深两套长什么样；
 *   - 整屏画面（首页/服务器/控制台/AI/设置）依赖真实 ViewModel，
 *     Preview 环境构造不了，仍由 Roborazzi 整屏截图覆盖，不要往这里硬凑。
 *
 * 新增 Preview 后不用改 workflow：它先 `android preview list` 发现全部
 * @Preview，再逐个渲染，失败会定位到具体函数。
 */
@Composable
private fun PreviewSurface(dark: Boolean, content: @Composable () -> Unit) {
    NewAgeTheme(mode = AppThemeMode.M3, darkTheme = dark, colorSource = "custom") {
        // 同截图测试：不铺主题背景层的话，深色模式会渲染成
        // "浅色文字 + 默认白底"，看着像主题坏了
        Box(Modifier.fillMaxSize()) {
            ThemeBackdrop(Modifier.matchParentSize())
            content()
        }
    }
}

@Composable
private fun ComponentSheet() {
    M3EScreenColumn(Modifier.padding(vertical = 24.dp)) {
        M3ECard(
            variant = M3ECardVariant.Elevated,
            title = "生存服",
            supporting = "Paper 1.21.4 · Java 21 · 4096 MB · 端口 25565",
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                M3EMetric("02:14:37", "已运行")
                M3EMetric("3", "在线")
                M3EMetric("", "内存")
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            M3EStatusChip("运行中", statusPalette().running)
            M3EStatusChip("启动中", statusPalette().busy)
            M3EStatusChip("已停止", statusPalette().idle)
            M3EStatusChip("启动失败", statusPalette().error)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CheckChip(selected = true, label = "已选中", onClick = {})
            CheckChip(selected = false, label = "未选中", onClick = {})
        }
        M3EConnectedList(count = 3) { i, shape ->
            M3EListItem(
                headline = listOf("主题模式", "颜色来源", "深色样式")[i],
                supporting = listOf("跟随系统", "壁纸动态取色", "普通黑")[i],
                leadingIcon = Icons.Filled.Settings,
                iconContainer = MaterialTheme.colorScheme.secondaryContainer,
                shape = shape,
                onClick = {},
            )
        }
        M3ESegmentedRow(
            options = listOf("全部", "官方", "性能", "模组"),
            selected = "全部",
            label = { it },
            onSelect = {},
        )
        WavyLinearProgress(progress = 0.45f, modifier = Modifier.fillMaxWidth())
        WavyLinearProgress(progress = null, modifier = Modifier.fillMaxWidth())
        Row(
            horizontalArrangement = Arrangement.spacedBy(24.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ExpressiveLoadingIndicator(size = 48.dp)
            ExpressiveLoadingGlyph(size = 48.dp, shapeIndex = 0)
            ExpressiveLoadingGlyph(size = 48.dp, shapeIndex = 4)
        }
    }
}

@Preview(name = "components-light", widthDp = 411, heightDp = 891)
@Composable
fun ComponentsLightPreview() {
    PreviewSurface(dark = false) { ComponentSheet() }
}

@Preview(name = "components-dark", widthDp = 411, heightDp = 891)
@Composable
fun ComponentsDarkPreview() {
    PreviewSurface(dark = true) { ComponentSheet() }
}

/** 官方 7 个加载形状的静止造型：从形状几何直接取，不依赖动画时序 */
@Preview(name = "loading-shapes-light", widthDp = 411, heightDp = 640)
@Composable
fun LoadingShapesLightPreview() {
    PreviewSurface(dark = false) {
        Column(
            Modifier.padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text("M3 Expressive 加载指示器的 7 个形状", style = MaterialTheme.typography.titleMedium)
            LOADING_SHAPE_NAMES.forEachIndexed { i, name ->
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    ExpressiveLoadingGlyph(size = 48.dp, shapeIndex = i)
                    Text("$i  $name", style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

@Preview(name = "loading-shapes-dark", widthDp = 411, heightDp = 640)
@Composable
fun LoadingShapesDarkPreview() {
    PreviewSurface(dark = true) {
        Column(
            Modifier.padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text("M3 Expressive 加载指示器的 7 个形状", style = MaterialTheme.typography.titleMedium)
            LOADING_SHAPE_NAMES.forEachIndexed { i, name ->
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    ExpressiveLoadingGlyph(size = 48.dp, shapeIndex = i)
                    Text("$i  $name", style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}
