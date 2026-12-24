package com.yoga.dolbyatmos.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.NotificationsOff
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Speaker
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.yoga.dolbyatmos.data.DolbyRepository
import com.yoga.dolbyatmos.model.ActiveEndpoint
import com.yoga.dolbyatmos.model.DolbyUiState
import com.yoga.dolbyatmos.model.IosCoreAudioTuningData
import com.yoga.dolbyatmos.ui.theme.DolbyBgDeep
import com.yoga.dolbyatmos.ui.theme.DolbyBlue
import com.yoga.dolbyatmos.ui.theme.DolbyBorder
import com.yoga.dolbyatmos.ui.theme.DolbyCardBg
import com.yoga.dolbyatmos.ui.theme.DolbyCyan
import com.yoga.dolbyatmos.ui.theme.DolbyTextPrimary
import com.yoga.dolbyatmos.ui.theme.DolbyTextSecondary
import com.yoga.dolbyatmos.ui.theme.DolbyViolet
import java.util.Locale

private const val ADB_PURE_COMMANDS =
    "adb shell pm grant com.yoga.dolbyatmos android.permission.DUMP\n" +
    "adb shell pm grant com.yoga.dolbyatmos android.permission.POST_NOTIFICATIONS\n" +
    "adb shell cmd deviceidle whitelist +com.yoga.dolbyatmos\n" +
    "adb shell appops set com.yoga.dolbyatmos RUN_ANY_IN_BACKGROUND allow"

private const val ADB_AI_PROMPT =
    "我已经把安卓手机通过数据线连上电脑并打开了 USB 调试。请通过 ADB 为我手机上的「iOS 原厂音效」（包名 com.yoga.dolbyatmos）一次性授予 DUMP 音频会话增强权限与后台白名单，依次执行以下命令并确认生效：\n" +
    "adb shell pm grant com.yoga.dolbyatmos android.permission.DUMP\n" +
    "adb shell pm grant com.yoga.dolbyatmos android.permission.POST_NOTIFICATIONS\n" +
    "adb shell cmd deviceidle whitelist +com.yoga.dolbyatmos\n" +
    "adb shell appops set com.yoga.dolbyatmos RUN_ANY_IN_BACKGROUND allow"

@Composable
fun DolbyAccessScreen(
    state: DolbyUiState,
    isBatteryOptimizationIgnored: Boolean = false,
    areNotificationsVisible: Boolean = true,
    onMasterToggle: (Boolean) -> Unit,
    onRebindDsp: () -> Unit = {},
    onToggleExcludeFromRecents: (Boolean) -> Unit = {},
    onRequestIgnoreBatteryOptimization: () -> Unit = {},
    onOpenAppDetailsSettings: () -> Unit = {},
    onOpenNotificationSettings: () -> Unit = {}
) {
    var showEndpointMenu by remember { mutableStateOf(false) }
    var showSettingsDialog by remember { mutableStateOf(false) }
    var showAdbGuideDialog by remember { mutableStateOf(false) }

    val compositeCurve = remember(state) {
        IosCoreAudioTuningData.computeIos20BandDb(state)
    }

    if (showSettingsDialog) {
        AppSettingsDialog(
            enhancedDumpEnabled = state.enhancedDumpEnabled,
            excludeFromRecents = state.excludeFromRecents,
            isBatteryOptimizationIgnored = isBatteryOptimizationIgnored,
            areNotificationsVisible = areNotificationsVisible,
            onDismiss = { showSettingsDialog = false },
            onOpenAdbGuide = {
                showSettingsDialog = false
                showAdbGuideDialog = true
            },
            onToggleExcludeFromRecents = onToggleExcludeFromRecents,
            onRequestIgnoreBatteryOptimization = onRequestIgnoreBatteryOptimization,
            onOpenAppDetailsSettings = onOpenAppDetailsSettings,
            onOpenNotificationSettings = onOpenNotificationSettings
        )
    }

    if (showAdbGuideDialog) {
        AdbGuideDialog(
            enhancedDumpEnabled = state.enhancedDumpEnabled,
            onRebindDsp = onRebindDsp,
            onDismiss = { showAdbGuideDialog = false }
        )
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(DolbyBgDeep)
            .statusBarsPadding()
            .navigationBarsPadding(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 1. Top Header + Settings & Master Power Buttons
        item {
            HeaderSection(
                state = state,
                onMasterToggle = onMasterToggle,
                onOpenSettings = { showSettingsDialog = true }
            )
        }

        // 2. Endpoint & Audio Session Status Card
        item {
            EndpointStatusCard(
                state = state,
                expanded = showEndpointMenu,
                onToggleExpand = { showEndpointMenu = !showEndpointMenu },
                onOpenAdbGuide = { showAdbGuideDialog = true },
                onToggleBypassOnHeadphone = {
                    DolbyRepository.setBypassOnHeadphone(it)
                },
                onToggleGlobalMix = {
                    DolbyRepository.setGlobalMixFallback(it)
                },
                onRebindDsp = onRebindDsp
            )
        }

        // 3. Real-Time 20-Band iOS 27 Frequency Response Visualizer (47Hz - 19.7kHz)
        item {
            SpectrumCurveCard(
                state = state,
                curve20Db = compositeCurve
            )
        }

        // 4. Pure Digital Measured iOS 27 (iPhone 14 AID8008) Acoustic Pipeline Summary
        item {
            IosCoreAudioCard(state = state)
        }
    }
}

@Composable
private fun HeaderSection(
    state: DolbyUiState,
    onMasterToggle: (Boolean) -> Unit,
    onOpenSettings: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(
                Brush.horizontalGradient(
                    listOf(Color(0xFF131D38), Color(0xFF1B163B), Color(0xFF0F263C))
                )
            )
            .border(1.dp, DolbyBorder, RoundedCornerShape(20.dp))
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "iOS COREAUDIO",
                color = DolbyTextPrimary,
                fontSize = 19.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 1.4.sp,
                maxLines = 1,
                softWrap = false
            )
            Spacer(modifier = Modifier.height(5.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(DolbyCyan.copy(alpha = 0.16f))
                        .padding(horizontal = 7.dp, vertical = 2.dp)
                ) {
                    Text(
                        text = "iOS 27 · iPhone 14 原厂",
                        color = DolbyCyan,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false
                    )
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(
                            if (state.rootNativeActive) Color(0xFF4ADE80).copy(alpha = 0.18f)
                            else Color(0xFF60A5FA).copy(alpha = 0.16f)
                        )
                        .padding(horizontal = 7.dp, vertical = 2.dp)
                ) {
                    Text(
                        text = if (state.rootNativeActive) "ROOT 原生 C++ 驱动" else "免 ROOT 全局引擎",
                        color = if (state.rootNativeActive) Color(0xFF4ADE80) else Color(0xFF93C5FD),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = when {
                    !state.masterEnabled -> "音效引擎已关闭 · 原生直通"
                    !state.effectiveDspActive -> "已接入耳机 · 自动直通原声"
                    state.rootNativeActive -> "48kHz / 32-bit 浮点直通 · 1536阶 2×2 真立体声"
                    else -> "32-bit 纯数字测绘 · 6锚点克制松弛原厂曲线"
                },
                color = if (state.effectiveDspActive) DolbyCyan else DolbyTextSecondary,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        Spacer(modifier = Modifier.width(12.dp))

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF1A203A))
                    .border(1.dp, DolbyBorder, CircleShape)
                    .clickable { onOpenSettings() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.Settings,
                    contentDescription = "后台与显示设置",
                    tint = DolbyTextSecondary,
                    modifier = Modifier.size(20.dp)
                )
            }

            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(
                        if (state.masterEnabled) {
                            Brush.linearGradient(listOf(DolbyCyan, DolbyBlue))
                        } else {
                            Brush.linearGradient(listOf(Color(0xFF252A42), Color(0xFF1B1F33)))
                        }
                    )
                    .clickable { onMasterToggle(!state.masterEnabled) },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.PowerSettingsNew,
                    contentDescription = "总开关",
                    tint = if (state.masterEnabled) Color(0xFF04131D) else DolbyTextSecondary,
                    modifier = Modifier.size(26.dp)
                )
            }
        }
    }
}

@Composable
private fun EndpointStatusCard(
    state: DolbyUiState,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onOpenAdbGuide: () -> Unit,
    onToggleBypassOnHeadphone: (Boolean) -> Unit,
    onToggleGlobalMix: (Boolean) -> Unit,
    onRebindDsp: () -> Unit
) {
    val isHeadphone = state.effectiveEndpoint == ActiveEndpoint.HEADPHONE
    val endpointTitle = when {
        isHeadphone && state.bypassOnHeadphone -> "耳机模式 · 已自动直通原声"
        else -> "${state.effectiveEndpoint.labelCn} · 自动识别"
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(DolbyCardBg)
            .border(1.dp, DolbyBorder, RoundedCornerShape(16.dp))
            .padding(14.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onToggleExpand() },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f)
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(
                            if (isHeadphone) DolbyCyan.copy(alpha = 0.15f)
                            else DolbyViolet.copy(alpha = 0.18f)
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (isHeadphone) Icons.Rounded.Headphones else Icons.Rounded.Speaker,
                        contentDescription = null,
                        tint = if (isHeadphone) DolbyCyan else Color(0xFFB388FF),
                        modifier = Modifier.size(21.dp)
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column {
                    Text(
                        text = endpointTitle,
                        color = DolbyTextPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "${state.connectedDeviceName} · ${state.attachedSessionSummary}",
                        color = DolbyTextSecondary,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = if (expanded) "收起" else "高级 ▾",
                color = DolbyCyan,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                softWrap = false
            )
        }

        // If a Root Manager (KernelSU/Magisk/APatch) is installed on device but Root Native HAL driver isn't mounted yet,
        // offer a one-tap prompt to trigger Root authorization & RAM hot-mount!
        if (!state.rootNativeActive && state.detectedRootManagerName.isNotEmpty()) {
            Spacer(modifier = Modifier.height(10.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFF0E221B))
                    .border(1.dp, Color(0xFF4ADE80).copy(alpha = 0.40f), RoundedCornerShape(10.dp))
                    .clickable { onRebindDsp() }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "检测到 ${state.detectedRootManagerName}（授权超级用户后点此启用 Root 原生驱动）",
                    color = Color(0xFF86EFAC),
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "立即挂载 ▸",
                    color = Color(0xFF4ADE80),
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }

        // Visible prompt ONLY in Rootless mode when ADB DUMP is not yet granted
        if (!state.rootNativeActive && !state.enhancedDumpEnabled) {
            Spacer(modifier = Modifier.height(10.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFF231C0E))
                    .border(1.dp, Color(0xFFFBBF24).copy(alpha = 0.45f), RoundedCornerShape(10.dp))
                    .clickable { onOpenAdbGuide() }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "未开启 ADB 增强（QQ音乐等需一次性授权）",
                    color = Color(0xFFFBBF24),
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "查看引导 ▸",
                    color = DolbyCyan,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }

        AnimatedVisibility(visible = expanded) {
            Column(modifier = Modifier.padding(top = 12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "插耳机自动关闭音效（仅外放生效）",
                            color = DolbyTextPrimary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = "默认开启：插上耳机自动恢复原生耳机听感，拔掉耳机自动开启 iOS 27 外放音效",
                            color = DolbyTextSecondary,
                            fontSize = 11.sp
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Switch(
                        checked = state.bypassOnHeadphone,
                        onCheckedChange = onToggleBypassOnHeadphone,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color(0xFF04131D),
                            checkedTrackColor = DolbyCyan
                        )
                    )
                }

                if (state.rootNativeActive) {
                    Spacer(modifier = Modifier.height(10.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xFF0B1C19))
                            .border(1.dp, Color(0xFF4ADE80).copy(alpha = 0.35f), RoundedCornerShape(10.dp))
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Root 原生 C++ 内存热挂载（零改系统分区 · 免 Root 引擎已自动避让防重）",
                            color = Color(0xFF86EFAC),
                            fontSize = 11.sp,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "已激活",
                            color = Color(0xFF4ADE80),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                } else {
                    Spacer(modifier = Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "全局混音兜底（Session 0 自动防重）",
                                color = DolbyTextPrimary,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = "无独立播放器会话时自动挂载全局输出，有播放器会话时自动避让防双重叠加",
                                color = DolbyTextSecondary,
                                fontSize = 11.sp
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Switch(
                            checked = state.globalMixFallback,
                            onCheckedChange = onToggleGlobalMix,
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = Color(0xFF04131D),
                                checkedTrackColor = DolbyCyan
                            )
                        )
                    }

                    Spacer(modifier = Modifier.height(10.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xFF0A1020))
                            .border(1.dp, DolbyBorder, RoundedCornerShape(10.dp))
                            .clickable { onOpenAdbGuide() }
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "全应用深缓冲直通 (点此查看 ADB 授权命令)",
                            color = DolbyTextSecondary,
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = if (state.enhancedDumpEnabled) "ADB增强已激活 ▸" else "未授权(查看) ▸",
                            color = if (state.enhancedDumpEnabled) Color(0xFF4ADE80) else Color(0xFFFBBF24),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFF0B1324))
                        .border(1.dp, DolbyBorder, RoundedCornerShape(10.dp))
                        .clickable { onRebindDsp() }
                        .padding(vertical = 9.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "重新扫描并刷新音频硬件挂载",
                        color = DolbyCyan,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    }
}

@Composable
private fun SpectrumCurveCard(
    state: DolbyUiState,
    curve20Db: FloatArray
) {
    val gainBadge = if (!state.effectiveDspActive) {
        "0.0dB 原生直通"
    } else {
        String.format(
            Locale.US,
            "音量%.0f%% · 141Hz %+.1fdB",
            state.mediaVolumeRatio * 100f,
            curve20Db.getOrElse(1) { 0f }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(DolbyCardBg)
            .border(1.dp, DolbyBorder, RoundedCornerShape(18.dp))
            .padding(16.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "20 频段实测响应曲线",
                color = DolbyTextPrimary,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = gainBadge,
                color = DolbyCyan,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        Spacer(modifier = Modifier.height(12.dp))

        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(132.dp)
        ) {
            val w = size.width
            val h = size.height
            val midY = h / 2f

            val gridLines = listOf(0.25f, 0.5f, 0.75f)
            gridLines.forEach { frac ->
                val y = h * frac
                drawLine(
                    color = if (frac == 0.5f) Color(0xFF323C6B) else Color(0xFF1C2240),
                    start = Offset(0f, y),
                    end = Offset(w, y),
                    strokeWidth = if (frac == 0.5f) 1.5f else 1f
                )
            }

            if (curve20Db.isEmpty()) return@Canvas

            val maxAxisDb = 16f
            val points = curve20Db.mapIndexed { idx, db ->
                val x = (idx.toFloat() / (curve20Db.size - 1).coerceAtLeast(1)) * w
                val norm = (db.coerceIn(-maxAxisDb, maxAxisDb) / maxAxisDb)
                val y = midY - norm * (h * 0.44f)
                Offset(x, y)
            }

            val strokePath = Path().apply {
                moveTo(points.first().x, points.first().y)
                for (i in 0 until points.size - 1) {
                    val p0 = points[i]
                    val p1 = points[i + 1]
                    val cx = (p0.x + p1.x) / 2f
                    cubicTo(cx, p0.y, cx, p1.y, p1.x, p1.y)
                }
            }

            val fillPath = Path().apply {
                addPath(strokePath)
                lineTo(points.last().x, h)
                lineTo(points.first().x, h)
                close()
            }

            val activeAlpha = if (state.effectiveDspActive) 1f else 0.3f

            drawPath(
                path = fillPath,
                brush = Brush.verticalGradient(
                    colors = listOf(
                        DolbyCyan.copy(alpha = 0.34f * activeAlpha),
                        DolbyViolet.copy(alpha = 0.12f * activeAlpha),
                        Color.Transparent
                    )
                )
            )

            drawPath(
                path = strokePath,
                brush = Brush.horizontalGradient(
                    colors = listOf(
                        DolbyCyan.copy(alpha = activeAlpha),
                        DolbyBlue.copy(alpha = activeAlpha),
                        DolbyViolet.copy(alpha = activeAlpha)
                    )
                ),
                style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round)
            )

            points.forEachIndexed { index, pt ->
                if (index % 2 == 0 || index == points.lastIndex) {
                    drawCircle(
                        color = DolbyCyan.copy(alpha = 0.9f * activeAlpha),
                        radius = 2.6.dp.toPx(),
                        center = pt
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(6.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            listOf("47Hz", "234Hz", "1kHz", "3.7kHz", "9kHz", "19.7kHz").forEach { lbl ->
                Text(text = lbl, color = DolbyTextSecondary, fontSize = 10.sp)
            }
        }
    }
}

@Composable
private fun IosCoreAudioCard(state: DolbyUiState) {
    val volPct = (state.mediaVolumeRatio * 100f).coerceIn(2f, 100f)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(DolbyCardBg)
            .border(1.dp, DolbyBorder, RoundedCornerShape(18.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "iOS 27 原厂声学管线（无损数字复刻）",
                color = DolbyTextPrimary,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = String.format(Locale.US, "当前媒体音量 %.0f%%", volPct),
                color = DolbyCyan,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false
            )
        }

        IosStageRow(
            title = if (state.rootNativeActive) {
                "Root 原生 C++20 / NEON 双通道 1536 阶真立体声卷积"
            } else {
                "免 Root 自适应 20 频段实测反卷积曲线（同步 Root 版校准）"
            },
            desc = if (state.rootNativeActive) {
                "在 AudioFlinger 底层直接运行 48kHz / 32-bit 浮点 2×2 AUXTC 立体声脉冲核与克制版 AUVirtualBass 偶零奇次低音，零 FFT 相位涂抹"
            } else {
                "完整移植 Root 版 6 锚点反卷积与高频去毛刺曲线，无需 Root 即可获得接近原厂的温润低频与通透人声"
            }
        )
        IosStageRow(
            title = "AUVariableEQV2 6 锚点全音量克制等响度（10%–100%）",
            desc = "小音量按苹果 el=0 原厂仅温柔垫起 +2.0dB 低频暖底、高频零额外提亮；大音量自动收敛防破音"
        )
        IosStageRow(
            title = "AUMeisterStueck 光学级慢速松弛动态 + AULDNM 净润高频",
            desc = "还原苹果原厂不硬推、不挤压动态的松弛呼吸感，消除齿音毛边与鼓点间隙背景碎音，久听自然舒适"
        )
    }
}

@Composable
private fun IosStageRow(
    title: String,
    desc: String
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFF0C1022))
            .border(1.dp, Color(0xFF1C2342), RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 9.dp)
    ) {
        Text(
            text = title,
            color = DolbyTextPrimary,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = desc,
            color = DolbyTextSecondary,
            fontSize = 11.sp
        )
    }
}

@Composable
private fun AppSettingsDialog(
    enhancedDumpEnabled: Boolean,
    excludeFromRecents: Boolean,
    isBatteryOptimizationIgnored: Boolean,
    areNotificationsVisible: Boolean,
    onDismiss: () -> Unit,
    onOpenAdbGuide: () -> Unit,
    onToggleExcludeFromRecents: (Boolean) -> Unit,
    onRequestIgnoreBatteryOptimization: () -> Unit,
    onOpenAppDetailsSettings: () -> Unit,
    onOpenNotificationSettings: () -> Unit
) {
    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 620.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(Color(0xFF12162A))
                .border(1.dp, DolbyBorder, RoundedCornerShape(20.dp))
                .verticalScroll(rememberScrollState())
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(13.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "后台与系统设置",
                    color = DolbyTextPrimary,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold
                )
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .clip(CircleShape)
                        .background(Color(0xFF1E2440))
                        .clickable { onDismiss() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "关闭",
                        tint = DolbyTextSecondary,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }

            // 1. ADB Enhanced Authorization Guide & One-Tap Copy
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(DolbyCardBg)
                    .border(
                        1.dp,
                        if (enhancedDumpEnabled) DolbyBorder else Color(0xFFFBBF24).copy(alpha = 0.55f),
                        RoundedCornerShape(14.dp)
                    )
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.Terminal,
                            contentDescription = null,
                            tint = DolbyCyan,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "ADB 全应用增强授权引导",
                            color = DolbyTextPrimary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Text(
                        text = if (enhancedDumpEnabled) "已永久激活" else "未授权",
                        color = if (enhancedDumpEnabled) Color(0xFF4ADE80) else Color(0xFFFBBF24),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                Text(
                    text = "换手机或重装后若忘记如何授权，点此查看完整步骤，支持一键复制 ADB 命令或直接复制发给任意 AI 助手的指令。",
                    color = DolbyTextSecondary,
                    fontSize = 11.sp
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFF0B1324))
                        .border(1.dp, DolbyCyan.copy(alpha = 0.5f), RoundedCornerShape(10.dp))
                        .clickable { onOpenAdbGuide() }
                        .padding(vertical = 9.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "打开 ADB 授权教程与一键复制",
                        color = DolbyCyan,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            // 2. Hide from Recents (Default ON)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(DolbyCardBg)
                    .border(1.dp, DolbyBorder, RoundedCornerShape(14.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.VisibilityOff,
                        contentDescription = null,
                        tint = DolbyCyan,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Column {
                        Text(
                            text = "隐藏最近任务后台卡片",
                            color = DolbyTextPrimary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "默认开启：防误划杀后台，避免进程重启二次挂载，音效零耗电常驻",
                            color = DolbyTextSecondary,
                            fontSize = 11.sp
                        )
                    }
                }
                Spacer(modifier = Modifier.width(8.dp))
                Switch(
                    checked = excludeFromRecents,
                    onCheckedChange = onToggleExcludeFromRecents,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color(0xFF04131D),
                        checkedTrackColor = DolbyCyan
                    )
                )
            }

            // 3. Battery Optimization & vivo Background Power
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(DolbyCardBg)
                    .border(1.dp, DolbyBorder, RoundedCornerShape(14.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.BatteryChargingFull,
                            contentDescription = null,
                            tint = DolbyCyan,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "允许后台高耗电 / 电池优化",
                            color = DolbyTextPrimary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Text(
                        text = if (isBatteryOptimizationIgnored) "白名单已开" else "建议开启",
                        color = if (isBatteryOptimizationIgnored) Color(0xFF4ADE80) else Color(0xFFFBBF24),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                Text(
                    text = "防止系统冻结后台导致插拔耳机或切歌不自动跟随（本应用待机 0% 耗电）",
                    color = DolbyTextSecondary,
                    fontSize = 11.sp
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xFF0B1324))
                            .border(1.dp, DolbyCyan.copy(alpha = 0.5f), RoundedCornerShape(10.dp))
                            .clickable { onRequestIgnoreBatteryOptimization() }
                            .padding(vertical = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "忽略电池优化",
                            color = DolbyCyan,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xFF0B1324))
                            .border(1.dp, DolbyBorder, RoundedCornerShape(10.dp))
                            .clickable { onOpenAppDetailsSettings() }
                            .padding(vertical = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "应用详情(vivo电量)",
                            color = DolbyTextPrimary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }

            // 4. Notification Bar Visibility
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(DolbyCardBg)
                    .border(1.dp, DolbyBorder, RoundedCornerShape(14.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.NotificationsOff,
                            contentDescription = null,
                            tint = DolbyCyan,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "隐藏通知栏常驻图标",
                            color = DolbyTextPrimary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Text(
                        text = if (areNotificationsVisible) "当前显示中" else "已隐藏",
                        color = if (areNotificationsVisible) DolbyTextSecondary else Color(0xFF4ADE80),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                Text(
                    text = "点下方按钮关闭通知显示后，状态栏将彻底干净，不影响后台音效运行（请配合允许后台高耗电）",
                    color = DolbyTextSecondary,
                    fontSize = 11.sp
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFF0B1324))
                        .border(1.dp, DolbyBorder, RoundedCornerShape(10.dp))
                        .clickable { onOpenNotificationSettings() }
                        .padding(vertical = 9.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "前往系统通知设置（可关闭显示）",
                        color = DolbyCyan,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            Text(
                text = "已内置苹果原厂 -9.5 dB 前置无损数字余量：彻底消除 0 dBFS 限幅器削顶，外放释放 141Hz 原生澎湃低音，插耳机默认自动直通原声。",
                color = DolbyTextSecondary.copy(alpha = 0.85f),
                fontSize = 10.5.sp
            )
        }
    }
}

@Composable
private fun AdbGuideDialog(
    enhancedDumpEnabled: Boolean,
    onRebindDsp: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    var copiedFeedback by remember { mutableStateOf("") }

    fun copyToClipboard(label: String, content: String, feedback: String) {
        try {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText(label, content))
            copiedFeedback = feedback
        } catch (_: Throwable) {
        }
    }

    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 630.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(Color(0xFF12162A))
                .border(1.dp, DolbyBorder, RoundedCornerShape(20.dp))
                .verticalScroll(rememberScrollState())
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Rounded.Terminal,
                        contentDescription = null,
                        tint = DolbyCyan,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "ADB 全应用增强授权指南",
                        color = DolbyTextPrimary,
                        fontSize = 15.5.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .clip(CircleShape)
                        .background(Color(0xFF1E2440))
                        .clickable { onDismiss() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "关闭",
                        tint = DolbyTextSecondary,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }

            // Live Status Banner
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (enhancedDumpEnabled) Color(0xFF0B241A) else Color(0xFF231C0E))
                    .border(
                        1.dp,
                        if (enhancedDumpEnabled) Color(0xFF4ADE80).copy(alpha = 0.45f)
                        else Color(0xFFFBBF24).copy(alpha = 0.45f),
                        RoundedCornerShape(10.dp)
                    )
                    .padding(horizontal = 12.dp, vertical = 9.dp)
            ) {
                Text(
                    text = if (enhancedDumpEnabled) {
                        "当前状态：已激活（拔掉数据线、重启手机均永久有效）"
                    } else {
                        "当前状态：未授权（QQ音乐/网易云等深缓冲播放器需授权一次）"
                    },
                    color = if (enhancedDumpEnabled) Color(0xFF4ADE80) else Color(0xFFFBBF24),
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }

            // Step-by-step instructions
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(DolbyCardBg)
                    .border(1.dp, DolbyBorder, RoundedCornerShape(12.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                Text(
                    text = "为什么需要授权？",
                    color = DolbyTextPrimary,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "QQ 音乐、网易云等播放器采用省电深缓冲专线（DEEP_BUFFER），物理绕过了安卓普通全局混音。免 Root 下只需授予一次系统 DUMP 读取权限，软件即可自动捕获全手机所有播放器的音频通道。",
                    color = DolbyTextSecondary,
                    fontSize = 11.sp
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "操作步骤（全程 1 分钟，仅需做一次）：",
                    color = DolbyTextPrimary,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "1. 手机打开「设置 → 关于手机 → 软件信息 → 连点 7 次版本号」开启开发者选项；\n" +
                        "2. 返回进入「系统管理/更多设置 → 开发者选项」，打开「USB 调试」，用数据线连接电脑并在手机弹窗点允许；\n" +
                        "3. 最简单方式：点下方「复制发给 AI 助手的指令」，粘贴到电脑任意支持命令行的 AI 对话中让它自动执行；或点「复制纯 ADB 命令」自己在电脑终端运行；\n" +
                        "4. 授权写死在系统中，完成后直接拔线即可，关机重启永不失效（仅卸载重装本软件后需再运行一次）。",
                    color = DolbyTextSecondary,
                    fontSize = 11.sp
                )
            }

            // Command Box
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFF080B16))
                    .border(1.dp, Color(0xFF1E294B), RoundedCornerShape(12.dp))
                    .padding(11.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = "ADB 授权命令（包名 com.yoga.dolbyatmos）：",
                    color = DolbyCyan,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = ADB_PURE_COMMANDS,
                    color = Color(0xFFD6E4FF),
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    lineHeight = 14.5.sp
                )
            }

            if (copiedFeedback.isNotEmpty()) {
                Text(
                    text = copiedFeedback,
                    color = Color(0xFF4ADE80),
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }

            // Copy AI Prompt Button (Primary - tailored for new AI conversations!)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(11.dp))
                    .background(Brush.horizontalGradient(listOf(DolbyCyan, DolbyBlue)))
                    .clickable {
                        copyToClipboard(
                            label = "ADB_AI_Prompt",
                            content = ADB_AI_PROMPT,
                            feedback = "已复制 AI 助手指令！直接粘贴到新对话发给 AI 即可自动完成授权。"
                        )
                    }
                    .padding(vertical = 10.dp, horizontal = 12.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Rounded.ContentCopy,
                    contentDescription = null,
                    tint = Color(0xFF04131D),
                    modifier = Modifier.size(15.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "复制发给 AI 助手的一键指令（推荐）",
                    color = Color(0xFF04131D),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold
                )
            }

            // Copy Raw ADB Command + Refresh Status Row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFF0B1324))
                        .border(1.dp, DolbyCyan.copy(alpha = 0.5f), RoundedCornerShape(10.dp))
                        .clickable {
                            copyToClipboard(
                                label = "ADB_Commands",
                                content = ADB_PURE_COMMANDS,
                                feedback = "已复制纯 ADB 命令，可在电脑 PowerShell / CMD 中直接粘贴执行。"
                            )
                        }
                        .padding(vertical = 9.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "复制纯 ADB 命令",
                        color = DolbyCyan,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFF0B1324))
                        .border(1.dp, DolbyBorder, RoundedCornerShape(10.dp))
                        .clickable {
                            onRebindDsp()
                            copiedFeedback = "已触发重新检测状态（看上方状态栏是否变为绿色已激活）。"
                        }
                        .padding(vertical = 9.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "授权后点此检测",
                        color = DolbyTextPrimary,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        }
    }
}
