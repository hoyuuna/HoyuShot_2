package app.hoyu.shot.ui.components

import android.view.HapticFeedbackConstants
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.*
import app.hoyu.shot.plugin.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hoyu.shot.model.Camera2LevelExplainer
import app.hoyu.shot.model.CameraUiState
import app.hoyu.shot.plugin.tr
import app.hoyu.shot.updater.UpdateCheckResult
import app.hoyu.shot.updater.UpdateManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

@Composable
fun AdvancedSettingsDialog(
    visible: Boolean,
    scrollToUpdates: Boolean = false,
    uiState: CameraUiState,
    previewBoundsInRoot: Rect = Rect.Zero,
    onJpegQualityChanged: (Int) -> Unit,
    onToggleMirrorSelfie: () -> Unit,
    onAntibandingChanged: (String) -> Unit,
    onTapActionChanged: (String) -> Unit,
    onHoldActionChanged: (String) -> Unit,
    onVolumeUpActionChanged: (String) -> Unit,
    onVolumeDownActionChanged: (String) -> Unit,
    onCameraSoundChanged: (String) -> Unit,
    onUiHapticsChanged: (String) -> Unit,
    onToggleUiBlur: () -> Unit = {},
    onToggleAutoUpdateCheck: () -> Unit,
    onTogglePreReleaseUpdate: () -> Unit,
    onToggleTeleZoomFallback: () -> Unit = {},
    onToggleExifSoftwareTag: () -> Unit = {},
    onToggleHqViewport: () -> Unit = {},
    onToggleZeroShutterLag: () -> Unit = {},
    onToggleDynamicZsl: () -> Unit = {},
    onZslBufferFpsChanged: (Int) -> Unit = {},
    pluginManager: app.hoyu.shot.plugin.PluginManager? = null,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val view = LocalView.current
    val uiHapticsEnabled = LocalUiHapticsEnabled.current
    val shape = RoundedCornerShape(2.dp)
    val scrollState = rememberScrollState()
    val scope = rememberCoroutineScope()

    val updateManager = remember { UpdateManager(context) }
    var isCheckingUpdate by remember { mutableStateOf(false) }
    var updateResult by remember { mutableStateOf<UpdateCheckResult?>(null) }
    var downloadProgress by remember { mutableStateOf<Int?>(null) }
    var downloadProgressText by remember { mutableStateOf("") }
    var downloadedApkFile by remember { mutableStateOf<File?>(null) }
    var isHardwareLevelDialogVisible by remember { mutableStateOf(false) }

    // Plugin Management state
    val installedPlugins by (pluginManager?.installedPlugins ?: remember { kotlinx.coroutines.flow.MutableStateFlow(emptyList()) }).collectAsState()
    var isAddPluginDialogVisible by remember { mutableStateOf(false) }
    var pluginGitUrlInput by remember { mutableStateOf("") }
    var pluginInstallStatus by remember { mutableStateOf<String?>(null) }
    var isInstallingPlugin by remember { mutableStateOf(false) }
    var updatingPluginId by remember { mutableStateOf<String?>(null) }
    var selectedPluginForConfig by remember { mutableStateOf<app.hoyu.shot.plugin.PluginInstance?>(null) }

    // Auto-check updates for installed plugins when dialog opens
    LaunchedEffect(visible) {
        if (visible && pluginManager != null) {
            pluginManager.checkForPluginUpdates()
        }
    }

    LaunchedEffect(visible, scrollToUpdates) {
        if (visible && scrollToUpdates) {
            delay(250)
            scrollState.animateScrollTo(scrollState.maxValue)
            if (updateResult == null && !isCheckingUpdate) {
                isCheckingUpdate = true
                scope.launch {
                    val res = updateManager.checkForUpdates(includePreRelease = uiState.isPreReleaseUpdateEnabled)
                    updateResult = res
                    isCheckingUpdate = false
                    delay(120)
                    scrollState.animateScrollTo(scrollState.maxValue)
                }
            }
        }
    }

    // Fixed portrait modal with smooth scale + fade + slide open/close animation
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(200)) + scaleIn(tween(200), initialScale = 0.92f) + slideInVertically(tween(200), initialOffsetY = { it / 10 }),
        exit = fadeOut(tween(150)) + scaleOut(tween(150), targetScale = 0.92f) + slideOutVertically(tween(150), targetOffsetY = { it / 10 }),
        modifier = modifier.fillMaxSize()
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xCC000000))
                .clickable(
                    indication = null,
                    interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
                ) {
                    onDismiss()
                },
            contentAlignment = Alignment.Center
        ) {
            PopupGlassContainer(
                shape = shape,
                isBlurEnabled = uiState.isUiBlurEnabled,
                blurredBackdrop = uiState.blurredBackdrop,
                previewBoundsInRoot = previewBoundsInRoot,
                rotationDegrees = 0f,
                modifier = Modifier
                    .fillMaxWidth(0.92f)
                    .fillMaxHeight(0.88f)
                    .clickable(
                        indication = null,
                        interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
                    ) {
                        // Prevent dismiss when clicking inside dialog
                    }
            ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(18.dp)
                    .verticalScroll(scrollState),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "SYS // ADVANCED CONFIG",
                        color = Color(0xFFFAFAFA),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Black,
                        fontFamily = FontFamily.Monospace,
                        letterSpacing = 1.sp
                    )

                    Box(
                        modifier = Modifier
                            .clip(shape)
                            .background(Color(0xFF18181B))
                            .border(1.dp, Color(0xFF27272A), shape)
                            .clickable {
                                view.triggerUiHaptic(uiHapticsEnabled)
                                onDismiss()
                            }
                            .padding(horizontal = 8.dp, vertical = 5.dp)
                    ) {
                        Text(
                            text = "[ESC]",
                            color = Color(0xFFA1A1AA),
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }

                HorizontalDivider(color = Color(0xFF27272A), thickness = 1.dp)

                // ==========================================
                // SECTION 1: CAPTURE & SENSOR
                // ==========================================
                SectionHeader("01 // CAPTURE & SENSOR")

                // Hardware Compatibility Card
                val hwLevelName = uiState.capabilities?.hardwareLevelName ?: "UNKNOWN"
                val levelInfo = remember(hwLevelName) { Camera2LevelExplainer.getLevelInfo(hwLevelName) }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(shape)
                        .background(Color(0xFF18181B))
                        .border(1.dp, Color(0xFF27272A), shape)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "HARDWARE COMPATIBILITY",
                            color = Color(0xFFFAFAFA),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace
                        )
                        Text(
                            text = "SENSOR ID: ${uiState.currentCameraId} • ${levelInfo.title}",
                            color = Color(0xFF71717A),
                            fontSize = 9.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }

                    Button(
                        onClick = {
                            view.triggerUiHaptic(uiHapticsEnabled)
                            isHardwareLevelDialogVisible = true
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(34.dp),
                        shape = shape,
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF27272A))
                    ) {
                        Text(
                            text = "CHECK SENSOR DETAILS & TIERS",
                            color = Color(0xFFFAFAFA),
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }

                // JPEG Quality
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "JPEG COMPRESSION",
                            color = Color(0xFFFAFAFA),
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace
                        )
                        Text(
                            text = "${uiState.jpegQuality}% ${if (uiState.jpegQuality == 95) "(REC)" else ""}",
                            color = if (uiState.jpegQuality == 95) Color(0xFFE11D48) else Color(0xFFA1A1AA),
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf(50, 75, 90, 95, 99, 100).forEach { q ->
                            val isSelected = uiState.jpegQuality == q
                            ChipItem(
                                label = if (q == 95) "95% (REC)" else "$q%",
                                isSelected = isSelected,
                                onClick = {
                                    view.triggerUiHaptic(uiHapticsEnabled)
                                    onJpegQualityChanged(q)
                                }
                            )
                        }
                    }
                }

                // Mirror Front Camera Toggle
                SettingsToggleRow(
                    title = "MIRROR FRONT CAMERA",
                    subtitle = if (uiState.isMirrorSelfie) "Save selfies mirrored as previewed" else "Save standard non-mirrored photo",
                    isActive = uiState.isMirrorSelfie,
                    onToggle = onToggleMirrorSelfie
                )

                // Aux Lens Zoom Fallback (Ultrawide & Telephoto HAL bypass)
                SettingsToggleRow(
                    title = "AUX LENS ZOOM FALLBACK",
                    subtitle = if (uiState.isTeleZoomFallbackEnabled) "Last resort bypass: simulates auxiliary lenses via primary camera zoom if physical sensor access is blocked by HAL" else "Standard physical sensor switch (reverts to 1x without zoom if blocked by HAL)",
                    isActive = uiState.isTeleZoomFallbackEnabled,
                    onToggle = onToggleTeleZoomFallback
                )

                // EXIF Software Signature Toggle ("Hoyuuna HoyuShot")
                SettingsToggleRow(
                    title = "EXIF SOFTWARE SIGNATURE",
                    subtitle = if (uiState.isExifSoftwareTagEnabled) "Write Software: Hoyuuna HoyuShot into saved photo EXIF" else "Keep EXIF Software tag blank (default HAL output)",
                    isActive = uiState.isExifSoftwareTagEnabled,
                    onToggle = onToggleExifSoftwareTag
                )

                // Antibanding Mode
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "ANTIBANDING",
                        color = Color(0xFFFAFAFA),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf("OFF" to "OFF", "AUTO" to "AUTO", "50HZ" to "50Hz", "60HZ" to "60Hz").forEach { (mode, label) ->
                            val isSelected = uiState.antibandingMode.equals(mode, ignoreCase = true)
                            ChipItem(
                                label = label,
                                isSelected = isSelected,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    view.triggerUiHaptic(uiHapticsEnabled)
                                    onAntibandingChanged(mode)
                                }
                            )
                        }
                    }
                }

                // HoyuShot Zero Miss Toggle
                SettingsToggleRow(
                    title = "HOYUSHOT ZERO MISS",
                    subtitle = if (uiState.isZeroShutterLagEnabled) "Burst-buffers frames into RAM to capture the exact instant finger touches shutter. Warning: High RAM, CPU, battery usage & causes device heating." else "Standard capture pipeline without background frame buffering",
                    isActive = uiState.isZeroShutterLagEnabled,
                    onToggle = onToggleZeroShutterLag
                )

                // Dynamic HZM Toggle (Focus-gated buffer)
                SettingsToggleRow(
                    title = "DYNAMIC HZM",
                    subtitle = when {
                        !uiState.isZeroShutterLagEnabled -> "Requires HOYUSHOT ZERO MISS to be enabled"
                        uiState.isDynamicZslEnabled -> "Only buffers frames when focus is locked or actively tracking; saves battery & reduces heat"
                        else -> "Continuously buffers frames regardless of focus state"
                    },
                    isActive = uiState.isDynamicZslEnabled,
                    enabled = uiState.isZeroShutterLagEnabled,
                    onToggle = onToggleDynamicZsl
                )

                // HZM buffer FPS (custom)
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val hzmEnabled = uiState.isZeroShutterLagEnabled
                    var fpsDraft by remember(uiState.zslBufferFps) { mutableStateOf(uiState.zslBufferFps.toFloat()) }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "HZM BUFFER FPS",
                            color = if (hzmEnabled) Color(0xFFFAFAFA) else Color(0xFF52525B),
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace
                        )
                        Text(
                            text = "${fpsDraft.toInt()} FPS${if (fpsDraft.toInt() == 18) " (REC)" else ""}",
                            color = if (hzmEnabled && fpsDraft.toInt() == 18) Color(0xFFE11D48) else Color(0xFFA1A1AA),
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                    Text(
                        text = if (hzmEnabled) {
                            "Frames kept per second for instant capture. Higher = closer to touch instant, more heat & battery. Capped by preview fps"
                        } else {
                            "Requires HOYUSHOT ZERO MISS to be enabled"
                        },
                        color = Color(0xFF71717A),
                        fontSize = 9.sp,
                        fontFamily = FontFamily.Monospace
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf(10, 15, 18, 24, 30, 60).forEach { fps ->
                            ChipItem(
                                label = "$fps",
                                isSelected = uiState.zslBufferFps == fps,
                                onClick = {
                                    if (hzmEnabled) {
                                        view.triggerUiHaptic(uiHapticsEnabled)
                                        onZslBufferFpsChanged(fps)
                                    }
                                }
                            )
                        }
                    }
                    Slider(
                        value = fpsDraft,
                        onValueChange = { fpsDraft = it },
                        onValueChangeFinished = { onZslBufferFpsChanged(fpsDraft.toInt()) },
                        valueRange = 1f..60f,
                        steps = 58,
                        enabled = hzmEnabled,
                        colors = SliderDefaults.colors(
                            thumbColor = Color(0xFFE11D48),
                            activeTrackColor = Color(0xFFE11D48),
                            inactiveTrackColor = Color(0xFF27272A),
                            activeTickColor = Color.Transparent,
                            inactiveTickColor = Color.Transparent
                        )
                    )
                }

                HorizontalDivider(color = Color(0xFF27272A), thickness = 1.dp)

                // ==========================================
                // SECTION 2: GESTURES & HARDWARE KEYS
                // ==========================================
                SectionHeader("02 // GESTURES & HARDWARE KEYS")

                // Tap Viewport Action
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "TAP VIEWPORT",
                        color = Color(0xFFFAFAFA),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf("OFF" to "OFF", "FOCUS" to "FOCUS", "AE" to "SPOT AE", "SHUTTER" to "SHUTTER").forEach { (action, label) ->
                            val isSelected = uiState.tapAction.equals(action, ignoreCase = true)
                            ChipItem(
                                label = label,
                                isSelected = isSelected,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    view.triggerUiHaptic(uiHapticsEnabled)
                                    onTapActionChanged(action)
                                }
                            )
                        }
                    }
                }

                // Hold Viewport Action
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "HOLD VIEWPORT",
                        color = Color(0xFFFAFAFA),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf("OFF" to "OFF", "FOCUS" to "FOCUS", "AE" to "SPOT AE", "SHUTTER" to "SHUTTER").forEach { (action, label) ->
                            val isSelected = uiState.holdAction.equals(action, ignoreCase = true)
                            ChipItem(
                                label = label,
                                isSelected = isSelected,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    view.triggerUiHaptic(uiHapticsEnabled)
                                    onHoldActionChanged(action)
                                }
                            )
                        }
                    }
                }

                // Volume Up Key
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "VOLUME UP KEY",
                        color = Color(0xFFFAFAFA),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf("OFF" to "OFF", "SHUTTER" to "SHUTTER", "AE_LOCK" to "AE LOCK", "EV" to "+/- EV", "ZOOM" to "+/- ZOOM").forEach { (action, label) ->
                            val isSelected = uiState.volumeUpAction.equals(action, ignoreCase = true)
                            ChipItem(
                                label = label,
                                isSelected = isSelected,
                                onClick = {
                                    view.triggerUiHaptic(uiHapticsEnabled)
                                    onVolumeUpActionChanged(action)
                                }
                            )
                        }
                    }
                }

                // Volume Down Key
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "VOLUME DOWN KEY",
                        color = Color(0xFFFAFAFA),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf("OFF" to "OFF", "SHUTTER" to "SHUTTER", "AE_LOCK" to "AE LOCK", "EV" to "+/- EV", "ZOOM" to "+/- ZOOM").forEach { (action, label) ->
                            val isSelected = uiState.volumeDownAction.equals(action, ignoreCase = true)
                            ChipItem(
                                label = label,
                                isSelected = isSelected,
                                onClick = {
                                    view.triggerUiHaptic(uiHapticsEnabled)
                                    onVolumeDownActionChanged(action)
                                }
                            )
                        }
                    }
                }

                HorizontalDivider(color = Color(0xFF27272A), thickness = 1.dp)

                // ==========================================
                // SECTION 3: FEEDBACK & INTERACTION
                // ==========================================
                SectionHeader("03 // FEEDBACK & INTERACTION")

                // Shutter Feedback (Strictly OFF / VIBRATE)
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "SHUTTER FEEDBACK",
                        color = Color(0xFFFAFAFA),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf("OFF" to "OFF", "VIBRATE" to "VIBRATE").forEach { (mode, label) ->
                            val isSelected = uiState.cameraSoundMode.equals(mode, ignoreCase = true)
                            ChipItem(
                                label = label,
                                isSelected = isSelected,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    view.triggerUiHaptic(uiHapticsEnabled)
                                    onCameraSoundChanged(mode)
                                }
                            )
                        }
                    }
                }

                // UI Haptic Feedback (Strictly OFF / VIBRATE)
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "UI HAPTIC FEEDBACK",
                        color = Color(0xFFFAFAFA),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf("OFF" to "OFF", "VIBRATE" to "VIBRATE").forEach { (mode, label) ->
                            val isSelected = uiState.uiHapticsMode.equals(mode, ignoreCase = true)
                            ChipItem(
                                label = label,
                                isSelected = isSelected,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    view.triggerUiHaptic(uiHapticsEnabled)
                                    onUiHapticsChanged(mode)
                                }
                            )
                        }
                    }
                }

                // HQ Viewport Toggle
                SettingsToggleRow(
                    title = "HQ VIEWPORT",
                    subtitle = if (uiState.isHqViewportEnabled) "Sharp high-res viewfinder (light NR/edge); photo capture keeps full quality" else "Zero-latency raw preview (lower res, NR/edge OFF on viewfinder only)",
                    isActive = uiState.isHqViewportEnabled,
                    onToggle = onToggleHqViewport
                )

                HorizontalDivider(color = Color(0xFF27272A), thickness = 1.dp)

                // ==========================================
                // SECTION 4: PLUGINS & EXTENSIONS
                // ==========================================
                if (pluginManager != null) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        SectionHeader("04 // PLUGINS & EXTENSIONS")
                        Text(
                            text = "Install custom plugins from any public Git repository",
                            color = Color(0xFF71717A),
                            fontSize = 8.sp,
                            fontFamily = FontFamily.Monospace,
                            lineHeight = 11.sp
                        )
                    }

                    Button(
                        onClick = {
                            view.triggerUiHaptic(uiHapticsEnabled)
                            isAddPluginDialogVisible = true
                            pluginInstallStatus = null
                            pluginGitUrlInput = ""
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF18181B)),
                        border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF27272A)),
                        shape = shape,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "+ INSTALL PLUGIN",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFFE11D48),
                            fontFamily = FontFamily.Monospace
                        )
                    }

                    if (installedPlugins.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .border(1.dp, Color(0xFF27272A), shape)
                                .background(Color(0xFF0F0F12))
                                .padding(12.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "NO PLUGINS INSTALLED",
                                color = Color(0xFF52525B),
                                fontSize = 9.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    } else {
                        Column(
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            installedPlugins.forEach { plugin ->
                                Card(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = shape,
                                    colors = CardDefaults.cardColors(containerColor = Color(0xFF18181B)),
                                    border = androidx.compose.foundation.BorderStroke(1.dp, if (plugin.isEnabled) Color(0xFFE11D48) else Color(0xFF27272A))
                                ) {
                                    Column(modifier = Modifier.padding(10.dp)) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = plugin.manifest.name.uppercase(),
                                                    color = Color.White,
                                                    fontSize = 11.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    fontFamily = FontFamily.Monospace
                                                )
                                                Text(
                                                    text = "v${plugin.manifest.version} • by ${plugin.manifest.author}",
                                                    color = Color(0xFF71717A),
                                                    fontSize = 8.sp,
                                                    fontFamily = FontFamily.Monospace
                                                )
                                            }
                                            Box(
                                                modifier = Modifier
                                                    .clip(shape)
                                                    .background(if (plugin.isEnabled) Color(0xFFE11D48) else Color(0xFF27272A))
                                                    .clickable {
                                                        view.triggerUiHaptic(uiHapticsEnabled)
                                                        pluginManager.togglePlugin(plugin.manifest.id, !plugin.isEnabled)
                                                    }
                                                    .padding(horizontal = 8.dp, vertical = 4.dp)
                                            ) {
                                                Text(
                                                    text = if (plugin.isEnabled) "ACTIVE" else "DISABLED",
                                                    color = Color.White,
                                                    fontSize = 8.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    fontFamily = FontFamily.Monospace
                                                )
                                            }
                                        }

                                        if (plugin.manifest.description.isNotBlank()) {
                                            Spacer(modifier = Modifier.height(4.dp))
                                            Text(
                                                text = plugin.manifest.description,
                                                color = Color(0xFFA1A1AA),
                                                fontSize = 9.sp,
                                                lineHeight = 12.sp
                                            )
                                        }

                                        Spacer(modifier = Modifier.height(8.dp))
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            Button(
                                                onClick = {
                                                    view.triggerUiHaptic(uiHapticsEnabled)
                                                    selectedPluginForConfig = plugin
                                                },
                                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF27272A)),
                                                shape = shape,
                                                modifier = Modifier.weight(1f),
                                                contentPadding = PaddingValues(vertical = 4.dp)
                                            ) {
                                                Text("SETTINGS", fontSize = 9.sp, fontFamily = FontFamily.Monospace, color = Color.White)
                                            }
                                            Button(
                                                onClick = {
                                                    view.triggerUiHaptic(uiHapticsEnabled)
                                                    pluginManager.deletePlugin(plugin.manifest.id)
                                                },
                                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF3F1B22)),
                                                shape = shape,
                                                modifier = Modifier.weight(1f),
                                                contentPadding = PaddingValues(vertical = 4.dp)
                                            ) {
                                                Text("DELETE", fontSize = 9.sp, fontFamily = FontFamily.Monospace, color = Color(0xFFFF5252))
                                            }
                                        }

                                        // Update Action button if a newer version is detected on Git repository
                                        if (plugin.updateAvailableVersion != null) {
                                            Spacer(modifier = Modifier.height(6.dp))
                                            val isUpdatingThis = updatingPluginId == plugin.manifest.id
                                            Button(
                                                onClick = {
                                                    view.triggerUiHaptic(uiHapticsEnabled)
                                                    updatingPluginId = plugin.manifest.id
                                                    scope.launch {
                                                        pluginManager.updatePlugin(plugin.manifest.id) {}
                                                        updatingPluginId = null
                                                    }
                                                },
                                                enabled = !isUpdatingThis,
                                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFE11D48)),
                                                shape = shape,
                                                modifier = Modifier.fillMaxWidth(),
                                                contentPadding = PaddingValues(vertical = 4.dp)
                                            ) {
                                                Text(
                                                    text = if (isUpdatingThis) "UPDATING..." else "UPDATE AVAILABLE (v${plugin.updateAvailableVersion})",
                                                    fontSize = 9.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    fontFamily = FontFamily.Monospace,
                                                    color = Color.White
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))
                    HorizontalDivider(color = Color(0xFF27272A), thickness = 1.dp)
                }

                // ==========================================
                // SECTION 5: SYSTEM UPDATES
                // ==========================================
                SectionHeader("05 // SYSTEM UPDATES")

                // Update Action Card
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(shape)
                        .background(Color(0xFF18181B))
                        .border(1.dp, Color(0xFF27272A), shape)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text(
                                text = "OTA UPDATE MANAGER",
                                color = Color(0xFFFAFAFA),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace
                            )
                            Text(
                                text = "Current installed: v${updateManager.currentVersionName}",
                                color = Color(0xFF71717A),
                                fontSize = 9.sp,
                                fontFamily = FontFamily.Monospace
                            )
                        }

                        Button(
                            onClick = {
                                view.triggerUiHaptic(uiHapticsEnabled)
                                isCheckingUpdate = true
                                updateResult = null
                                downloadProgress = null
                                scope.launch {
                                    val res = updateManager.checkForUpdates(includePreRelease = uiState.isPreReleaseUpdateEnabled)
                                    updateResult = res
                                    isCheckingUpdate = false
                                }
                            },
                            enabled = !isCheckingUpdate && downloadProgress == null,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFFE11D48),
                                disabledContainerColor = Color(0xFF27272A)
                            ),
                            shape = shape,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                        ) {
                            if (isCheckingUpdate) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(12.dp),
                                    color = Color.White,
                                    strokeWidth = 2.dp
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("CHECKING...", fontSize = 9.sp, fontFamily = FontFamily.Monospace)
                            } else {
                                Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(12.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("CHECK", fontSize = 9.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                            }
                        }
                    }

                    // Result Display
                    when (val res = updateResult) {
                        is UpdateCheckResult.LatestVersion -> {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(shape)
                                    .background(Color(0x2210B981))
                                    .border(1.dp, Color(0xFF10B981), shape)
                                    .padding(8.dp)
                            ) {
                                Text(
                                    text = "✓ App is up to date (${res.currentVersion}).",
                                    color = Color(0xFF10B981),
                                    fontSize = 10.sp,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                        }
                        is UpdateCheckResult.Error -> {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(shape)
                                    .background(Color(0x22EF4444))
                                    .border(1.dp, Color(0xFFEF4444), shape)
                                    .padding(8.dp)
                            ) {
                                Text(
                                    text = "✕ ${res.message}",
                                    color = Color(0xFFEF4444),
                                    fontSize = 10.sp,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                        }
                        is UpdateCheckResult.UpdateAvailable -> {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(shape)
                                    .background(Color(0x22E11D48))
                                    .border(1.dp, Color(0xFFE11D48), shape)
                                    .padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "UPDATE AVAILABLE: ${res.info.tagName}",
                                        color = Color(0xFFFF4D6D),
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Black,
                                        fontFamily = FontFamily.Monospace
                                    )
                                    if (res.info.isPreRelease) {
                                        Text(
                                            text = "[PRE-RELEASE]",
                                            color = Color(0xFFF59E0B),
                                            fontSize = 9.sp,
                                            fontFamily = FontFamily.Monospace
                                        )
                                    }
                                }

                                if (res.info.changelog.isNotBlank()) {
                                    Text(
                                        text = res.info.changelog.take(200),
                                        color = Color(0xFFA1A1AA),
                                        fontSize = 9.sp,
                                        fontFamily = FontFamily.Monospace,
                                        maxLines = 4
                                    )
                                }

                                // Download & Install Button or Progress
                                if (downloadProgress != null) {
                                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        LinearProgressIndicator(
                                            progress = (downloadProgress ?: 0) / 100f,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(6.dp)
                                                .clip(shape),
                                            color = Color(0xFFE11D48),
                                            trackColor = Color(0xFF27272A)
                                        )
                                        Text(
                                            text = downloadProgressText,
                                            color = Color(0xFFFAFAFA),
                                            fontSize = 9.sp,
                                            fontFamily = FontFamily.Monospace
                                        )
                                    }
                                } else if (downloadedApkFile != null) {
                                    Button(
                                        onClick = {
                                            view.triggerUiHaptic(uiHapticsEnabled)
                                            updateManager.installApk(downloadedApkFile!!)
                                        },
                                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF10B981)),
                                        shape = shape,
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Icon(Icons.Default.SystemUpdate, contentDescription = null, modifier = Modifier.size(14.dp))
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text("INSTALL APK", fontSize = 10.sp, fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace)
                                    }
                                } else {
                                    Button(
                                        onClick = {
                                            view.triggerUiHaptic(uiHapticsEnabled)
                                            scope.launch {
                                                downloadProgress = 0
                                                downloadProgressText = "Connecting..."
                                                val apk = updateManager.downloadApk(
                                                    downloadUrl = res.info.downloadUrl,
                                                    versionTag = res.info.tagName
                                                ) { bytesRead, totalBytes, percent ->
                                                    downloadProgress = percent
                                                    val readMb = bytesRead / (1024f * 1024f)
                                                    val totalMb = if (totalBytes > 0) totalBytes / (1024f * 1024f) else 0f
                                                    downloadProgressText = if (totalBytes > 0) {
                                                        "Downloading: $percent% [${String.format(java.util.Locale.US, "%.1f", readMb)} / ${String.format(java.util.Locale.US, "%.1f", totalMb)} MB]"
                                                    } else {
                                                        "Downloading: ${String.format(java.util.Locale.US, "%.1f", readMb)} MB"
                                                    }
                                                }
                                                downloadProgress = null
                                                if (apk != null && apk.exists()) {
                                                    downloadedApkFile = apk
                                                    updateManager.installApk(apk)
                                                } else {
                                                    downloadProgressText = "Download failed, please try again."
                                                }
                                            }
                                        },
                                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFE11D48)),
                                        shape = shape,
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Icon(Icons.Default.SystemUpdate, contentDescription = null, modifier = Modifier.size(14.dp))
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text("DOWNLOAD & INSTALL", fontSize = 10.sp, fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace)
                                    }
                                }
                            }
                        }
                        null -> {}
                    }
                }

                // Auto update check toggle
                SettingsToggleRow(
                    title = "CHECK UPDATES ON BOOT",
                    subtitle = if (uiState.isAutoUpdateCheckEnabled) "Automatically checks GitHub on app launch" else "Check manually only",
                    isActive = uiState.isAutoUpdateCheckEnabled,
                    onToggle = onToggleAutoUpdateCheck
                )

                // Pre-release toggle
                SettingsToggleRow(
                    title = "INCLUDE PRE-RELEASES",
                    subtitle = if (uiState.isPreReleaseUpdateEnabled) "Receive early builds from GitHub CI/CD" else "Stable releases only",
                    isActive = uiState.isPreReleaseUpdateEnabled,
                    onToggle = onTogglePreReleaseUpdate
                )

                Spacer(modifier = Modifier.height(10.dp))

                // Footer exactly as requested
                Text(
                    text = "HoyuShot • Made with love by Hoyuuna",
                    color = Color(0xFF71717A),
                    fontSize = 9.sp,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(bottom = 12.dp)
                )
            }
            }
        }
    }

    if (isHardwareLevelDialogVisible) {
        CameraHardwareLevelDialog(
            visible = isHardwareLevelDialogVisible,
            capabilities = uiState.capabilities,
            availableLenses = uiState.availableLenses,
            currentCameraId = uiState.currentCameraId,
            onDismiss = { isHardwareLevelDialogVisible = false }
        )
    }

    // Dialog: Plugin Settings Custom Config Sheet (Overlaid with same dimensions as Advanced Settings)
    var cachedPluginForDialog by remember { mutableStateOf<app.hoyu.shot.plugin.PluginInstance?>(null) }
    if (selectedPluginForConfig != null) {
        cachedPluginForDialog = selectedPluginForConfig
    }
    val pluginToShow = selectedPluginForConfig ?: cachedPluginForDialog

    if (pluginManager != null && pluginToShow != null) {
        PluginSettingsDialog(
            visible = selectedPluginForConfig != null,
            plugin = pluginToShow,
            pluginManager = pluginManager,
            uiState = uiState,
            previewBoundsInRoot = previewBoundsInRoot,
            onDismiss = { selectedPluginForConfig = null }
        )
    }

    // Dialog: Install Plugin from Git (Styled identical to CustomModeDialogs)
    if (isAddPluginDialogVisible && pluginManager != null) {
        val keyboardController = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current

        androidx.compose.ui.window.Dialog(onDismissRequest = {
            if (!isInstallingPlugin) {
                keyboardController?.hide()
                isAddPluginDialogVisible = false
            }
        }) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(shape)
                        .background(Color(0xFF09090B))
                        .border(1.dp, Color(0xFF27272A), shape)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "PLUGIN // INSTALL FROM GIT",
                                color = Color(0xFFFAFAFA),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace,
                                letterSpacing = 1.sp
                            )
                            Text(
                                text = "[ESC]",
                                color = Color(0xFFA1A1AA),
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier
                                    .clickable {
                                        if (!isInstallingPlugin) {
                                            keyboardController?.hide()
                                            view.triggerUiHaptic(uiHapticsEnabled)
                                            isAddPluginDialogVisible = false
                                        }
                                    }
                                    .padding(4.dp)
                            )
                        }

                        Text(
                            text = "Enter a public Git repository URL containing plugin.json & index.js",
                            color = Color(0xFF71717A),
                            fontSize = 9.sp,
                            fontFamily = FontFamily.Monospace,
                            lineHeight = 13.sp
                        )

                        // Input Box (Styled identically to Custom Preset Name Input)
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(shape)
                                .background(Color(0xFF141418))
                                .border(1.dp, Color(0xFF3F3F46), shape)
                                .padding(horizontal = 10.dp, vertical = 10.dp)
                        ) {
                            if (pluginGitUrlInput.isEmpty()) {
                                Text(
                                    text = "https://github.com/user/plugin.git",
                                    color = Color(0xFF52525B),
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                            androidx.compose.foundation.text.BasicTextField(
                                value = pluginGitUrlInput,
                                onValueChange = { raw ->
                                    pluginGitUrlInput = raw.replace("\n", "").replace("\r", "")
                                },
                                singleLine = true,
                                cursorBrush = androidx.compose.ui.graphics.SolidColor(Color(0xFFE11D48)),
                                textStyle = androidx.compose.ui.text.TextStyle(
                                    color = Color(0xFFFAFAFA),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = FontFamily.Monospace
                                ),
                                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                                    imeAction = androidx.compose.ui.text.input.ImeAction.Done
                                ),
                                keyboardActions = androidx.compose.foundation.text.KeyboardActions(
                                    onDone = {
                                        keyboardController?.hide()
                                    }
                                ),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }

                        if (!pluginInstallStatus.isNullOrBlank()) {
                            Text(
                                text = pluginInstallStatus ?: "",
                                color = if (pluginInstallStatus!!.startsWith("Error")) Color(0xFFFF5252) else Color(0xFF4CAF50),
                                fontSize = 9.sp,
                                fontFamily = FontFamily.Monospace
                            )
                        }

                        Spacer(modifier = Modifier.height(2.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            // CANCEL Action Button
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(shape)
                                    .background(Color(0xFF18181B))
                                    .border(1.dp, Color(0xFF27272A), shape)
                                    .clickable(enabled = !isInstallingPlugin) {
                                        keyboardController?.hide()
                                        view.triggerUiHaptic(uiHapticsEnabled)
                                        isAddPluginDialogVisible = false
                                    }
                                    .padding(vertical = 10.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "CANCEL",
                                    color = Color(0xFFA1A1AA),
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = FontFamily.Monospace
                                )
                            }

                            // INSTALL Action Button (Red signature button)
                            val isReady = !isInstallingPlugin && pluginGitUrlInput.isNotBlank()
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(shape)
                                    .background(if (isReady) Color(0xFFE11D48) else Color(0x33E11D48))
                                    .border(1.dp, if (isReady) Color(0xFFE11D48) else Color(0xFF27272A), shape)
                                    .clickable(enabled = isReady) {
                                        keyboardController?.hide()
                                        view.triggerUiHaptic(uiHapticsEnabled)
                                        isInstallingPlugin = true
                                        pluginInstallStatus = "Connecting..."
                                        scope.launch {
                                            val res = pluginManager.installPluginFromGit(pluginGitUrlInput.trim()) { status ->
                                                pluginInstallStatus = status
                                            }
                                            isInstallingPlugin = false
                                            res.fold(
                                                onSuccess = { manifest ->
                                                    pluginInstallStatus = "Installed: ${manifest.name}!"
                                                    delay(600)
                                                    isAddPluginDialogVisible = false
                                                },
                                                onFailure = { err ->
                                                    pluginInstallStatus = "Error: ${err.message}"
                                                }
                                            )
                                        }
                                    }
                                    .padding(vertical = 10.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = if (isInstallingPlugin) "INSTALLING..." else "INSTALL",
                                    color = if (isReady) Color.White else Color(0xFF71717A),
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Black,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionHeader(title: String) {
    Text(
        text = title,
        color = Color(0xFFE11D48),
        fontSize = 10.sp,
        fontWeight = FontWeight.Black,
        fontFamily = FontFamily.Monospace,
        letterSpacing = 1.sp
    )
}

@Composable
private fun ChipItem(
    label: String,
    isSelected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val shape = RoundedCornerShape(2.dp)
    Box(
        modifier = modifier
            .clip(shape)
            .background(if (isSelected) Color(0xFFE11D48) else Color(0xFF18181B))
            .border(1.dp, if (isSelected) Color(0xFFE11D48) else Color(0xFF27272A), shape)
            .clickable { onClick() }
            .padding(horizontal = 10.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = if (isSelected) Color.White else Color(0xFFA1A1AA),
            fontSize = 9.sp,
            fontWeight = if (isSelected) FontWeight.Black else FontWeight.Medium,
            fontFamily = FontFamily.Monospace
        )
    }
}

@Composable
private fun SettingsToggleRow(
    title: String,
    subtitle: String,
    isActive: Boolean,
    enabled: Boolean = true,
    onToggle: () -> Unit
) {
    val view = LocalView.current
    val uiHapticsEnabled = LocalUiHapticsEnabled.current
    val shape = RoundedCornerShape(2.dp)
    val backgroundColor = when {
        !enabled -> Color(0xFF141416)
        isActive -> Color(0x22E11D48)
        else -> Color(0xFF18181B)
    }
    val borderColor = when {
        !enabled -> Color(0xFF1F1F23)
        isActive -> Color(0xFFE11D48)
        else -> Color(0xFF27272A)
    }
    val titleColor = when {
        !enabled -> Color(0xFF52525B)
        isActive -> Color(0xFFFF4D6D)
        else -> Color(0xFFFAFAFA)
    }
    val subtitleColor = if (enabled) Color(0xFF71717A) else Color(0xFF3F3F46)
    val pillBgColor = when {
        !enabled -> Color(0xFF202024)
        isActive -> Color(0xFFE11D48)
        else -> Color(0xFF27272A)
    }
    val pillTextColor = if (enabled) Color.White else Color(0xFF52525B)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(backgroundColor)
            .border(1.dp, borderColor, shape)
            .clickable(enabled = enabled) {
                view.triggerUiHaptic(uiHapticsEnabled)
                onToggle()
            }
            .padding(12.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 8.dp)
        ) {
            Text(
                text = title,
                color = titleColor,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = subtitle,
                color = subtitleColor,
                fontSize = 8.sp,
                fontFamily = FontFamily.Monospace
            )
        }

        Box(
            modifier = Modifier
                .clip(shape)
                .background(pillBgColor)
                .padding(horizontal = 9.dp, vertical = 5.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = if (isActive) "ON" else "OFF",
                color = pillTextColor,
                fontSize = 9.sp,
                fontWeight = FontWeight.Black,
                fontFamily = FontFamily.Monospace
            )
        }
    }
}
