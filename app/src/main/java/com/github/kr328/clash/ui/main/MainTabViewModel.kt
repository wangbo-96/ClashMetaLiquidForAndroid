package com.github.kr328.clash.ui.main

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.github.kr328.clash.BuildConfig
import com.github.kr328.clash.LogcatService
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.common.util.redactSensitiveText
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.model.Proxy
import com.github.kr328.clash.core.model.ProxyGroup
import com.github.kr328.clash.core.model.ProxySort
import com.github.kr328.clash.core.model.TunnelState
import com.github.kr328.clash.core.util.trafficDownload
import com.github.kr328.clash.core.util.trafficTotal
import com.github.kr328.clash.core.util.trafficUpload
import com.github.kr328.clash.design.R as DesignR
import com.github.kr328.clash.design.compose.dialog.AlertDialogAction
import com.github.kr328.clash.design.compose.dialog.showLiquidAlertDialog
import com.github.kr328.clash.design.compose.dialog.showLiquidCustomModal
import com.github.kr328.clash.design.compose.screen.main.ClashTransitionState
import com.github.kr328.clash.design.compose.screen.main.CurrentNodeSummary
import com.github.kr328.clash.design.compose.screen.main.HomeTrafficSnapshot
import com.github.kr328.clash.design.compose.screen.main.LogsSummary
import com.github.kr328.clash.design.compose.screen.main.MainTab
import com.github.kr328.clash.design.compose.screen.main.MainUiState
import com.github.kr328.clash.design.compose.screen.main.TabPredictiveBackController
import com.github.kr328.clash.design.compose.screen.profiles.ProfileCardUiModel
import com.github.kr328.clash.design.compose.screen.profiles.ProfileQrCodeModalContent
import com.github.kr328.clash.design.compose.screen.profiles.ProfilesUiState
import com.github.kr328.clash.design.compose.screen.profiles.generateProfileQrCodeBitmap
import com.github.kr328.clash.design.compose.screen.profiles.toCardUiModel
import com.github.kr328.clash.design.compose.screen.proxy.ProxyGroupPageUiState
import com.github.kr328.clash.design.compose.screen.proxy.ProxyNodeUiModel
import com.github.kr328.clash.design.compose.screen.proxy.ProxyUiState
import com.github.kr328.clash.design.compose.screen.proxy.snapshotProxyNodes
import com.github.kr328.clash.design.compose.screen.settings.AboutDialogSurface
import com.github.kr328.clash.design.compose.screen.settings.SettingsUiState
import com.github.kr328.clash.design.model.LogFile
import com.github.kr328.clash.design.model.ProfileProvider
import com.github.kr328.clash.design.model.ProxyState
import com.github.kr328.clash.design.store.UiStore
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.remote.ClashRuntimeBus
import com.github.kr328.clash.remote.ClashRuntimeEvent
import com.github.kr328.clash.remote.Remote
import com.github.kr328.clash.service.model.Profile
import com.github.kr328.clash.ui.profile.buildExternalProviderDetailIntent
import com.github.kr328.clash.ui.profile.parseProfileImportLink
import com.github.kr328.clash.ui.profile.queryExternalProfileProviders
import com.github.kr328.clash.util.AppUpdateFlow
import com.github.kr328.clash.util.AppUpdater
import com.github.kr328.clash.util.UpdateCheckResult
import com.github.kr328.clash.util.logsDir
import com.github.kr328.clash.util.startClashService
import com.github.kr328.clash.util.stopClashService
import com.github.kr328.clash.util.withClash
import com.github.kr328.clash.util.withProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * 4 页签主壳统一 ViewModel（承接原 `MainActivity` 全部首页 / 代理 / 配置 / 设置页签业务状态与异步任务）：
 * - 在整个单 Activity 导航栈存活期间保活 4 个页签数据与滚动状态，从二级页返回零重载抖动；
 * - 直接订阅 [ClashRuntimeBus] 实时响应启停、配置变更、后台更新与流量/时间刷新。
 */
class MainTabViewModel(application: Application) : AndroidViewModel(application) {
    private data class ProxyGroupRawSnapshot(
        val proxies: List<Proxy>,
        val selectable: Boolean,
        val parent: ProxyState,
        val links: Map<String, ProxyState>,
    )

    private val appContext: Application = application
    val uiStore: UiStore = UiStore(application)

    var mainState by mutableStateOf(MainUiState())
        private set

    // 独立 1Hz 流量状态流，仅由首页核心状态卡片局部订阅，避免带动主壳与其他卡片每秒重组
    private val _trafficFlow = MutableStateFlow(HomeTrafficSnapshot())
    val trafficFlow: StateFlow<HomeTrafficSnapshot> = _trafficFlow.asStateFlow()

    // 独立 60-120Hz 预见式返回手势控制器，直接驱动 graphicsLayer 避免逐帧触发主壳重组
    val predictiveBackController = TabPredictiveBackController()

    var proxyState by mutableStateOf(
        ProxyUiState(
            embeddedInMain = true,
            proxyLine = uiStore.proxyLine.coerceIn(1, 3),
            proxySort = uiStore.proxySort,
            excludeNotSelectable = uiStore.proxyExcludeNotSelectable,
        )
    )
        private set

    var profilesState by mutableStateOf(
        ProfilesUiState(
            embeddedInMain = true,
            currentTimeMillis = System.currentTimeMillis(),
        )
    )
        private set

    // 外部配置提供方含 Drawable/Intent，独立持有而不写入 @Immutable ProfilesUiState
    var externalProfileProviders by mutableStateOf<List<ProfileProvider.External>>(emptyList())
        private set

    var settingsState by mutableStateOf(
        SettingsUiState(
            embeddedInMain = true,
            appVersion = BuildConfig.VERSION_NAME,
            darkMode = uiStore.darkMode,
            vpnEnabled = uiStore.enableVpn,
        )
    )
        private set

    private val clashRunning: Boolean
        get() = Remote.broadcasts.clashRunning

    private var currentTunnelMode: TunnelState.Mode = TunnelState.Mode.Rule

    // 代理页运行时状态（配合 proxyGeneration 丢弃过期异步刷新）
    private val proxyJobs = SupervisorJob(viewModelScope.coroutineContext[Job])
    private val proxyReloadLock = Semaphore(10)
    private var proxyOnlineMode: Boolean = false
    private var proxyOverrideMode: TunnelState.Mode? = null
    private var proxyGroupNames: List<String> = emptyList()
    private var proxyStates: List<ProxyState> = emptyList()
    private var unorderedProxyStates: Map<String, ProxyState> = emptyMap()
    private var proxyGroupSnapshots: Array<ProxyGroupRawSnapshot?> = emptyArray()
    private var proxyGeneration: Long = 0L
    // 仅在策略组名列表发生变化时递增，避免服务启停或重载时无故销毁 HorizontalPager 与滚动位置
    private var proxyUiRebindGeneration: Long = 0L
    private var proxyInitialized: Boolean = false
    private var proxyNeedsSync: Boolean = false
    private val testedProxyGroups = HashSet<String>()
    private val proxyUrlTestJobs = HashMap<String, Job>()
    // 记录正在取消固定态的自动策略组名，防止快速连点触发重复 IPC 与重复 Toast
    private val clearingFixedProxyGroups = HashSet<String>()

    // 配置页运行时状态（追踪后台真实更新中的配置 UUID 集合，驱动全部更新与单卡实时转圈）
    private var profilesByUuid: Map<UUID, Profile> = emptyMap()
    private var profilesInitialized: Boolean = false
    private val updatingAllBatchUuids = HashSet<UUID>()
    private val profileUpdateTimeoutJobs = HashMap<UUID, Job>()
    private var externalProvidersRefreshJob: Job? = null

    // 前台、启停过渡与更新检查运行时状态
    private var isForeground: Boolean = false
    private var initialBootstrapDone: Boolean = false
    private var checkingUpdate: Boolean = false
    private var aboutDialogVisible: Boolean = false
    private var retrySilentUpdateOnClashStart: Boolean = false
    private var autoUpdateTriggeredOnce: Boolean = false
    private var trafficTickerJob: Job? = null
    private var elapsedTickerJob: Job? = null
    private var transitionTimeoutJob: Job? = null

    init {
        viewModelScope.launch {
            bootstrapInitialData()
        }
        viewModelScope.launch {
            observeRuntimeEvents()
        }
        viewModelScope.launch {
            ClashRuntimeBus.clashRunning.collect { running ->
                val shouldClearTransition =
                    (running && mainState.transitionState == ClashTransitionState.Starting) ||
                        (!running && mainState.transitionState == ClashTransitionState.Stopping)
                if (shouldClearTransition) {
                    transitionTimeoutJob?.cancel()
                    transitionTimeoutJob = null
                }
                if (!running) {
                    _trafficFlow.value = HomeTrafficSnapshot()
                }
                mainState = mainState.copy(
                    clashRunning = running,
                    transitionState = if (shouldClearTransition) {
                        ClashTransitionState.Idle
                    } else {
                        mainState.transitionState
                    },
                )
                updateTickers()
            }
        }
    }

    private suspend fun bootstrapInitialData() {
        fetchHome()
        refreshHomeNodeSummary()
        refreshHomeLogsSummary()
        settingsState = settingsState.copy(
            appVersion = queryAppShortVersionName(),
            darkMode = uiStore.darkMode,
            vpnEnabled = uiStore.enableVpn,
        )
        fetchProfiles()
        profilesInitialized = true
        refreshExternalProfileProviders()
        refreshProxyTab(forceRebind = true, reloadIfUnchanged = true)
        initialBootstrapDone = true

        viewModelScope.launch(Dispatchers.IO) {
            AppUpdater.cleanupOldApks(appContext)
        }
    }

    /**
     * 主壳进入前台时同步最新数据，并在首次进入满足自动检查条件时触发静默更新检查。
     */
    fun onHostStarted(
        activity: Activity,
        launchUnknownSourcesSettings: suspend (Intent) -> Unit,
        showToast: (message: String, duration: ToastDuration, actionLabel: String?, onAction: (() -> Unit)?) -> Unit,
    ) {
        val wasForeground = isForeground
        isForeground = true
        updateTickers()

        if (!autoUpdateTriggeredOnce && AppUpdater.shouldAutoCheck(uiStore)) {
            autoUpdateTriggeredOnce = true
            viewModelScope.launch {
                runUpdateCheck(
                    activity = activity,
                    isManual = false,
                    launchUnknownSourcesSettings = launchUnknownSourcesSettings,
                    showToast = showToast,
                )
            }
        }

        if (!initialBootstrapDone || wasForeground) return

        viewModelScope.launch {
            fetchHome()
            refreshHomeNodeSummary()
            refreshHomeLogsSummary()
            refreshSettingsSummary()
            fetchProfiles()
            profilesInitialized = true

            if (mainState.currentTab == MainTab.Proxy) {
                refreshProxyTab(forceRebind = false, reloadIfUnchanged = true)
            } else {
                proxyNeedsSync = true
            }
        }
    }

    fun onHostStopped() {
        isForeground = false
        updateTickers()
    }

    private fun updateTickers() {
        // 仅当应用在前台、核心正在运行且用户正停留在首页签时启用 1Hz 流量 IPC 轮询，离开首页立即暂停省电
        val shouldRunTraffic = isForeground &&
            ClashRuntimeBus.clashRunning.value &&
            mainState.currentTab == MainTab.Home
        if (shouldRunTraffic && trafficTickerJob?.isActive != true) {
            trafficTickerJob = viewModelScope.launch {
                while (isActive) {
                    queryAndPublishTraffic()
                    delay(TimeUnit.SECONDS.toMillis(1))
                }
            }
        } else if (!shouldRunTraffic) {
            trafficTickerJob?.cancel()
            trafficTickerJob = null
        }

        if (isForeground && elapsedTickerJob?.isActive != true) {
            elapsedTickerJob = viewModelScope.launch {
                while (isActive) {
                    delay(TimeUnit.MINUTES.toMillis(1))
                    updateElapsedTimers()
                }
            }
        } else if (!isForeground) {
            elapsedTickerJob?.cancel()
            elapsedTickerJob = null
        }
    }

    private suspend fun queryAndPublishTraffic() {
        try {
            // 同一次 Binder 会话内合并查询累计总流量与实时瞬时速率，减少跨进程调用开销
            val (total, now) = withClash {
                queryTrafficTotal() to queryTrafficNow()
            }
            val next = HomeTrafficSnapshot(
                totalText = total.trafficTotal(),
                uploadText = "${now.trafficUpload()}/s",
                downloadText = "${now.trafficDownload()}/s",
            )
            if (_trafficFlow.value != next) {
                _trafficFlow.value = next
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Unit
        }
    }

    private fun updateElapsedTimers() {
        mainState = mainState.copy(elapsedRefreshTick = mainState.elapsedRefreshTick + 1)
        profilesState = profilesState.copy(currentTimeMillis = System.currentTimeMillis())
    }

    private fun setTransitionState(next: ClashTransitionState, timeoutMs: Long = 12_000L) {
        transitionTimeoutJob?.cancel()
        transitionTimeoutJob = null
        if (mainState.transitionState != next) {
            mainState = mainState.copy(transitionState = next)
        }
        if (next != ClashTransitionState.Idle) {
            // 兜底超时保护，防止系统广播丢失导致首页主按钮长期卡在启动/停止过渡态
            transitionTimeoutJob = viewModelScope.launch {
                delay(timeoutMs)
                if (mainState.transitionState == next) {
                    mainState = mainState.copy(transitionState = ClashTransitionState.Idle)
                }
            }
        }
    }

    private suspend fun observeRuntimeEvents() {
        ClashRuntimeBus.events.collect { event ->
            when (event) {
                ClashRuntimeEvent.ServiceRecreated,
                ClashRuntimeEvent.ClashStart,
                is ClashRuntimeEvent.ClashStop,
                ClashRuntimeEvent.ProfileLoaded,
                ClashRuntimeEvent.ProfileChanged -> {
                    if (event == ClashRuntimeEvent.ServiceRecreated ||
                        event == ClashRuntimeEvent.ClashStart ||
                        event is ClashRuntimeEvent.ClashStop
                    ) {
                        setTransitionState(ClashTransitionState.Idle)
                    }
                    if (event == ClashRuntimeEvent.ServiceRecreated) {
                        clearAllProfilesUpdating()
                    }

                    fetchHome(preferOverrideMode = event == ClashRuntimeEvent.ClashStart)

                    if (event == ClashRuntimeEvent.ProfileChanged || event == ClashRuntimeEvent.ServiceRecreated) {
                        fetchProfiles()
                        profilesInitialized = true
                    }

                    refreshProxyTab(forceRebind = true, reloadIfUnchanged = true)
                    refreshHomeNodeSummary()
                }

                is ClashRuntimeEvent.ProfileUpdateCompleted -> {
                    event.uuid?.let(::clearProfileUpdating)
                    fetchHome()
                    fetchProfiles()
                    profilesInitialized = true
                    refreshHomeNodeSummary()
                }

                is ClashRuntimeEvent.ProfileUpdateFailed -> {
                    event.uuid?.let(::clearProfileUpdating)
                }
            }
        }
    }

    /**
     * 若冷启动因未开启代理导致静默检查失败，在本次 Clash 启动后补查一次。
     */
    fun maybeRetrySilentUpdate(
        activity: Activity,
        launchUnknownSourcesSettings: suspend (Intent) -> Unit,
        showToast: (message: String, duration: ToastDuration, actionLabel: String?, onAction: (() -> Unit)?) -> Unit,
    ) {
        if (!retrySilentUpdateOnClashStart || !AppUpdater.shouldAutoCheck(uiStore)) return
        retrySilentUpdateOnClashStart = false
        viewModelScope.launch {
            runUpdateCheck(
                activity = activity,
                isManual = false,
                launchUnknownSourcesSettings = launchUnknownSourcesSettings,
                showToast = showToast,
            )
        }
    }

    // ==================== Tab 导航与预见式返回 ====================

    fun selectTab(tab: MainTab, smoothScroll: Boolean = true) {
        val changed = mainState.currentTab != tab
        val cur = mainState
        if (predictiveBackController.active || predictiveBackController.progress != 0f) {
            predictiveBackController.snapReset()
        }
        mainState = cur.copy(
            currentTab = tab,
            tabTransitionSmooth = smoothScroll,
            tabSelectionToken = cur.tabSelectionToken + 1,
        )

        if (!changed) return

        // 切换页签后立即同步 1Hz 流量轮询（离开首页暂停，回到首页立即拉取并恢复）
        updateTickers()

        when (tab) {
            MainTab.Proxy -> {
                if (!proxyInitialized || proxyNeedsSync || proxyOnlineMode != clashRunning) {
                    viewModelScope.launch {
                        refreshProxyTab(forceRebind = false, reloadIfUnchanged = true)
                    }
                }
            }
            MainTab.Profiles -> {
                profilesState = profilesState.copy(currentTimeMillis = System.currentTimeMillis())
                if (!profilesInitialized) {
                    viewModelScope.launch {
                        fetchProfiles()
                        profilesInitialized = true
                    }
                }
            }
            MainTab.Home -> {
                mainState = mainState.copy(elapsedRefreshTick = mainState.elapsedRefreshTick + 1)
                viewModelScope.launch { refreshHomeLogsSummary() }
            }
            MainTab.Settings -> {
                refreshSettingsSummary()
            }
        }
    }

    /**
     * 跳转到代理页签并直接定位到指定策略组（供首页“当前节点”卡片点击联动）。
     */
    fun navigateToProxyGroup(groupName: String) {
        val target = groupName.trim()
        if (target.isNotEmpty()) {
            if (uiStore.proxyLastGroup != target) {
                uiStore.proxyLastGroup = target
            }
            proxyState = proxyState.copy(
                targetGroupName = target,
                targetGroupToken = proxyState.targetGroupToken + 1,
            )
        }
        selectTab(MainTab.Proxy, smoothScroll = true)
    }

    fun onTabReselected(tab: MainTab) {
        when (tab) {
            MainTab.Home -> mainState = mainState.copy(scrollToTopToken = mainState.scrollToTopToken + 1)
            MainTab.Proxy -> {
                if (proxyState.groupNames.isNotEmpty()) {
                    proxyState = proxyState.copy(scrollToTopToken = proxyState.scrollToTopToken + 1)
                }
            }
            MainTab.Profiles -> {
                profilesState = profilesState.copy(scrollToTopToken = profilesState.scrollToTopToken + 1)
            }
            MainTab.Settings -> {
                settingsState = settingsState.copy(scrollToTopToken = settingsState.scrollToTopToken + 1)
            }
        }
    }

    fun updateTabPredictiveBack(progress: Float, fromLeftEdge: Boolean) {
        predictiveBackController.update(progress = progress, fromLeftEdge = fromLeftEdge)
    }

    fun cancelTabPredictiveBack() {
        predictiveBackController.cancel()
    }

    fun commitTabPredictiveBackToHome() {
        predictiveBackController.snapReset()
        selectTab(MainTab.Home, smoothScroll = true)
    }

    // ==================== 首页核心启停与模式覆写 ====================

    private var togglingClashStatus = false

    fun toggleClashStatus(
        launchVpnPrepare: suspend (Intent) -> Int,
        showToast: (message: String, duration: ToastDuration, actionLabel: String?, onAction: (() -> Unit)?) -> Unit,
    ) {
        // 防连续双击重入以及过渡期重复点击，避免取消前一次 VPN 授权等待并误报启动失败
        if (togglingClashStatus || mainState.transitionState != ClashTransitionState.Idle) return
        togglingClashStatus = true

        viewModelScope.launch {
            try {
                if (clashRunning) {
                    setTransitionState(ClashTransitionState.Stopping, timeoutMs = 10_000L)
                    appContext.stopClashService()
                } else {
                    val active = withProfile { queryActive() }
                    if (active == null || !active.imported) {
                        showToast(
                            appContext.getString(DesignR.string.no_profile_selected),
                            ToastDuration.Long,
                            appContext.getString(DesignR.string.profiles),
                        ) {
                            selectTab(MainTab.Profiles, smoothScroll = true)
                        }
                        return@launch
                    }

                    setTransitionState(ClashTransitionState.Starting, timeoutMs = 15_000L)
                    val vpnRequest = appContext.startClashService()
                    try {
                        if (vpnRequest != null) {
                            // 等待系统 VPN 授权弹窗期间暂停过渡超时计时，待用户操作返回后再继续计时
                            transitionTimeoutJob?.cancel()
                            transitionTimeoutJob = null
                            val resultCode = launchVpnPrepare(vpnRequest)
                            if (resultCode == Activity.RESULT_OK) {
                                setTransitionState(ClashTransitionState.Starting, timeoutMs = 15_000L)
                                appContext.startClashService()
                            } else {
                                setTransitionState(ClashTransitionState.Idle)
                                showToast(
                                    appContext.getString(DesignR.string.vpn_permission_denied),
                                    ToastDuration.Long,
                                    null,
                                    null,
                                )
                            }
                        }
                    } catch (e: CancellationException) {
                        setTransitionState(ClashTransitionState.Idle)
                        throw e
                    } catch (e: Exception) {
                        setTransitionState(ClashTransitionState.Idle)
                        Log.w("Start VPN service failed", e)
                        showToast(
                            appContext.getString(DesignR.string.unable_to_start_vpn),
                            ToastDuration.Long,
                            null,
                            null,
                        )
                    }
                }
            } catch (e: CancellationException) {
                setTransitionState(ClashTransitionState.Idle)
                throw e
            } finally {
                togglingClashStatus = false
            }
        }
    }

    fun applyTunnelModeOverride(
        targetMode: TunnelState.Mode?,
        fromProxyMenu: Boolean,
        showToast: (message: String, duration: ToastDuration, actionLabel: String?, onAction: (() -> Unit)?) -> Unit,
    ) {
        viewModelScope.launch {
            val online = clashRunning

            if (fromProxyMenu && proxyOverrideMode == targetMode) {
                proxyState = proxyState.copy(overrideMode = proxyOverrideMode)
                return@launch
            }
            if (!fromProxyMenu && targetMode != null && currentTunnelMode == targetMode) {
                if (proxyOverrideMode == targetMode || (online && proxyOverrideMode == null)) {
                    return@launch
                }
            }

            try {
                val resolvedMode = if (targetMode != null) {
                    // 规则 / 全局 / 直连模式走免重载热切换（运行中立即生效，未运行时安全落盘）
                    val switched = withClash {
                        setTunnelMode(targetMode)
                    }
                    if (!switched) {
                        throw IllegalStateException(appContext.getString(DesignR.string.error))
                    }
                    targetMode
                } else {
                    // 代理页菜单选择“跟随配置”时清空模式覆写，交由配置重载恢复配置文件内定义的 mode
                    withClash {
                        if (queryOverride(Clash.OverrideSlot.Session).mode != null) {
                            clearOverride(Clash.OverrideSlot.Session)
                        }
                        val override = queryOverride(Clash.OverrideSlot.Persist)
                        override.mode = null
                        patchOverride(Clash.OverrideSlot.Persist, override)
                        queryTunnelState().mode
                    }
                }

                proxyOverrideMode = targetMode
                proxyState = proxyState.copy(overrideMode = targetMode)

                currentTunnelMode = resolvedMode
                mainState = mainState.copy(mode = normalizeMode(resolvedMode))

                if (online) {
                    if (fromProxyMenu && targetMode == null) {
                        showToast(
                            appContext.getString(DesignR.string.mode_follow_profile_tips),
                            ToastDuration.Short,
                            null,
                            null,
                        )
                    }
                    // 免重载热切换不会触发 ProfileLoaded 广播，切换全局/非全局模式时主动同步代理页 GLOBAL 分组
                    if (targetMode != null) {
                        refreshProxyTab(forceRebind = false, reloadIfUnchanged = false)
                    }
                    refreshHomeNodeSummary()
                } else {
                    // 离线态切换模式时给出明确预选提示，告知用户启动服务后生效
                    val toastMessage = if (targetMode == null) {
                        appContext.getString(DesignR.string.mode_follow_profile_tips)
                    } else {
                        val modeLabel = appContext.getString(resolveModeLabelRes(targetMode))
                        appContext.getString(DesignR.string.format_mode_preselected, modeLabel)
                    }
                    showToast(toastMessage, ToastDuration.Short, null, null)
                    refreshProxyTab(forceRebind = false, reloadIfUnchanged = false)
                    refreshHomeNodeSummary()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Apply tunnel mode override failed: $targetMode (online=$online)", e)
                if (fromProxyMenu) {
                    proxyState = proxyState.copy(overrideMode = proxyOverrideMode)
                }
                showToast(
                    e.message ?: appContext.getString(DesignR.string.error),
                    ToastDuration.Short,
                    null,
                    null,
                )
            }
        }
    }

    private fun resolveModeLabelRes(mode: TunnelState.Mode): Int {
        return when (mode) {
            TunnelState.Mode.Global -> DesignR.string.mode_global_short
            TunnelState.Mode.Direct -> DesignR.string.mode_direct_short
            else -> DesignR.string.mode_rule_short
        }
    }

    // ==================== 代理页签交互 ====================

    fun onProxyGroupSelected(groupIndex: Int, groupName: String) {
        if (uiStore.proxyLastGroup != groupName) {
            uiStore.proxyLastGroup = groupName
        }
    }

    fun onProxyToggleExcludeNotSelectable(exclude: Boolean) {
        uiStore.proxyExcludeNotSelectable = exclude
        proxyState = proxyState.copy(excludeNotSelectable = exclude)
        viewModelScope.launch {
            refreshProxyTab(forceRebind = false, reloadIfUnchanged = false)
        }
    }

    fun onProxyToggleHideTimeoutNodes(hide: Boolean) {
        if (proxyState.hideTimeoutNodes == hide) return
        proxyState = proxyState.copy(hideTimeoutNodes = hide)
    }

    fun onProxySelectLine(line: Int) {
        val safeLine = line.coerceIn(1, 3)
        uiStore.proxyLine = safeLine
        // 切换网格列数仅影响前端排版，无需重新通过 IPC 重查所有策略组
        proxyState = proxyState.copy(proxyLine = safeLine)
    }

    fun onProxySelectSort(sort: ProxySort) {
        uiStore.proxySort = sort
        proxyState = proxyState.copy(proxySort = sort)
        reloadAllProxyGroups()
    }

    /**
     * 判断策略组是否为支持手动固定与恢复自动的自动策略组（URLTest / Fallback）。
     */
    private fun isPinnableAutoGroup(groupType: String): Boolean {
        return groupType == "URLTest" || groupType == "Fallback"
    }

    fun onProxySelectNode(
        groupIndex: Int,
        proxyName: String,
        showToast: (message: String, duration: ToastDuration, actionLabel: String?, onAction: (() -> Unit)?) -> Unit,
    ) {
        viewModelScope.launch {
            val generation = proxyGeneration
            val groupName = proxyGroupNames.getOrNull(groupIndex) ?: return@launch
            val state = proxyStates.getOrNull(groupIndex) ?: return@launch
            val currentPage = proxyState.pages.getOrNull(groupIndex) ?: return@launch
            if (!currentPage.selectable) return@launch

            val isAutoPinnable = isPinnableAutoGroup(currentPage.groupType)
            // 已固定的自动策略组再次点击当前已固定节点直接忽略，防重复提交与误触
            if (isAutoPinnable && proxyName == currentPage.fixedNodeName) return@launch

            val online = proxyOnlineMode

            try {
                val patched = withClash {
                    if (online) {
                        patchSelector(groupName, proxyName)
                    } else {
                        patchOfflineSelector(groupName, proxyName)
                    }
                }
                if (!patched || generation != proxyGeneration) return@launch

                if (!isAutoPinnable) {
                    // Selector 分组维持原有极速局部重绘逻辑
                    state.now = proxyName
                    // 仅局部重建当前策略组及引用了该组的父策略组快照，避免全量重建全部 20 个分组
                    redrawProxyAfterSelection(changedGroupIndex = groupIndex, changedGroupName = groupName)
                    refreshHomeNodeSummary()
                    return@launch
                }

                if (online) {
                    // URLTest / Fallback 在线点选后重新拉取该组，确保超时降级态（fixed != now）或自动解锁与内核真实状态一致
                    val reloaded = reloadProxyGroup(index = groupIndex, expectedGeneration = generation)
                    if (generation != proxyGeneration) return@launch
                    if (reloaded) {
                        // 当前组已由 reloadProxyGroup 刷新，只需联动重绘引用该组的父策略组
                        redrawProxyAfterSelection(
                            changedGroupIndex = groupIndex,
                            changedGroupName = groupName,
                            includeChangedGroup = false,
                        )
                    } else {
                        state.now = proxyName
                        redrawProxyAfterSelection(
                            changedGroupIndex = groupIndex,
                            changedGroupName = groupName,
                            updateFixedNode = true,
                            fixedNodeName = proxyName,
                        )
                    }
                    refreshHomeNodeSummary()
                } else {
                    // 离线模式直接写入预选节点与固定态，并局部重绘当前组、关联父组及首页摘要
                    state.now = proxyName
                    redrawProxyAfterSelection(
                        changedGroupIndex = groupIndex,
                        changedGroupName = groupName,
                        updateFixedNode = true,
                        fixedNodeName = proxyName,
                    )
                    refreshHomeNodeSummary()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Select proxy node failed: $groupName -> $proxyName (online=$online)", e)
                showToast(
                    e.message ?: appContext.getString(DesignR.string.error),
                    ToastDuration.Short,
                    null,
                    null,
                )
            }
        }
    }

    /**
     * 取消 URLTest / Fallback 策略组的手动固定节点，恢复为内核自动选择并刷新联动视图。
     */
    fun onProxyClearFixedNode(
        groupIndex: Int,
        showToast: (message: String, duration: ToastDuration, actionLabel: String?, onAction: (() -> Unit)?) -> Unit,
    ) {
        viewModelScope.launch {
            val generation = proxyGeneration
            val groupName = proxyGroupNames.getOrNull(groupIndex) ?: return@launch
            val currentPage = proxyState.pages.getOrNull(groupIndex) ?: return@launch
            if (!isPinnableAutoGroup(currentPage.groupType) || currentPage.fixedNodeName == null) {
                return@launch
            }
            if (!clearingFixedProxyGroups.add(groupName)) return@launch

            val online = proxyOnlineMode
            try {
                val cleared = withClash {
                    if (online) {
                        clearSelector(groupName)
                    } else {
                        clearOfflineSelector(groupName)
                    }
                }
                if (!cleared || generation != proxyGeneration) return@launch

                // 重新拉取该组以同步内核自动选出的最新 now 与清空后的 fixed 状态
                val reloaded = reloadProxyGroup(index = groupIndex, expectedGeneration = generation)
                if (generation != proxyGeneration) return@launch
                if (reloaded) {
                    redrawProxyAfterSelection(
                        changedGroupIndex = groupIndex,
                        changedGroupName = groupName,
                        includeChangedGroup = false,
                    )
                } else {
                    redrawProxyAfterSelection(
                        changedGroupIndex = groupIndex,
                        changedGroupName = groupName,
                        updateFixedNode = true,
                        fixedNodeName = null,
                    )
                }
                refreshHomeNodeSummary()
                showToast(
                    appContext.getString(DesignR.string.proxy_group_restored_auto),
                    ToastDuration.Short,
                    null,
                    null,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Clear fixed proxy node failed: $groupName (online=$online)", e)
                showToast(
                    e.message ?: appContext.getString(DesignR.string.error),
                    ToastDuration.Short,
                    null,
                    null,
                )
            } finally {
                clearingFixedProxyGroups.remove(groupName)
            }
        }
    }

    fun onProxyUrlTest(
        groupIndex: Int,
        showToast: (message: String, duration: ToastDuration, actionLabel: String?, onAction: (() -> Unit)?) -> Unit,
    ) {
        val currentPages = proxyState.pages
        if (groupIndex !in currentPages.indices) return

        val groupName = proxyGroupNames.getOrNull(groupIndex) ?: return
        val existingJob = proxyUrlTestJobs[groupName]
        // 测速进行中再次点击立即取消当前测速协程，避免用户卡死等待超时
        if (currentPages[groupIndex].urlTesting || existingJob?.isActive == true) {
            proxyUrlTestJobs.remove(groupName)?.cancel()
            finishProxyUrlTesting(groupIndex)
            showToast(
                appContext.getString(DesignR.string.proxy_delay_test_cancelled),
                ToastDuration.Short,
                null,
                null,
            )
            return
        }

        val generation = proxyGeneration
        val online = proxyOnlineMode

        val updatedPages = currentPages.toMutableList()
        updatedPages[groupIndex] = updatedPages[groupIndex].copy(urlTesting = true)
        proxyState = proxyState.copy(pages = updatedPages)

        val testJob = viewModelScope.launch(proxyJobs, start = CoroutineStart.LAZY) {
            val selfJob = coroutineContext[Job]
            var reloadSucceeded = false
            try {
                withClash {
                    if (online) {
                        healthCheck(groupName)
                    } else {
                        offlineHealthCheck(groupName)
                    }
                }
                if (generation == proxyGeneration && isActive) {
                    testedProxyGroups.add(groupName)
                    reloadSucceeded = reloadProxyGroup(index = groupIndex, expectedGeneration = generation)
                    if (reloadSucceeded) {
                        val testableNodes = proxyState.pages.getOrNull(groupIndex)?.nodes
                            .orEmpty()
                            .filter { it.isTestableLeaf }
                        val availableCount = testableNodes.count { it.hasValidDelay }
                        val timeoutCount = (testableNodes.size - availableCount).coerceAtLeast(0)
                        showToast(
                            appContext.getString(
                                DesignR.string.proxy_delay_test_summary,
                                availableCount,
                                timeoutCount,
                            ),
                            ToastDuration.Short,
                            null,
                            null,
                        )
                        refreshHomeNodeSummary()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Proxy url test failed: $groupName (online=$online)", e)
                if (generation == proxyGeneration && isActive) {
                    showToast(
                        e.message ?: appContext.getString(DesignR.string.error),
                        ToastDuration.Short,
                        null,
                        null,
                    )
                }
            } finally {
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    if (proxyUrlTestJobs[groupName] === selfJob) {
                        proxyUrlTestJobs.remove(groupName)
                    }
                    if (!reloadSucceeded && generation == proxyGeneration) {
                        finishProxyUrlTesting(groupIndex)
                    }
                }
            }
        }
        proxyUrlTestJobs[groupName] = testJob
        testJob.start()
    }

    // ==================== 配置页签交互 ====================

    private fun markProfilesUpdating(uuids: Collection<UUID>, isBatchAll: Boolean) {
        if (uuids.isEmpty()) return
        if (isBatchAll) {
            updatingAllBatchUuids.addAll(uuids)
        }
        val nextSet = mainState.updatingProfileUuids + uuids
        mainState = mainState.copy(updatingProfileUuids = nextSet)
        profilesState = profilesState.copy(allUpdating = updatingAllBatchUuids.isNotEmpty())

        for (uuid in uuids) {
            profileUpdateTimeoutJobs[uuid]?.cancel()
            // 60 秒兜底超时，防止后台更新服务异常中断未发出完成/失败广播时一直转圈
            profileUpdateTimeoutJobs[uuid] = viewModelScope.launch {
                delay(TimeUnit.SECONDS.toMillis(60))
                clearProfileUpdating(uuid)
            }
        }
    }

    private fun clearProfileUpdating(uuid: UUID) {
        profileUpdateTimeoutJobs.remove(uuid)?.cancel()
        updatingAllBatchUuids.remove(uuid)
        if (uuid in mainState.updatingProfileUuids) {
            mainState = mainState.copy(updatingProfileUuids = mainState.updatingProfileUuids - uuid)
        }
        val stillUpdatingAll = updatingAllBatchUuids.isNotEmpty()
        if (profilesState.allUpdating != stillUpdatingAll) {
            profilesState = profilesState.copy(allUpdating = stillUpdatingAll)
        }
    }

    private fun clearAllProfilesUpdating() {
        profileUpdateTimeoutJobs.values.forEach { it.cancel() }
        profileUpdateTimeoutJobs.clear()
        updatingAllBatchUuids.clear()
        if (mainState.updatingProfileUuids.isNotEmpty()) {
            mainState = mainState.copy(updatingProfileUuids = emptySet())
        }
        if (profilesState.allUpdating) {
            profilesState = profilesState.copy(allUpdating = false)
        }
    }

    fun onProfileClick(
        item: ProfileCardUiModel,
        onEditProfile: (UUID) -> Unit,
        showToast: (message: String, duration: ToastDuration, actionLabel: String?, onAction: (() -> Unit)?) -> Unit,
    ) {
        val profile = profilesByUuid[item.uuid] ?: return
        viewModelScope.launch {
            if (profile.imported) {
                withProfile { setActive(profile) }
            } else {
                showToast(
                    appContext.getString(DesignR.string.active_unsaved_tips),
                    ToastDuration.Long,
                    appContext.getString(DesignR.string.edit),
                ) {
                    onEditProfile(profile.uuid)
                }
            }
        }
    }

    fun onProfileUpdateAll(
        showToast: (message: String, duration: ToastDuration, actionLabel: String?, onAction: (() -> Unit)?) -> Unit,
    ) {
        if (updatingAllBatchUuids.isNotEmpty() || profilesState.allUpdating) return

        viewModelScope.launch {
            val targetUuids = try {
                withProfile {
                    queryAll()
                        .filter { it.imported && it.type != Profile.Type.File }
                        .map { it.uuid }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Query profiles for update all failed", e)
                if (isActive) {
                    showToast(
                        e.message ?: appContext.getString(DesignR.string.error),
                        ToastDuration.Long,
                        null,
                        null,
                    )
                }
                return@launch
            }

            if (targetUuids.isEmpty()) return@launch
            // 提前登记所有待更新 UUID，等待 ClashRuntimeBus 广播完成/失败或 60s 超时后再停止转圈
            markProfilesUpdating(targetUuids, isBatchAll = true)

            for (uuid in targetUuids) {
                try {
                    withProfile { update(uuid) }
                } catch (e: CancellationException) {
                    clearProfileUpdating(uuid)
                    throw e
                } catch (e: Exception) {
                    clearProfileUpdating(uuid)
                    val safeError = redactSensitiveText(e.message ?: e.javaClass.simpleName)
                    Log.w("Update profile failed in batch: $uuid ($safeError)")
                    if (isActive) {
                        showToast(
                            e.message?.let(::redactSensitiveText) ?: appContext.getString(DesignR.string.error),
                            ToastDuration.Long,
                            null,
                            null,
                        )
                    }
                }
            }
        }
    }

    fun onProfileUpdate(
        item: ProfileCardUiModel,
        showToast: (message: String, duration: ToastDuration, actionLabel: String?, onAction: (() -> Unit)?) -> Unit,
    ) {
        val profile = profilesByUuid[item.uuid] ?: return
        if (profile.uuid in mainState.updatingProfileUuids) return

        markProfilesUpdating(listOf(profile.uuid), isBatchAll = false)
        viewModelScope.launch {
            try {
                withProfile { update(profile.uuid) }
            } catch (e: CancellationException) {
                clearProfileUpdating(profile.uuid)
                throw e
            } catch (e: Exception) {
                clearProfileUpdating(profile.uuid)
                val safeError = redactSensitiveText(e.message ?: e.javaClass.simpleName)
                Log.w("Update profile failed: ${profile.uuid} ($safeError)")
                showToast(
                    e.message?.let(::redactSensitiveText) ?: appContext.getString(DesignR.string.error),
                    ToastDuration.Long,
                    null,
                    null,
                )
            }
        }
    }

    fun onProfileDelete(
        item: ProfileCardUiModel,
        activityContext: Context,
        showToast: (message: String, duration: ToastDuration, actionLabel: String?, onAction: (() -> Unit)?) -> Unit,
    ) {
        val profile = profilesByUuid[item.uuid] ?: return
        viewModelScope.launch {
            // 永久删除配置前必须二次确认；若当前配置正在使用中额外给出醒目提醒
            val messageRes = if (profile.active) {
                DesignR.string.delete_active_profile_message
            } else {
                DesignR.string.delete_profile_message
            }
            val confirmed = activityContext.showLiquidAlertDialog(
                title = activityContext.getString(DesignR.string.delete_profile_title),
                message = activityContext.getString(messageRes, profile.name),
                positiveText = activityContext.getString(DesignR.string.delete),
                negativeText = activityContext.getString(DesignR.string.cancel),
                cancelable = true,
            ) == AlertDialogAction.Positive
            if (!confirmed) return@launch

            try {
                withProfile { delete(profile.uuid) }
                clearProfileUpdating(profile.uuid)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Delete profile failed: ${profile.uuid}", e)
                showToast(
                    e.message ?: appContext.getString(DesignR.string.error),
                    ToastDuration.Long,
                    null,
                    null,
                )
            }
        }
    }

    fun onProfileDuplicate(
        item: ProfileCardUiModel,
        onNavigateProperties: (UUID) -> Unit,
        showToast: (message: String, duration: ToastDuration, actionLabel: String?, onAction: (() -> Unit)?) -> Unit,
    ) {
        val profile = profilesByUuid[item.uuid] ?: return
        viewModelScope.launch {
            try {
                val uuid = withProfile { clone(profile.uuid) }
                onNavigateProperties(uuid)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Clone profile failed: ${profile.uuid}", e)
                showToast(
                    e.message ?: appContext.getString(DesignR.string.error),
                    ToastDuration.Long,
                    null,
                    null,
                )
            }
        }
    }

    fun onProfileShareQrCode(
        item: ProfileCardUiModel,
        activityContext: Context,
        showToast: (message: String, duration: ToastDuration, actionLabel: String?, onAction: (() -> Unit)?) -> Unit,
    ) {
        val profile = profilesByUuid[item.uuid] ?: return
        if (profile.type != Profile.Type.Url || profile.source.isBlank()) return

        viewModelScope.launch {
            val bitmap = withContext(Dispatchers.Default) {
                generateProfileQrCodeBitmap(profile.source, 768)
            }
            if (bitmap == null) {
                showToast(
                    appContext.getString(DesignR.string.qr_code_generation_failed),
                    ToastDuration.Long,
                    null,
                    null,
                )
                return@launch
            }

            val imageBitmap = bitmap.asImageBitmap()
            activityContext.showLiquidCustomModal(
                defaultResult = Unit,
                cancellable = true,
            ) { backdrop, finish ->
                ProfileQrCodeModalContent(
                    profileName = profile.name,
                    qrBitmap = imageBitmap,
                    backdrop = backdrop,
                    onClose = { finish(Unit) },
                )
            }
        }
    }

    /**
     * 在 IO 线程刷新外部配置提供方列表，供配置页「+」号悬浮菜单展示（避免并发重复查询）。
     */
    fun refreshExternalProfileProviders() {
        if (externalProvidersRefreshJob?.isActive == true) return
        externalProvidersRefreshJob = viewModelScope.launch {
            externalProfileProviders = queryExternalProfileProviders(appContext)
        }
    }

    fun onCreateBuiltInProfile(
        type: Profile.Type,
        onCreated: (UUID) -> Unit,
        showToast: (message: String, duration: ToastDuration, actionLabel: String?, onAction: (() -> Unit)?) -> Unit,
    ) {
        viewModelScope.launch {
            try {
                val name = appContext.getString(DesignR.string.new_profile)
                val uuid = withProfile { create(type, name) }
                onCreated(uuid)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Create built-in profile failed: $type", e)
                showToast(
                    e.message ?: appContext.getString(DesignR.string.error),
                    ToastDuration.Long,
                    null,
                    null,
                )
            }
        }
    }

    fun onCreateQrOrClipboardProfile(
        url: String,
        name: String? = null,
        onCreated: (UUID) -> Unit,
        showToast: (message: String, duration: ToastDuration, actionLabel: String?, onAction: (() -> Unit)?) -> Unit,
    ) {
        val parsed = parseProfileImportLink(url)
        val resolvedUrl = parsed?.url ?: url.trim()
        val resolvedName = name?.trim()?.takeIf { it.isNotBlank() }
            ?: parsed?.name?.takeIf { it.isNotBlank() }
            ?: appContext.getString(DesignR.string.new_profile)

        viewModelScope.launch {
            try {
                val uuid = withProfile {
                    create(
                        type = Profile.Type.Url,
                        name = resolvedName,
                        source = resolvedUrl,
                    )
                }
                onCreated(uuid)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val safeError = redactSensitiveText(e.message ?: e.javaClass.simpleName)
                Log.w("Create URL profile from QR/clipboard failed: $safeError")
                showToast(
                    e.message?.let(::redactSensitiveText) ?: appContext.getString(DesignR.string.error),
                    ToastDuration.Long,
                    null,
                    null,
                )
            }
        }
    }

    fun onCreateExternalProfile(
        uri: Uri,
        initialName: String?,
        onCreated: (UUID) -> Unit,
        showToast: (message: String, duration: ToastDuration, actionLabel: String?, onAction: (() -> Unit)?) -> Unit,
    ) {
        viewModelScope.launch {
            try {
                val fallbackName = appContext.getString(DesignR.string.new_profile)
                val uuid = withProfile {
                    create(
                        Profile.Type.External,
                        initialName ?: fallbackName,
                        uri.toString(),
                    )
                }
                onCreated(uuid)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 对订阅 URI 与异常文本脱敏后再写日志，避免明文 URL/token 落入 Logcat
                val safeUri = redactSensitiveText(uri.toString())
                val safeError = redactSensitiveText(e.message ?: e.javaClass.simpleName)
                Log.w("Create external profile failed: $safeUri ($safeError)")
                showToast(
                    e.message?.let(::redactSensitiveText) ?: appContext.getString(DesignR.string.error),
                    ToastDuration.Long,
                    null,
                    null,
                )
            }
        }
    }

    fun buildExternalAppDetailIntent(provider: ProfileProvider.External): Intent? {
        return buildExternalProviderDetailIntent(provider)
    }

    // ==================== 设置页签：检查更新与关于弹窗 ====================

    fun refreshSettingsSummary() {
        settingsState = settingsState.copy(
            darkMode = uiStore.darkMode,
            vpnEnabled = uiStore.enableVpn,
        )
    }

    /**
     * 清理运行中内核的 FakeIP 映射缓存；服务未运行时直接提示用户先启动服务。
     */
    fun flushFakeIpCache(
        showToast: (message: String, duration: ToastDuration, actionLabel: String?, onAction: (() -> Unit)?) -> Unit,
    ) {
        if (settingsState.isFlushingFakeIp) return
        if (!clashRunning) {
            showToast(
                appContext.getString(DesignR.string.settings_service_not_running_hint),
                ToastDuration.Short,
                null,
                null,
            )
            return
        }

        settingsState = settingsState.copy(isFlushingFakeIp = true)
        viewModelScope.launch {
            try {
                val flushed = withClash { flushFakeIp() }
                val messageRes = if (flushed) {
                    DesignR.string.settings_flush_fakeip_success
                } else {
                    DesignR.string.settings_flush_fakeip_failed
                }
                showToast(appContext.getString(messageRes), ToastDuration.Short, null, null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val safeError = redactSensitiveText(e.message ?: e.javaClass.simpleName)
                Log.w("Flush FakeIP cache failed: $safeError")
                showToast(
                    appContext.getString(DesignR.string.settings_flush_fakeip_failed),
                    ToastDuration.Long,
                    null,
                    null,
                )
            } finally {
                settingsState = settingsState.copy(isFlushingFakeIp = false)
            }
        }
    }

    /**
     * 清理运行中内核的 DNS 缓存并重置上游连接；服务未运行时直接提示用户先启动服务。
     */
    fun clearDnsCache(
        showToast: (message: String, duration: ToastDuration, actionLabel: String?, onAction: (() -> Unit)?) -> Unit,
    ) {
        if (settingsState.isClearingDnsCache) return
        if (!clashRunning) {
            showToast(
                appContext.getString(DesignR.string.settings_service_not_running_hint),
                ToastDuration.Short,
                null,
                null,
            )
            return
        }

        settingsState = settingsState.copy(isClearingDnsCache = true)
        viewModelScope.launch {
            try {
                withClash { clearDnsCache() }
                showToast(
                    appContext.getString(DesignR.string.settings_clear_dns_cache_success),
                    ToastDuration.Short,
                    null,
                    null,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val safeError = redactSensitiveText(e.message ?: e.javaClass.simpleName)
                Log.w("Clear DNS cache failed: $safeError")
                showToast(
                    appContext.getString(DesignR.string.settings_clear_dns_cache_failed),
                    ToastDuration.Long,
                    null,
                    null,
                )
            } finally {
                settingsState = settingsState.copy(isClearingDnsCache = false)
            }
        }
    }

    fun showAboutDialog(activityContext: Context) {
        if (aboutDialogVisible) {
            return
        }
        aboutDialogVisible = true
        // 直接使用编译期注入的版本信息，避免前台主进程误触 Bridge 加载内核库导致弹窗卡顿
        val version = buildAboutVersionText()
        viewModelScope.launch {
            try {
                activityContext.showLiquidCustomModal(
                    defaultResult = Unit,
                    cancellable = true,
                ) { backdrop, finish ->
                    AboutDialogSurface(
                        versionName = version,
                        onClose = { finish(Unit) },
                        backdrop = backdrop,
                    )
                }
            } finally {
                aboutDialogVisible = false
            }
        }
    }

    fun checkUpdateManual(
        activity: Activity,
        launchUnknownSourcesSettings: suspend (Intent) -> Unit,
        showToast: (message: String, duration: ToastDuration, actionLabel: String?, onAction: (() -> Unit)?) -> Unit,
    ) {
        viewModelScope.launch {
            runUpdateCheck(
                activity = activity,
                isManual = true,
                launchUnknownSourcesSettings = launchUnknownSourcesSettings,
                showToast = showToast,
            )
        }
    }

    private suspend fun runUpdateCheck(
        activity: Activity,
        isManual: Boolean,
        launchUnknownSourcesSettings: suspend (Intent) -> Unit,
        showToast: (message: String, duration: ToastDuration, actionLabel: String?, onAction: (() -> Unit)?) -> Unit,
    ) {
        if (checkingUpdate) {
            if (isManual) {
                showToast(
                    appContext.getString(DesignR.string.check_update_checking),
                    ToastDuration.Short,
                    null,
                    null,
                )
            }
            return
        }

        checkingUpdate = true
        try {
            if (isManual) {
                settingsState = settingsState.copy(
                    isCheckingUpdate = true,
                    updateSummary = appContext.getString(DesignR.string.check_update_checking),
                )
            }

            val result = AppUpdater.checkForUpdate()
            uiStore.lastUpdateCheckTime = System.currentTimeMillis()
            retrySilentUpdateOnClashStart = false

            when (result) {
                is UpdateCheckResult.NewVersion -> {
                    settingsState = settingsState.copy(
                        updateSummary = appContext.getString(
                            DesignR.string.check_update_new_version_subtext,
                            result.info.versionName,
                        )
                    )

                    val shouldPrompt = isManual || uiStore.ignoredUpdateVersionCode != result.info.versionCode
                    if (shouldPrompt) {
                        AppUpdateFlow.promptAndInstallUpdate(
                            activity = activity,
                            uiStore = uiStore,
                            info = result.info,
                            launchSettingsForResult = launchUnknownSourcesSettings,
                        ) { message ->
                            showToast(message, ToastDuration.Long, null, null)
                        }
                    }
                }
                UpdateCheckResult.UpToDate -> {
                    settingsState = settingsState.copy(
                        updateSummary = appContext.getString(DesignR.string.check_update_up_to_date)
                    )
                    if (isManual) {
                        showToast(
                            appContext.getString(DesignR.string.check_update_up_to_date),
                            ToastDuration.Short,
                            null,
                            null,
                        )
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("Check app update failed (manual=$isManual)", e)
            if (isManual) {
                settingsState = settingsState.copy(
                    updateSummary = appContext.getString(DesignR.string.check_update_summary_idle)
                )
                showToast(
                    appContext.getString(DesignR.string.check_update_failed),
                    ToastDuration.Long,
                    null,
                    null,
                )
            } else if (!clashRunning) {
                retrySilentUpdateOnClashStart = true
            }
        } finally {
            checkingUpdate = false
            if (settingsState.isCheckingUpdate) {
                settingsState = settingsState.copy(isCheckingUpdate = false)
            }
        }
    }

    // ==================== 内部数据拉取 ====================

    private suspend fun fetchHome(preferOverrideMode: Boolean = false) {
        val running = clashRunning
        val state = try {
            withClash { queryTunnelState() }
        } catch (_: Exception) {
            TunnelState(TunnelState.Mode.Rule)
        }
        val providersCount = try {
            withClash { queryProviders().size }
        } catch (_: Exception) {
            0
        }
        val resolvedMode = if (preferOverrideMode) {
            queryEffectiveOverrideMode() ?: state.mode
        } else {
            state.mode
        }
        val activeProfile = try {
            withProfile { queryActive() }
        } catch (_: Exception) {
            null
        }

        currentTunnelMode = resolvedMode
        if (!running) {
            _trafficFlow.value = HomeTrafficSnapshot()
        }
        mainState = mainState.copy(
            clashRunning = running,
            mode = normalizeMode(resolvedMode),
            providerCount = providersCount.coerceAtLeast(0),
            activeProfile = activeProfile,
            profileName = activeProfile?.name,
        )
    }

    private suspend fun fetchProfiles() {
        val profiles = try {
            withProfile { queryAll() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("Query profiles failed", e)
            return
        }

        val (models, byUuid, updatable) = withContext(Dispatchers.Default) {
            Triple(
                profiles.map { it.toCardUiModel() },
                profiles.associateBy { it.uuid },
                profiles.any { it.imported && it.type != Profile.Type.File },
            )
        }

        profilesByUuid = byUuid
        profilesState = profilesState.copy(
            profiles = models,
            updatable = updatable,
            allUpdating = if (updatable) profilesState.allUpdating else false,
            currentTimeMillis = System.currentTimeMillis(),
        )
    }

    private suspend fun refreshHomeLogsSummary() {
        try {
            val savedCount = withContext(Dispatchers.IO) {
                appContext.logsDir.listFiles()?.count { LogFile.parseFromFileName(it.name) != null } ?: 0
            }
            mainState = mainState.copy(
                logsSummary = LogsSummary(
                    isRecording = LogcatService.running,
                    savedCount = savedCount,
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("Refresh home logs summary failed", e)
        }
    }

    private suspend fun refreshHomeNodeSummary() {
        val online = clashRunning
        if (currentTunnelMode == TunnelState.Mode.Direct) {
            mainState = mainState.copy(
                nodeSummary = CurrentNodeSummary(
                    isOffline = !online,
                    isDirectMode = true,
                )
            )
            return
        }

        try {
            val allGroupNames = withClash {
                if (online) {
                    queryProxyGroupNames(false)
                } else {
                    queryOfflineProxyGroupNames(false)
                }
            }

            if (allGroupNames.isEmpty()) {
                mainState = mainState.copy(
                    nodeSummary = CurrentNodeSummary(isOffline = !online)
                )
                return
            }

            val groupCache = HashMap<String, ProxyGroup>()
            suspend fun loadGroup(groupName: String): ProxyGroup {
                return groupCache.getOrPut(groupName) {
                    withClash {
                        if (online) {
                            queryProxyGroup(groupName, ProxySort.Default)
                        } else {
                            queryOfflineProxyGroup(groupName, ProxySort.Default)
                        }
                    }
                }
            }

            var resolvedPrimaryGroup: String? = null
            if (currentTunnelMode == TunnelState.Mode.Global && allGroupNames.contains("GLOBAL")) {
                resolvedPrimaryGroup = "GLOBAL"
            } else {
                for (name in allGroupNames) {
                    val group = loadGroup(name)
                    // 首页主分组优先定位首个手动 Selector 分组，避免误选前置的 URLTest/Fallback 自动分组
                    if (group.type == "Selector") {
                        resolvedPrimaryGroup = name
                        break
                    }
                }
            }
            val primaryGroupName = resolvedPrimaryGroup ?: allGroupNames.first()

            val groupNameSet = allGroupNames.toHashSet()
            val visited = HashSet<String>()
            var traceGroupName = primaryGroupName
            var resolvedNodeName: String? = null
            var resolvedProtocol: String? = null
            var resolvedDelay: Int? = null

            for (depth in 0 until 8) {
                if (!visited.add(traceGroupName)) break

                val group = loadGroup(traceGroupName)
                val selectedName = group.now.takeIf { it.isNotBlank() }
                    ?: group.proxies.firstOrNull()?.name
                    ?: break
                val selectedProxy = group.proxies.firstOrNull { it.name == selectedName }

                resolvedNodeName = selectedProxy?.title?.takeIf { it.isNotBlank() } ?: selectedName
                resolvedProtocol = selectedProxy?.type?.takeIf { it.isNotBlank() }
                resolvedDelay = selectedProxy?.delay

                val isNestedGroup = (selectedProxy?.isGroup == true || selectedName in groupNameSet) &&
                    selectedName !in visited
                if (isNestedGroup) {
                    traceGroupName = selectedName
                } else {
                    break
                }
            }

            mainState = mainState.copy(
                nodeSummary = CurrentNodeSummary(
                    nodeName = resolvedNodeName,
                    groupName = primaryGroupName,
                    protocolType = resolvedProtocol,
                    delayMs = resolvedDelay,
                    isOffline = !online,
                    isDirectMode = false,
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("Refresh home node summary failed (online=$online)", e)
        }
    }

    private suspend fun refreshProxyTab(
        forceRebind: Boolean,
        reloadIfUnchanged: Boolean,
    ) {
        val online = clashRunning
        var newOverrideMode: TunnelState.Mode? = null
        var newGroupNames: List<String> = emptyList()

        try {
            newOverrideMode = queryEffectiveOverrideMode()
            newGroupNames = withClash {
                if (online) {
                    queryProxyGroupNames(uiStore.proxyExcludeNotSelectable)
                } else {
                    queryOfflineProxyGroupNames(uiStore.proxyExcludeNotSelectable)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("Refresh proxy groups failed (online=$online)", e)
        }

        proxyNeedsSync = false
        if (proxyState.isOfflineMode != !online) {
            proxyState = proxyState.copy(isOfflineMode = !online)
        }

        val groupsChanged = !proxyInitialized || newGroupNames != proxyGroupNames
        val modeOrOnlineChanged = online != proxyOnlineMode
        val needResetAndReload = forceRebind || groupsChanged || modeOrOnlineChanged

        if (needResetAndReload) {
            proxyGeneration += 1L
            proxyJobs.cancelChildren()
            proxyUrlTestJobs.clear()
            testedProxyGroups.clear()

            proxyOnlineMode = online
            proxyOverrideMode = newOverrideMode
            proxyInitialized = true

            if (groupsChanged) {
                // 仅在策略组名称列表确实变化时才递增 rebindGeneration 重建 Pager，避免无故丢失滚动位置
                proxyUiRebindGeneration += 1L
                proxyGroupNames = newGroupNames
                proxyStates = List(newGroupNames.size) { ProxyState("?") }
                unorderedProxyStates = newGroupNames.indices.associate { idx ->
                    newGroupNames[idx] to proxyStates[idx]
                }
                proxyGroupSnapshots = arrayOfNulls(newGroupNames.size)

                val initialPosition = if (newGroupNames.isEmpty()) {
                    0
                } else {
                    newGroupNames.indexOf(uiStore.proxyLastGroup).coerceAtLeast(0)
                }
                proxyState = proxyState.copy(
                    isOfflineMode = !online,
                    overrideMode = newOverrideMode,
                    groupNames = newGroupNames,
                    initialGroupIndex = initialPosition,
                    pages = newGroupNames.map { name -> ProxyGroupPageUiState(groupName = name) },
                    proxyLine = uiStore.proxyLine.coerceIn(1, 3),
                    proxySort = uiStore.proxySort,
                    excludeNotSelectable = uiStore.proxyExcludeNotSelectable,
                    rebindGeneration = proxyUiRebindGeneration,
                    testedGroups = emptySet(),
                )
            } else {
                val clearedPages = proxyState.pages.map { page ->
                    if (page.urlTesting || page.tested) {
                        page.copy(urlTesting = false, tested = false)
                    } else {
                        page
                    }
                }
                proxyState = proxyState.copy(
                    isOfflineMode = !online,
                    overrideMode = newOverrideMode,
                    pages = clearedPages,
                    proxyLine = uiStore.proxyLine.coerceIn(1, 3),
                    proxySort = uiStore.proxySort,
                    excludeNotSelectable = uiStore.proxyExcludeNotSelectable,
                    testedGroups = emptySet(),
                )
            }
            reloadAllProxyGroups()
            return
        }

        if (proxyOverrideMode != newOverrideMode) {
            proxyOverrideMode = newOverrideMode
            proxyState = proxyState.copy(overrideMode = newOverrideMode)
        }

        if (reloadIfUnchanged) {
            reloadAllProxyGroups()
        }
    }

    private fun reloadAllProxyGroups() {
        val generation = proxyGeneration
        for (index in proxyGroupNames.indices) {
            viewModelScope.launch(proxyJobs) {
                reloadProxyGroup(index = index, expectedGeneration = generation)
            }
        }
    }

    private suspend fun reloadProxyGroup(
        index: Int,
        expectedGeneration: Long,
    ): Boolean {
        if (expectedGeneration != proxyGeneration) return false

        val groupName = proxyGroupNames.getOrNull(index) ?: return false
        val state = proxyStates.getOrNull(index) ?: return false
        val links = unorderedProxyStates
        val online = proxyOnlineMode

        val group = try {
            proxyReloadLock.withPermit {
                if (expectedGeneration != proxyGeneration) return false
                withClash {
                    if (online) {
                        queryProxyGroup(groupName, uiStore.proxySort)
                    } else {
                        queryOfflineProxyGroup(groupName, uiStore.proxySort)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("Reload proxy group failed: $groupName (online=$online)", e)
            return false
        }

        if (expectedGeneration != proxyGeneration) return false

        state.now = group.now
        val isAutoPinnable = isPinnableAutoGroup(group.type)
        // Selector 与 URLTest/Fallback 均允许手动点选，LoadBalance 等其他自动组保持不可选
        val selectable = group.type == "Selector" || isAutoPinnable
        val fixedNodeName = if (isAutoPinnable) {
            group.fixed.takeIf { it.isNotBlank() }
        } else {
            null
        }
        val nodes = withContext(Dispatchers.Default) {
            snapshotProxyNodes(group.proxies, state, links)
        }

        if (expectedGeneration != proxyGeneration) return false
        val currentPages = proxyState.pages
        if (index !in currentPages.indices) return false

        if (index in proxyGroupSnapshots.indices) {
            proxyGroupSnapshots[index] = ProxyGroupRawSnapshot(
                proxies = group.proxies,
                selectable = selectable,
                parent = state,
                links = links,
            )
        }
        val updatedPages = currentPages.toMutableList()
        val groupTested = groupName in testedProxyGroups
        updatedPages[index] = updatedPages[index].copy(
            groupType = group.type,
            selectable = selectable,
            urlTesting = false,
            nodes = nodes,
            tested = groupTested,
            selectedNodeName = group.now.takeIf { it.isNotBlank() },
            fixedNodeName = fixedNodeName,
        )
        proxyState = proxyState.copy(
            pages = updatedPages,
            testedGroups = testedProxyGroups.toSet(),
        )
        return true
    }

    private fun finishProxyUrlTesting(position: Int) {
        val currentPages = proxyState.pages
        if (position !in currentPages.indices) return
        if (!currentPages[position].urlTesting) return
        val updatedPages = currentPages.toMutableList()
        updatedPages[position] = updatedPages[position].copy(urlTesting = false)
        proxyState = proxyState.copy(pages = updatedPages)
    }

    /**
     * 切换单个节点或取消固定后仅局部重建受影响的策略组（可选含当前组 + 引用该组的父策略组），避免重建全部策略组。
     */
    private suspend fun redrawProxyAfterSelection(
        changedGroupIndex: Int,
        changedGroupName: String,
        includeChangedGroup: Boolean = true,
        updateFixedNode: Boolean = false,
        fixedNodeName: String? = null,
    ) {
        val generationAtStart = proxyGeneration
        val snapshotsCopy = proxyGroupSnapshots.copyOf()
        val affectedIndices = ArrayList<Int>(4)
        for (index in snapshotsCopy.indices) {
            val snap = snapshotsCopy[index] ?: continue
            val isChangedGroup = includeChangedGroup && index == changedGroupIndex
            val referencesChangedGroup = snap.proxies.any { it.isGroup && it.name == changedGroupName }
            if (isChangedGroup || referencesChangedGroup) {
                affectedIndices.add(index)
            }
        }
        if (affectedIndices.isEmpty()) return

        val rebuiltByIndex = withContext(Dispatchers.Default) {
            HashMap<Int, List<ProxyNodeUiModel>>(affectedIndices.size).apply {
                for (index in affectedIndices) {
                    val snap = snapshotsCopy[index] ?: continue
                    put(index, snapshotProxyNodes(snap.proxies, snap.parent, snap.links))
                }
            }
        }
        if (generationAtStart != proxyGeneration) return

        val currentPages = proxyState.pages
        if (currentPages.isEmpty()) return

        var changed = false
        val updatedPages = currentPages.toMutableList()
        for ((index, nodes) in rebuiltByIndex) {
            if (index !in updatedPages.indices) continue
            val currentPage = updatedPages[index]
            val selectedNow = proxyStates.getOrNull(index)?.now?.takeIf { it.isNotBlank() && it != "?" }
            val nextFixedNodeName = if (updateFixedNode && index == changedGroupIndex) {
                fixedNodeName
            } else {
                currentPage.fixedNodeName
            }
            if (currentPage.nodes != nodes ||
                currentPage.selectedNodeName != selectedNow ||
                currentPage.fixedNodeName != nextFixedNodeName
            ) {
                updatedPages[index] = currentPage.copy(
                    nodes = nodes,
                    selectedNodeName = selectedNow,
                    fixedNodeName = nextFixedNodeName,
                )
                changed = true
            }
        }
        if (changed) {
            proxyState = proxyState.copy(pages = updatedPages)
        }
    }

    private suspend fun queryEffectiveOverrideMode(): TunnelState.Mode? {
        return withClash {
            queryOverride(Clash.OverrideSlot.Session).mode
                ?: queryOverride(Clash.OverrideSlot.Persist).mode
        }
    }

    private fun normalizeMode(mode: TunnelState.Mode): TunnelState.Mode {
        return when (mode) {
            TunnelState.Mode.Direct,
            TunnelState.Mode.Global,
            TunnelState.Mode.Rule -> mode
            else -> TunnelState.Mode.Rule
        }
    }

    private suspend fun queryAppShortVersionName(): String {
        return withContext(Dispatchers.IO) {
            appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName.orEmpty()
        }
    }

    private fun buildAboutVersionText(): String {
        val appVersion = settingsState.appVersion
            ?.takeIf { it.isNotBlank() }
            ?: BuildConfig.VERSION_NAME
        val coreVersion = BuildConfig.CORE_VERSION
        return if (coreVersion.isNotBlank()) {
            "$appVersion\n$coreVersion"
        } else {
            appVersion
        }
    }

    override fun onCleared() {
        trafficTickerJob?.cancel()
        elapsedTickerJob?.cancel()
        transitionTimeoutJob?.cancel()
        profileUpdateTimeoutJobs.values.forEach { it.cancel() }
        profileUpdateTimeoutJobs.clear()
        proxyUrlTestJobs.clear()
        proxyJobs.cancel()
        super.onCleared()
    }
}
