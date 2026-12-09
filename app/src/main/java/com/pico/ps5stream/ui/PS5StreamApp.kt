package com.pico.ps5stream.ui

import android.annotation.SuppressLint
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.metallic.chiaki.lib.Codec
import com.metallic.chiaki.lib.DiscoveryHost
import com.metallic.chiaki.lib.PsnCloudDevice
import com.pico.ps5stream.BuildConfig
import com.pico.ps5stream.R
import com.pico.ps5stream.auth.PsnAccountIdHelper
import com.pico.ps5stream.data.ConnectionRoute
import com.pico.ps5stream.data.PicoControllerMode
import com.pico.ps5stream.data.PsnCloudAuth
import com.pico.ps5stream.data.SavedHost
import com.pico.ps5stream.data.StreamSettings
import com.pico.ps5stream.input.PicoControllerLinkState
import com.pico.ps5stream.stream.AutoConnectPending
import com.pico.ps5stream.stream.Ps5StreamCoordinator
import com.pico.ps5stream.stream.RegistPhase
import com.pico.ps5stream.stream.StreamPhase
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.ButtonDefaults
import com.pico.spatial.ui.design.HorizontalDivider
import com.pico.spatial.ui.design.Icon
import com.pico.spatial.ui.design.IconButton
import com.pico.spatial.ui.design.IconButtonDefaults
import com.pico.spatial.ui.design.LinearProgressIndicator
import com.pico.spatial.ui.design.ListItem
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.SideNavigation
import com.pico.spatial.ui.design.SideNavigationItem
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.design.TextField
import com.pico.spatial.ui.design.TitleAlignment
import com.pico.spatial.ui.design.TitleBar
import com.pico.spatial.ui.design.ToggleableChip
import com.pico.spatial.ui.design.windows.AlertDialog
import com.pico.spatial.ui.foundation.dsl.DefaultWindowContainer
import com.pico.spatial.ui.foundation.dsl.SpatialAppScope
import com.pico.spatial.ui.foundation.dsl.Stage
import com.pico.spatial.ui.foundation.hover.spatialHoverEffect
import com.pico.spatial.ui.platform.LocalHandControllerHaptic
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal const val PICO_CONTROLLER_STAGE_ID = "PS5_PICO_CONTROLLER_STAGE"

private enum class RootRoute { HOME, REGISTER, SETTINGS }

private enum class SettingsTab(val title: String, val icon: ImageVector) {
    STREAMING("串流画质", SpatialIcons.Sliders),
    CINEMA("画面增强", SpatialIcons.Cinema),
    CONTROLLER("手柄映射", SpatialIcons.Gamepad),
    REMOTE_ABOUT("远程与关于", SpatialIcons.Cloud)
}

private data class UnifiedConsoleItem(
    val displayName: String,
    val hostAddr: String,
    val isPs5: Boolean,
    val state: DiscoveryHost.State,
    val runningAppName: String?,
    val savedHost: SavedHost?
)

fun ps5StreamMainApp(scope: SpatialAppScope) =
    with(scope) {
        DefaultWindowContainer {
            PicoTheme {
                Ps5StreamRootScreen()
            }
        }

        Stage(id = PICO_CONTROLLER_STAGE_ID) {
            PicoTheme {
                UnifiedCinemaStageHost()
            }
        }
    }

@Composable
fun Ps5StreamRootScreen() {
    val streamPhase by Ps5StreamCoordinator.streamPhase.collectAsStateWithLifecycle()
    val haptic = LocalHandControllerHaptic.current

    var routeName by rememberSaveable { mutableStateOf(RootRoute.HOME.name) }
    val route = runCatching { RootRoute.valueOf(routeName) }.getOrDefault(RootRoute.HOME)
    val setRoute: (RootRoute) -> Unit = { routeName = it.name }

    var settingsTabName by rememberSaveable { mutableStateOf(SettingsTab.STREAMING.name) }
    val settingsTab = runCatching { SettingsTab.valueOf(settingsTabName) }.getOrDefault(SettingsTab.STREAMING)
    val setSettingsTab: (SettingsTab) -> Unit = { settingsTabName = it.name }

    var pairPrefillHost by rememberSaveable { mutableStateOf("") }
    var pairPrefillPs5 by rememberSaveable { mutableStateOf(true) }
    var pendingDeleteHost by remember { mutableStateOf<SavedHost?>(null) }

    DisposableEffect(haptic) {
        Ps5StreamCoordinator.attachPicoHaptic(haptic)
        onDispose { }
    }

    if (streamPhase !is StreamPhase.Idle) {
        CinemaPlayerScreen(phase = streamPhase)
        return
    }

    fun openRegister(host: String = "", isPs5: Boolean = true) {
        Ps5StreamCoordinator.cancelAutoConnect()
        Ps5StreamCoordinator.resetRegistPhase()
        pairPrefillHost = host
        pairPrefillPs5 = isPs5
        setRoute(RootRoute.REGISTER)
    }

    fun openSettings(tab: SettingsTab = SettingsTab.STREAMING) {
        Ps5StreamCoordinator.cancelAutoConnect()
        setSettingsTab(tab)
        setRoute(RootRoute.SETTINGS)
    }

    // PXPlay-style single-focus architecture:
    // Home = clean console dashboard directly (no sidebar, no clutter).
    // Settings = clean PICO OS 6 SideNavigation sub-page via top-right gear button.
    when (route) {
        RootRoute.HOME -> {
            Column(modifier = Modifier.fillMaxSize()) {
                TitleBar(
                    modifier = Modifier.fillMaxWidth(),
                    titleAlignment = TitleAlignment.Center,
                    title = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Image(
                                painter = painterResource(id = R.mipmap.ic_spatial_launcher),
                                contentDescription = AppBrand.APP_NAME,
                                modifier = Modifier
                                    .size(30.dp)
                                    .clip(CircleShape),
                                contentScale = ContentScale.Crop
                            )
                            Text(
                                text = AppBrand.APP_NAME,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1
                            )
                        }
                    },
                    trailingActions = {
                        IconButton(
                            onClick = { Ps5StreamCoordinator.restartDiscovery() },
                            size = IconButtonDefaults.Small
                        ) {
                            Icon(SpatialIcons.Refresh, contentDescription = "刷新", modifier = Modifier.size(18.dp))
                        }
                        IconButton(
                            onClick = { openSettings(SettingsTab.STREAMING) },
                            size = IconButtonDefaults.Small
                        ) {
                            Icon(SpatialIcons.Settings, contentDescription = "设置", modifier = Modifier.size(18.dp))
                        }
                    }
                )

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(start = 28.dp, top = 0.dp, end = 28.dp, bottom = 24.dp)
                ) {
                    HomeConsoleScreen(
                        onOpenRegister = ::openRegister,
                        onOpenPsnCloud = { openSettings(SettingsTab.REMOTE_ABOUT) },
                        onRequestDelete = { pendingDeleteHost = it }
                    )
                }
            }
        }

        RootRoute.REGISTER -> {
            Column(modifier = Modifier.fillMaxSize()) {
                TitleBar(
                    modifier = Modifier.fillMaxWidth(),
                    titleAlignment = TitleAlignment.Center,
                    leadingActions = {
                        IconButton(
                            onClick = {
                                Ps5StreamCoordinator.cancelRegist()
                                setRoute(RootRoute.HOME)
                            },
                            size = IconButtonDefaults.Small
                        ) {
                            Icon(SpatialIcons.Back, contentDescription = "返回", modifier = Modifier.size(18.dp))
                        }
                    },
                    title = {
                        Text(
                            text = "配对主机",
                            fontWeight = FontWeight.Bold,
                            maxLines = 1
                        )
                    }
                )

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(start = 28.dp, top = 0.dp, end = 28.dp, bottom = 24.dp)
                ) {
                    PairingWizardPage(
                        prefillHost = pairPrefillHost,
                        initialPs5 = pairPrefillPs5,
                        onDone = {
                            Ps5StreamCoordinator.cancelRegist()
                            setRoute(RootRoute.HOME)
                        }
                    )
                }
            }
        }

        RootRoute.SETTINGS -> {
            Row(modifier = Modifier.fillMaxSize()) {
                SideNavigation(
                    modifier = Modifier
                        .width(220.dp)
                        .fillMaxHeight(),
                    header = {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(72.dp)
                                .padding(start = 4.dp, top = 16.dp, bottom = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            IconButton(
                                onClick = { setRoute(RootRoute.HOME) },
                                size = IconButtonDefaults.Small
                            ) {
                                Icon(SpatialIcons.Back, contentDescription = "返回", modifier = Modifier.size(18.dp))
                            }
                            Text(
                                text = "设置",
                                style = PicoTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = PicoTheme.colorScheme.labelPrimary
                            )
                        }
                    }
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        SettingsTab.values().forEach { tab ->
                            SideNavigationItem(
                                selected = settingsTab == tab,
                                contentPadding = PaddingValues(start = 14.dp, top = 8.dp, end = 10.dp, bottom = 8.dp),
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .spatialHoverEffect()
                                    .clickable { setSettingsTab(tab) },
                                leading = {
                                    Icon(
                                        imageVector = tab.icon,
                                        contentDescription = null,
                                        modifier = Modifier.size(19.dp)
                                    )
                                }
                            ) {
                                Text(text = tab.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                ) {
                    TitleBar(
                        modifier = Modifier.fillMaxWidth(),
                        titleAlignment = TitleAlignment.Center,
                        title = {
                            Text(
                                text = settingsTab.title,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1
                            )
                        }
                    )

                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(start = 20.dp, top = 0.dp, end = 24.dp, bottom = 22.dp)
                    ) {
                        when (settingsTab) {
                            SettingsTab.STREAMING -> StreamingSettingsTab()
                            SettingsTab.CINEMA -> CinemaOpticsTab()
                            SettingsTab.CONTROLLER -> ControllerSettingsTab()
                            SettingsTab.REMOTE_ABOUT -> RemoteAndAboutTab()
                        }
                    }
                }
            }
        }
    }

    pendingDeleteHost?.let { host ->
        AlertDialog(
            onDismissRequest = { pendingDeleteHost = null },
            title = { Text("移除主机") },
            content = {
                Text("确定移除「${host.name}」(${host.hostAddr}) 吗？移除后下次连接需要重新配对。")
            },
            buttons = {
                Button(
                    onClick = { pendingDeleteHost = null },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = PicoTheme.colorScheme.fillSecondary,
                        contentColor = PicoTheme.colorScheme.labelPrimary
                    )
                ) {
                    Text("取消")
                }
                Button(
                    onClick = {
                        Ps5StreamCoordinator.deleteHost(host.id)
                        pendingDeleteHost = null
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = cinemaStatusDanger,
                        contentColor = PicoTheme.colorScheme.labelPrimaryLight
                    )
                ) {
                    Text("移除")
                }
            }
        )
    }
}

@Composable
private fun HomeConsoleScreen(
    onOpenRegister: (String, Boolean) -> Unit,
    onOpenPsnCloud: () -> Unit,
    onRequestDelete: (SavedHost) -> Unit
) {
    val savedHosts by Ps5StreamCoordinator.savedHosts.collectAsStateWithLifecycle()
    val discoveredHosts by Ps5StreamCoordinator.discoveredHosts.collectAsStateWithLifecycle()
    val banner by Ps5StreamCoordinator.statusBanner.collectAsStateWithLifecycle()
    val autoConnect by Ps5StreamCoordinator.autoConnectPending.collectAsStateWithLifecycle()
    val psnAuth by Ps5StreamCoordinator.psnCloudAuth.collectAsStateWithLifecycle()
    val cloudDevices by Ps5StreamCoordinator.psnCloudDevices.collectAsStateWithLifecycle()

    var editingRemoteHostId by remember { mutableStateOf<String?>(null) }

    val unifiedConsoles = remember(savedHosts, discoveredHosts) {
        val result = mutableListOf<UnifiedConsoleItem>()
        val usedSavedIds = mutableSetOf<String>()

        discoveredHosts.forEach { d ->
            val matched = savedHosts.firstOrNull { s ->
                (s.serverMacHex.isNotBlank() && s.serverMacHex.equals(d.hostId, ignoreCase = true)) ||
                    (d.hostAddr != null && s.hostAddr == d.hostAddr)
            }
            if (matched != null) usedSavedIds.add(matched.id)
            val bestName = d.hostName?.takeIf { it.isNotBlank() && !it.all { c -> c == '?' } }
                ?: matched?.name
                ?: if (d.isPS5) "PlayStation 5" else "PlayStation 4"
            result.add(
                UnifiedConsoleItem(
                    displayName = bestName,
                    hostAddr = d.hostAddr ?: matched?.hostAddr.orEmpty(),
                    isPs5 = d.isPS5,
                    state = d.state,
                    runningAppName = d.runningAppName,
                    savedHost = matched
                )
            )
        }

        savedHosts.filterNot { it.id in usedSavedIds }.forEach { s ->
            result.add(
                UnifiedConsoleItem(
                    displayName = s.name,
                    hostAddr = s.hostAddr,
                    isPs5 = s.isPs5,
                    state = DiscoveryHost.State.UNKNOWN,
                    runningAppName = null,
                    savedHost = s
                )
            )
        }
        result
    }

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (!banner.isNullOrBlank()) {
            ListItem(
                modifier = Modifier.fillMaxWidth(),
                padding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                leadingContent = {
                    Icon(SpatialIcons.Info, contentDescription = null, modifier = Modifier.size(18.dp))
                },
                headlineContent = { Text(banner.orEmpty()) },
                trailingContent = {
                    IconButton(
                        onClick = { Ps5StreamCoordinator.clearBanner() },
                        size = IconButtonDefaults.Small
                    ) {
                        Icon(SpatialIcons.Close, contentDescription = "关闭", modifier = Modifier.size(16.dp))
                    }
                }
            )
        }

        if (unifiedConsoles.isEmpty()) {
            // PXPlay-style calm centered registration focus: zero distractions
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(24.dp))
                    .background(PicoTheme.colorScheme.fillTertiary)
                    .padding(32.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(
                    modifier = Modifier
                        .size(56.dp)
                        .clip(CircleShape)
                        .background(cinemaAccentBlue.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = SpatialIcons.Console,
                        contentDescription = null,
                        modifier = Modifier.size(28.dp),
                        tint = cinemaAccentBlue
                    )
                }

                Spacer(modifier = Modifier.height(16.dp))

                Text(
                    text = "正在搜索局域网主机",
                    style = PicoTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = PicoTheme.colorScheme.labelPrimary
                )

                Spacer(modifier = Modifier.height(6.dp))

                Text(
                    text = "请确保主机与头显在同一 Wi-Fi 并开启「远程游玩」",
                    style = PicoTheme.typography.bodySmall,
                    color = PicoTheme.colorScheme.labelSecondary
                )

                Spacer(modifier = Modifier.height(22.dp))

                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(
                        onClick = { onOpenRegister("", true) },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = cinemaAccentBlue,
                            contentColor = PicoTheme.colorScheme.labelPrimaryLight
                        ),
                        leadingIcon = { Icon(SpatialIcons.PlusPair, contentDescription = null, modifier = Modifier.size(16.dp)) }
                    ) {
                        Text("配对主机")
                    }

                    Button(
                        onClick = onOpenPsnCloud,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = PicoTheme.colorScheme.fillSecondary,
                            contentColor = PicoTheme.colorScheme.labelPrimary
                        ),
                        leadingIcon = { Icon(SpatialIcons.Cloud, contentDescription = null, modifier = Modifier.size(16.dp)) }
                    ) {
                        Text(if (psnAuth.isSignedIn) "PSN 云端 (${cloudDevices.size})" else "登录 PSN")
                    }
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                unifiedConsoles.forEach { item ->
                    val itemPending = autoConnect?.takeIf { pending ->
                        item.savedHost != null && pending.host.id == item.savedHost.id
                    }
                    val isEditingRemote = item.savedHost != null && editingRemoteHostId == item.savedHost.id
                    ConsoleCard(
                        item = item,
                        psnAuth = psnAuth,
                        cloudDevices = cloudDevices,
                        autoConnectPending = itemPending,
                        editingRemote = isEditingRemote,
                        onToggleEditRemote = {
                            val id = item.savedHost?.id
                            editingRemoteHostId = if (editingRemoteHostId == id) null else id
                        },
                        onSaveRemoteConfig = { hostId, remoteAddr, duid ->
                            Ps5StreamCoordinator.updateHostRemoteConfig(hostId, remoteAddr, duid)
                            editingRemoteHostId = null
                        },
                        onStreamLan = { saved ->
                            Ps5StreamCoordinator.startStream(saved, item.hostAddr, route = ConnectionRoute.LAN)
                        },
                        onStreamPsnCloud = { saved ->
                            if (!psnAuth.isSignedIn) onOpenPsnCloud()
                            else Ps5StreamCoordinator.startStream(saved, route = ConnectionRoute.PSN_CLOUD)
                        },
                        onStreamDirectWan = { saved ->
                            Ps5StreamCoordinator.startStream(saved, saved.remoteAddr, route = ConnectionRoute.DIRECT_WAN)
                        },
                        onCancelAutoConnect = { Ps5StreamCoordinator.cancelAutoConnect() },
                        onWakeup = { saved ->
                            val wakeAddr = item.hostAddr.ifBlank { saved.remoteAddr }
                            Ps5StreamCoordinator.sendWakeup(saved, wakeAddr)
                        },
                        onPair = { onOpenRegister(item.hostAddr, item.isPs5) },
                        onDelete = onRequestDelete
                    )
                }

                // Single quiet secondary action at bottom of console list (like PXPlay "Register Console")
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 2.dp),
                    contentAlignment = Alignment.CenterEnd
                ) {
                    Button(
                        onClick = { onOpenRegister("", true) },
                        size = ButtonDefaults.Small,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = PicoTheme.colorScheme.fillSecondary,
                            contentColor = PicoTheme.colorScheme.labelPrimary
                        ),
                        leadingIcon = { Icon(SpatialIcons.PlusPair, contentDescription = null, modifier = Modifier.size(15.dp)) }
                    ) {
                        Text("配对新主机")
                    }
                }
            }
        }
    }
}

@Composable
private fun ConsoleCard(
    item: UnifiedConsoleItem,
    psnAuth: PsnCloudAuth,
    cloudDevices: List<PsnCloudDevice>,
    autoConnectPending: AutoConnectPending?,
    editingRemote: Boolean,
    onToggleEditRemote: () -> Unit,
    onSaveRemoteConfig: (String, String, String) -> Unit,
    onStreamLan: (SavedHost) -> Unit,
    onStreamPsnCloud: (SavedHost) -> Unit,
    onStreamDirectWan: (SavedHost) -> Unit,
    onCancelAutoConnect: () -> Unit,
    onWakeup: (SavedHost) -> Unit,
    onPair: () -> Unit,
    onDelete: (SavedHost) -> Unit
) {
    val saved = item.savedHost
    val hasPsnCloudCapability = saved != null && saved.isPs5 && (psnAuth.isSignedIn || saved.psnConsoleDuid.isNotBlank())
    val hasDirectWan = saved != null && saved.remoteAddr.isNotBlank()

    val (dotColor, statusText) = when (item.state) {
        DiscoveryHost.State.READY -> cinemaStatusOnline to "在线"
        DiscoveryHost.State.STANDBY -> cinemaStatusStandby to "待机"
        DiscoveryHost.State.UNKNOWN -> when {
            hasPsnCloudCapability || hasDirectWan -> cinemaCloudPurple to "可远程"
            else -> PicoTheme.colorScheme.labelTertiary to "离线"
        }
    }

    var draftRemoteAddr by remember(saved?.id, saved?.remoteAddr) { mutableStateOf(saved?.remoteAddr.orEmpty()) }
    var draftCloudDuid by remember(saved?.id, saved?.psnConsoleDuid) { mutableStateOf(saved?.psnConsoleDuid.orEmpty()) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(PicoTheme.colorScheme.fillTertiary)
            .padding(horizontal = 24.dp, vertical = 22.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(9.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(dotColor)
                    )
                    Text(
                        text = item.displayName,
                        style = PicoTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = PicoTheme.colorScheme.labelPrimary
                    )
                    CompactTag(if (item.isPs5) "PS5" else "PS4")
                }

                val subtitle = buildString {
                    append(statusText)
                    if (item.hostAddr.isNotBlank()) append(" · ${item.hostAddr}")
                    if (!item.runningAppName.isNullOrBlank()) append(" · ${item.runningAppName}")
                }
                Text(
                    text = subtitle,
                    style = PicoTheme.typography.bodySmall,
                    color = PicoTheme.colorScheme.labelSecondary
                )
            }

            if (saved != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Button(
                        onClick = onToggleEditRemote,
                        size = ButtonDefaults.Small,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = PicoTheme.colorScheme.fillSecondary,
                            contentColor = PicoTheme.colorScheme.labelPrimary
                        )
                    ) {
                        Text(if (editingRemote) "收起" else "远程地址")
                    }
                    IconButton(
                        onClick = { onDelete(saved) },
                        size = IconButtonDefaults.Small
                    ) {
                        Icon(SpatialIcons.Trash, contentDescription = "移除", modifier = Modifier.size(18.dp))
                    }
                }
            }
        }

        if (autoConnectPending != null) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "${autoConnectPending.secondsLeft} 秒后自动连接...",
                    style = PicoTheme.typography.bodySmall,
                    color = cinemaAccentBlue
                )
                LinearProgressIndicator(
                    progress = { (3 - autoConnectPending.secondsLeft).coerceIn(1, 2) / 2f },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        // PXPlay core action pair: Local Connect + Remote Connect (+ Wake when standby/offline)
        Row(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (saved != null) {
                Button(
                    onClick = { onStreamLan(saved) },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (item.state == DiscoveryHost.State.READY) cinemaAccentBlue else PicoTheme.colorScheme.fillSecondary,
                        contentColor = if (item.state == DiscoveryHost.State.READY) PicoTheme.colorScheme.labelPrimaryLight else PicoTheme.colorScheme.labelPrimary
                    ),
                    leadingIcon = { Icon(SpatialIcons.Play, contentDescription = null, modifier = Modifier.size(16.dp)) }
                ) {
                    Text(
                        if (autoConnectPending != null) "本地连接 (${autoConnectPending.secondsLeft}s)"
                        else "本地连接"
                    )
                }

                if (saved.isPs5) {
                    Button(
                        onClick = { onStreamPsnCloud(saved) },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (item.state == DiscoveryHost.State.UNKNOWN && psnAuth.isSignedIn) cinemaCloudPurple else PicoTheme.colorScheme.fillSecondary,
                            contentColor = if (item.state == DiscoveryHost.State.UNKNOWN && psnAuth.isSignedIn) PicoTheme.colorScheme.labelPrimaryLight else PicoTheme.colorScheme.labelPrimary
                        ),
                        leadingIcon = { Icon(SpatialIcons.Cloud, contentDescription = null, modifier = Modifier.size(16.dp)) }
                    ) {
                        Text("远程连接")
                    }
                }

                if (hasDirectWan) {
                    Button(
                        onClick = { onStreamDirectWan(saved) },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = PicoTheme.colorScheme.fillSecondary,
                            contentColor = PicoTheme.colorScheme.labelPrimary
                        )
                    ) {
                        Text("公网直连")
                    }
                }

                if (item.state != DiscoveryHost.State.READY) {
                    Button(
                        onClick = { onWakeup(saved) },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = PicoTheme.colorScheme.fillSecondary,
                            contentColor = PicoTheme.colorScheme.labelPrimary
                        ),
                        leadingIcon = { Icon(SpatialIcons.Power, contentDescription = null, modifier = Modifier.size(16.dp)) }
                    ) {
                        Text("唤醒")
                    }
                }

                if (autoConnectPending != null) {
                    Button(
                        onClick = onCancelAutoConnect,
                        size = ButtonDefaults.Small,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = PicoTheme.colorScheme.fillSecondary,
                            contentColor = PicoTheme.colorScheme.labelPrimary
                        )
                    ) {
                        Text("取消")
                    }
                }
            } else {
                Button(
                    onClick = onPair,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = cinemaAccentBlue,
                        contentColor = PicoTheme.colorScheme.labelPrimaryLight
                    ),
                    leadingIcon = { Icon(SpatialIcons.PlusPair, contentDescription = null, modifier = Modifier.size(16.dp)) }
                ) {
                    Text("配对此主机")
                }
            }
        }

        if (editingRemote && saved != null) {
            HorizontalDivider()
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                TextField(
                    value = draftRemoteAddr,
                    onValueChange = { draftRemoteAddr = it },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("公网 IP / DDNS / Tailscale IP") }
                )
                if (cloudDevices.isNotEmpty()) {
                    ChipSelectorSection(title = "绑定 PSN 云端主机") {
                        cloudDevices.forEach { dev ->
                            val selected = draftCloudDuid.equals(dev.duidHex, ignoreCase = true)
                            ToggleableChip(
                                label = { Text("${dev.name.ifBlank { "PS5" }} (${dev.duidHex.take(6)})") },
                                isToggleOn = selected,
                                onClick = { draftCloudDuid = dev.duidHex }
                            )
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = { onSaveRemoteConfig(saved.id, draftRemoteAddr, draftCloudDuid) },
                        size = ButtonDefaults.Small,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = cinemaAccentBlue,
                            contentColor = PicoTheme.colorScheme.labelPrimaryLight
                        )
                    ) {
                        Text("保存")
                    }
                    Button(
                        onClick = onToggleEditRemote,
                        size = ButtonDefaults.Small,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = PicoTheme.colorScheme.fillSecondary,
                            contentColor = PicoTheme.colorScheme.labelPrimary
                        )
                    ) {
                        Text("取消")
                    }
                }
            }
        }
    }
}

@Composable
private fun CompactTag(text: String, emphasized: Boolean = false) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (emphasized) cinemaAccentBlue.copy(alpha = 0.16f) else PicoTheme.colorScheme.fillSecondary)
            .padding(horizontal = 8.dp, vertical = 3.dp)
    ) {
        Text(
            text = text,
            style = PicoTheme.typography.labelSmall,
            color = if (emphasized) cinemaAccentBlue else PicoTheme.colorScheme.labelSecondary
        )
    }
}

@Composable
private fun StreamingSettingsTab() {
    val settings by Ps5StreamCoordinator.settings.collectAsStateWithLifecycle()
    fun update(fn: (StreamSettings) -> StreamSettings) = Ps5StreamCoordinator.updateSettings(fn(settings))

    Column(
        modifier = Modifier
            .fillMaxSize()
            .clip(RoundedCornerShape(22.dp))
            .background(PicoTheme.colorScheme.fillTertiary)
            .padding(22.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        ChipSelectorSection(title = "视频编码（1080p 60FPS）") {
            listOf(Codec.CODEC_H265, Codec.CODEC_H265_HDR, Codec.CODEC_H264).forEach { codec ->
                ToggleableChip(
                    label = { Text(codec.label()) },
                    isToggleOn = settings.codec == codec,
                    onClick = { update { it.copy(codec = codec, hdrToneMapping = codec == Codec.CODEC_H265_HDR) } }
                )
            }
        }

        ChipSelectorSection(title = "目标码率") {
            listOf(15000, 25000, 35000, 50000).forEach { kbps ->
                ToggleableChip(
                    label = { Text("${kbps / 1000}M") },
                    isToggleOn = settings.bitrateKbps == kbps,
                    onClick = { update { it.copy(bitrateKbps = kbps) } }
                )
            }
        }

        HorizontalDivider()

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SwitchSettingRow(
                title = "启动自动连接",
                subtitle = "发现上次主机在线时自动进入串流",
                checked = settings.autoConnectLastHost,
                onCheckedChange = { checked -> update { it.copy(autoConnectLastHost = checked) } }
            )
            SwitchSettingRow(
                title = "断线自动重连",
                subtitle = "网络波动中断时最多重试 3 次",
                checked = settings.autoReconnect,
                onCheckedChange = { checked -> update { it.copy(autoReconnect = checked) } }
            )
        }
    }
}

@Composable
private fun CinemaOpticsTab() {
    val settings by Ps5StreamCoordinator.settings.collectAsStateWithLifecycle()
    fun update(fn: (StreamSettings) -> StreamSettings) = Ps5StreamCoordinator.updateSettings(fn(settings))

    Column(
        modifier = Modifier
            .fillMaxSize()
            .clip(RoundedCornerShape(22.dp))
            .background(PicoTheme.colorScheme.fillTertiary)
            .padding(22.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        CinemaTuningControls(settings = settings, onUpdate = ::update)

        HorizontalDivider()

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "无主机时可预览当前锐化与超分参数",
                style = PicoTheme.typography.bodySmall,
                color = PicoTheme.colorScheme.labelSecondary
            )
            Button(
                onClick = { Ps5StreamCoordinator.startCinemaDemo() },
                size = ButtonDefaults.Small,
                colors = ButtonDefaults.buttonColors(
                    containerColor = PicoTheme.colorScheme.fillSecondary,
                    contentColor = PicoTheme.colorScheme.labelPrimary
                )
            ) {
                Text("预览画质效果")
            }
        }
    }
}

@Composable
private fun ControllerSettingsTab() {
    val settings by Ps5StreamCoordinator.settings.collectAsStateWithLifecycle()
    val gamepads by Ps5StreamCoordinator.connectedGamepads.collectAsStateWithLifecycle()
    val picoState by Ps5StreamCoordinator.picoLinkState.collectAsStateWithLifecycle()
    val dpadMode by Ps5StreamCoordinator.picoDpadMode.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) {
        Ps5StreamCoordinator.refreshGamepads()
    }

    fun update(fn: (StreamSettings) -> StreamSettings) = Ps5StreamCoordinator.updateSettings(fn(settings))

    Column(
        modifier = Modifier
            .fillMaxSize()
            .clip(RoundedCornerShape(22.dp))
            .background(PicoTheme.colorScheme.fillTertiary)
            .padding(22.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        ChipSelectorSection(title = "PICO 双手柄模拟（默认关闭，保持共享多窗口）") {
            ToggleableChip(
                label = { Text("仅蓝牙手柄（推荐）") },
                isToggleOn = settings.picoControllerMode == PicoControllerMode.OFF,
                onClick = { update { it.copy(picoControllerMode = PicoControllerMode.OFF) } }
            )
            ToggleableChip(
                label = { Text("始终开启（独占）") },
                isToggleOn = settings.picoControllerMode == PicoControllerMode.ALWAYS_ON,
                onClick = { update { it.copy(picoControllerMode = PicoControllerMode.ALWAYS_ON) } }
            )
            ToggleableChip(
                label = { Text("无蓝牙自动（独占）") },
                isToggleOn = settings.picoControllerMode == PicoControllerMode.AUTO,
                onClick = { update { it.copy(picoControllerMode = PicoControllerMode.AUTO) } }
            )
        }

        Text(
            text = "开启 PICO 双手柄模拟时会切入独占空间以接管双控按键；关闭则保持多窗口共享空间，适合搭配蓝牙手柄使用。",
            style = PicoTheme.typography.bodySmall,
            color = PicoTheme.colorScheme.labelSecondary
        )

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SwitchSettingRow(
                title = "交换 ✕ / ○",
                subtitle = "适配不同区服确认取消习惯",
                checked = settings.swapCrossCircle,
                onCheckedChange = { checked -> update { it.copy(swapCrossCircle = checked) } }
            )
            SwitchSettingRow(
                title = "反转摇杆 Y 轴",
                subtitle = "上下视角反向",
                checked = settings.picoInvertStickY,
                onCheckedChange = { checked -> update { it.copy(picoInvertStickY = checked) } }
            )
            SwitchSettingRow(
                title = "左摇杆切为十字键",
                subtitle = "游戏中双摇杆下压 (L3+R3) 可瞬切",
                checked = dpadMode,
                onCheckedChange = { Ps5StreamCoordinator.togglePicoDpadMode() }
            )
        }

        HorizontalDivider()

        val btDesc = if (gamepads.isEmpty()) "未连接" else gamepads.joinToString("、") { it.name }
        val picoDesc = when (picoState) {
            PicoControllerLinkState.ACTIVE -> "已激活 (90Hz)"
            PicoControllerLinkState.WAITING_FULL_SPACE -> "进入影院后自动激活"
            PicoControllerLinkState.IDLE -> "就绪"
            PicoControllerLinkState.UNAVAILABLE -> "不可用"
        }
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("蓝牙手柄：$btDesc  ·  PICO 手柄：$picoDesc", style = PicoTheme.typography.bodySmall, color = PicoTheme.colorScheme.labelSecondary)
            KeymapSpecRow("左/右摇杆 · 扳机 · 握键", "摇杆 / L3·R3 · L2·R2 · L1·R1")
            KeymapSpecRow("左 X·Y / 右 A·B", "□·△ / ✕·○（串流中已防误退）")
            KeymapSpecRow("X+Y / A+B / L3+R3", "触控板·PS / Options·截图 / 十字键")
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun RemoteAndAboutTab() {
    val psnAuth by Ps5StreamCoordinator.psnCloudAuth.collectAsStateWithLifecycle()
    val cloudDevices by Ps5StreamCoordinator.psnCloudDevices.collectAsStateWithLifecycle()
    val busy by Ps5StreamCoordinator.psnCloudBusy.collectAsStateWithLifecycle()
    val coroutineScope = rememberCoroutineScope()

    var showWebView by rememberSaveable { mutableStateOf(false) }
    var statusMsg by remember { mutableStateOf<String?>(null) }
    val loginUrl = remember(showWebView) { Ps5StreamCoordinator.buildPsnLoginUrl() }

    if (showWebView) {
        PsnOAuthWebViewPane(
            title = "登录 Sony PSN 开启外网远程",
            loginUrl = loginUrl,
            onClose = { showWebView = false },
            onCodeExtracted = { code ->
                statusMsg = "正在同步云端主机..."
                showWebView = false
                coroutineScope.launch {
                    val res = Ps5StreamCoordinator.completePsnOAuthLogin(code)
                    res.onSuccess {
                        statusMsg = "PSN 远程授权成功"
                    }.onFailure { err ->
                        statusMsg = "授权失败：${err.message}"
                    }
                }
            }
        )
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(22.dp))
                .background(PicoTheme.colorScheme.fillTertiary)
                .padding(22.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "PSN 云端远程",
                style = PicoTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = PicoTheme.colorScheme.labelPrimary
            )
            Text(
                text = "登录后无需路由器端口映射即可远程唤醒并连接家中主机。",
                style = PicoTheme.typography.bodySmall,
                color = PicoTheme.colorScheme.labelSecondary
            )

            if (!statusMsg.isNullOrBlank()) {
                Text(text = statusMsg.orEmpty(), style = PicoTheme.typography.bodySmall, color = cinemaAccentBlue)
            }

            if (psnAuth.isSignedIn) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(cinemaStatusOnline)
                    )
                    Text(
                        text = if (busy) "正在同步云端主机..." else "已登录（${cloudDevices.size} 台主机）",
                        style = PicoTheme.typography.bodyMedium,
                        color = PicoTheme.colorScheme.labelPrimary
                    )
                }

                cloudDevices.forEach { dev ->
                    ListItem(
                        modifier = Modifier.fillMaxWidth(),
                        padding = PaddingValues(12.dp),
                        headlineContent = { Text(dev.name.ifBlank { "PlayStation 5" }) },
                        supportingContent = { Text("DUID: ${dev.duidHex.take(16)}...") },
                        trailingContent = { CompactTag(if (dev.isPs5) "PS5" else "PS4", emphasized = dev.remotePlayEnabled) }
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = { showWebView = true },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = cinemaCloudPurple,
                        contentColor = PicoTheme.colorScheme.labelPrimaryLight
                    ),
                    leadingIcon = { Icon(SpatialIcons.Cloud, contentDescription = null, modifier = Modifier.size(16.dp)) }
                ) {
                    Text(if (psnAuth.isSignedIn) "重新登录" else "登录 Sony PSN")
                }
                if (psnAuth.isSignedIn) {
                    Button(
                        onClick = { Ps5StreamCoordinator.refreshPsnCloudDevices() },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = PicoTheme.colorScheme.fillSecondary,
                            contentColor = PicoTheme.colorScheme.labelPrimary
                        )
                    ) {
                        Text("刷新")
                    }
                    Button(
                        onClick = { Ps5StreamCoordinator.signOutPsnCloud() },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = PicoTheme.colorScheme.fillSecondary,
                            contentColor = PicoTheme.colorScheme.labelPrimary
                        )
                    ) {
                        Text("退出")
                    }
                }
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(22.dp))
                .background(PicoTheme.colorScheme.fillTertiary)
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = AppBrand.APP_NAME,
                    style = PicoTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = PicoTheme.colorScheme.labelPrimary
                )
                CompactTag(BuildConfig.VERSION_NAME)
            }
            Text(
                text = AppBrand.OPEN_SOURCE_SUMMARY,
                style = PicoTheme.typography.bodySmall,
                color = PicoTheme.colorScheme.labelSecondary
            )
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun PairingWizardPage(
    prefillHost: String,
    initialPs5: Boolean,
    onDone: () -> Unit
) {
    val registPhase by Ps5StreamCoordinator.registPhase.collectAsStateWithLifecycle()
    val coroutineScope = rememberCoroutineScope()

    var hostAddr by remember(prefillHost) { mutableStateOf(prefillHost) }
    var remoteAddr by remember { mutableStateOf("") }
    var isPs5 by remember(initialPs5) { mutableStateOf(initialPs5) }
    var accountIdBase64 by remember { mutableStateOf(Ps5StreamCoordinator.loadLastAccountId()) }
    var pinCode by remember { mutableStateOf("") }
    var showPsnLoginWebView by rememberSaveable { mutableStateOf(false) }
    var psnStatusMsg by remember { mutableStateOf<String?>(null) }
    val loginUrl = remember(showPsnLoginWebView) { Ps5StreamCoordinator.buildPsnLoginUrl() }

    if (showPsnLoginWebView) {
        PsnOAuthWebViewPane(
            title = "登录 Sony PSN 获取 Account ID",
            loginUrl = loginUrl,
            onClose = { showPsnLoginWebView = false },
            onCodeExtracted = { code ->
                psnStatusMsg = "正在提取 Account ID 并同步云端主机..."
                showPsnLoginWebView = false
                coroutineScope.launch {
                    val res = Ps5StreamCoordinator.completePsnOAuthLogin(code)
                    res.onSuccess { b64 ->
                        accountIdBase64 = b64
                        psnStatusMsg = "已获取 Account ID 并开启 PSN 云端远程"
                    }.onFailure { err ->
                        psnStatusMsg = "获取失败：${err.message}"
                    }
                }
            }
        )
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        WizardStepCard(
            stepBadge = "1",
            title = "主机类型与局域网 IP",
            subtitle = "首次配对需同一局域网"
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ToggleableChip(label = { Text("PlayStation 5") }, isToggleOn = isPs5, onClick = { isPs5 = true })
                ToggleableChip(label = { Text("PlayStation 4") }, isToggleOn = !isPs5, onClick = { isPs5 = false })
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                TextField(
                    value = hostAddr,
                    onValueChange = { hostAddr = it },
                    modifier = Modifier.weight(1f),
                    placeholder = { Text("局域网 IP（如 192.168.50.56）") }
                )
                TextField(
                    value = remoteAddr,
                    onValueChange = { remoteAddr = it },
                    modifier = Modifier.weight(1f),
                    placeholder = { Text("可选：公网 / Tailscale IP") }
                )
            }
        }

        WizardStepCard(
            stepBadge = "2",
            title = "PSN Account ID",
            subtitle = "登录 Sony 网页自动提取（不保存密码），或手动粘贴"
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextField(
                    value = accountIdBase64,
                    onValueChange = { accountIdBase64 = it },
                    modifier = Modifier.weight(1f),
                    placeholder = { Text("PSN Account ID (Base64)") }
                )
                Button(
                    onClick = { showPsnLoginWebView = true },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = cinemaCloudPurple,
                        contentColor = PicoTheme.colorScheme.labelPrimaryLight
                    )
                ) {
                    Text("登录获取")
                }
            }
            if (!psnStatusMsg.isNullOrBlank()) {
                Text(text = psnStatusMsg.orEmpty(), style = PicoTheme.typography.bodySmall, color = cinemaAccentBlue)
            }
        }

        WizardStepCard(
            stepBadge = "3",
            title = "输入 8 位配对码",
            subtitle = "主机端打开：设置 → 系统 → 远程游玩 → 关联设备"
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextField(
                    value = pinCode,
                    onValueChange = { pinCode = it.filter { ch -> ch.isDigit() }.take(8) },
                    modifier = Modifier.weight(1f),
                    placeholder = { Text("8 位数字配对码") }
                )
                Button(
                    onClick = { Ps5StreamCoordinator.startRegist(hostAddr, isPs5, accountIdBase64, pinCode, remoteAddr) },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = cinemaAccentBlue,
                        contentColor = PicoTheme.colorScheme.labelPrimaryLight
                    )
                ) {
                    Text("开始配对")
                }
                if (registPhase is RegistPhase.Success) {
                    val saved = (registPhase as RegistPhase.Success).host
                    Button(
                        onClick = {
                            onDone()
                            Ps5StreamCoordinator.startStream(saved)
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = cinemaStatusOnline,
                            contentColor = PicoTheme.colorScheme.labelPrimaryLight
                        )
                    ) {
                        Text("立即连接")
                    }
                }
            }

            when (val p = registPhase) {
                is RegistPhase.Idle -> Unit
                is RegistPhase.Running -> Text("正在与主机配对...", style = PicoTheme.typography.bodySmall, color = cinemaAccentBlue)
                is RegistPhase.Success -> Text("配对成功：${p.host.name} (${p.host.hostAddr})", style = PicoTheme.typography.bodySmall, color = cinemaStatusOnline)
                is RegistPhase.Failed -> Text(p.reason, style = PicoTheme.typography.bodySmall, color = cinemaStatusDanger)
            }
        }
    }
}

@Composable
private fun WizardStepCard(
    stepBadge: String,
    title: String,
    subtitle: String,
    content: @Composable () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(PicoTheme.colorScheme.fillTertiary)
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(26.dp)
                    .clip(CircleShape)
                    .background(cinemaAccentBlue.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stepBadge,
                    style = PicoTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = cinemaAccentBlue
                )
            }
            Column {
                Text(
                    text = title,
                    style = PicoTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = PicoTheme.colorScheme.labelPrimary
                )
                Text(
                    text = subtitle,
                    style = PicoTheme.typography.bodySmall,
                    color = PicoTheme.colorScheme.labelSecondary
                )
            }
        }
        content()
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun PsnOAuthWebViewPane(
    title: String,
    loginUrl: String,
    onClose: () -> Unit,
    onCodeExtracted: (String) -> Unit
) {
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = title,
                style = PicoTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = PicoTheme.colorScheme.labelPrimary
            )
            Button(
                onClick = onClose,
                size = ButtonDefaults.Small,
                colors = ButtonDefaults.buttonColors(
                    containerColor = PicoTheme.colorScheme.fillSecondary,
                    contentColor = PicoTheme.colorScheme.labelPrimary
                )
            ) {
                Text("关闭")
            }
        }
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(PicoTheme.colorScheme.labelPrimaryLight)
        ) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    WebView(ctx).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        webViewClient = object : WebViewClient() {
                            private var handled = false
                            private fun tryHandleRedirect(url: String?): Boolean {
                                if (handled) return false
                                val code = PsnAccountIdHelper.extractCodeFromRedirect(url) ?: return false
                                handled = true
                                onCodeExtracted(code)
                                return true
                            }

                            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean =
                                tryHandleRedirect(request?.url?.toString())

                            override fun onPageFinished(view: WebView?, url: String?) {
                                tryHandleRedirect(url)
                            }
                        }
                        loadUrl(loginUrl)
                    }
                }
            )
        }
    }
}

private fun Codec.label(): String = when (this) {
    Codec.CODEC_H265 -> "HEVC"
    Codec.CODEC_H265_HDR -> "HEVC HDR"
    Codec.CODEC_H264 -> "H.264"
}
