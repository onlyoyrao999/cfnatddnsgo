package com.example.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.db.IpRepository
import com.example.data.model.CfDnsRuleEntity
import com.example.data.model.CfGlobalConfig
import com.example.data.model.ProxyStatus
import com.example.data.model.ScanConfig
import com.example.data.model.ScanHistoryEntity
import com.example.data.model.ScannedIp
import com.example.data.model.ScannedIpEntity
import com.example.service.CloudflareDnsSyncService
import com.example.service.IpScannerEngine
import com.example.service.ScanProgressState
import com.example.service.SyncResult
import com.example.service.TcpProxyServer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.withLock

import android.content.SharedPreferences

class MainViewModel(
    private val repository: IpRepository,
    private val prefs: SharedPreferences,
    private val context: Context
) : ViewModel() {

    private val scannerEngine = IpScannerEngine(context)
    private val proxyServer = TcpProxyServer()
    private val dnsSyncService = CloudflareDnsSyncService()

    val scanProgress: StateFlow<ScanProgressState> = scannerEngine.progressState
    val proxyStatus: StateFlow<ProxyStatus> = proxyServer.proxyStatus

    val savedIps: StateFlow<List<ScannedIpEntity>> = repository.savedIps.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = emptyList()
    )

    val favoriteIps: StateFlow<List<ScannedIpEntity>> = repository.favoriteIps.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = emptyList()
    )

    val scanHistory: StateFlow<List<ScanHistoryEntity>> = repository.scanHistory.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = emptyList()
    )

    val dnsRules: StateFlow<List<CfDnsRuleEntity>> = repository.dnsRules.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = emptyList()
    )

    
    init {
        viewModelScope.launch {
            repository.savedIps.collect { savedEntities ->
                if (!scannerEngine.progressState.value.isScanning && scannerEngine.progressState.value.results.isEmpty() && savedEntities.isNotEmpty()) {
                    val lastScanIpsString = prefs.getString("last_scan_ips", "") ?: ""
                    val lastScanIpsSet = lastScanIpsString.split(",").filter { it.isNotBlank() }.toSet()
                    
                    if (lastScanIpsSet.isNotEmpty()) {
                        val sessionEntities = savedEntities.filter { lastScanIpsSet.contains(it.ip) }
                        val initialIps = sessionEntities.map { entity ->
                            ScannedIp(
                                ip = entity.ip,
                                dataCenter = entity.dataCenter,
                                region = entity.region,
                                city = entity.city,
                                latencyMs = entity.latencyMs,
                                testedAt = entity.testedAt,
                                ipVersion = entity.ipVersion,
                                speedMbps = entity.speedMbps
                            )
                        }
                        // Only load them if they match the ones we actually saved in the last scan
                        if (initialIps.isNotEmpty()) {
                            scannerEngine.setInitialResults(initialIps)
                        }
                    }
                }
            }
        }
    }

    private fun loadScanConfig(): ScanConfig {
        val coloLimitsStr = prefs.getString("sc_coloLimits", "") ?: ""
        val coloLimits = coloLimitsStr.split(",").mapNotNull {
            val parts = it.split(":")
            if (parts.size == 2) {
                parts[0] to (parts[1].toIntOrNull() ?: 10)
            } else null
        }.toMap()
        
        return ScanConfig(
            ipType = prefs.getString("sc_ipType", "4") ?: "4",
            port = prefs.getInt("sc_port", 443),
            maxThreads = prefs.getInt("sc_maxThreads", 100),
            delayMs = prefs.getInt("sc_delayMs", 350),
            coloFilter = prefs.getString("sc_coloFilter", "") ?: "",
            domain = prefs.getString("sc_domain", "cloudflaremirrors.com/debian") ?: "cloudflaremirrors.com/debian",
            expectedCode = prefs.getInt("sc_expectedCode", 200),
            random = prefs.getBoolean("sc_random", true),
            ipCount = prefs.getInt("sc_ipCount", 2000),
            useTls = prefs.getBoolean("sc_useTls", true),
            maxPerColo = prefs.getInt("sc_maxPerColo", 10),
            coloLimits = coloLimits
        )
    }

    private fun saveScanConfig(config: ScanConfig) {
        val coloLimitsStr = config.coloLimits.entries.joinToString(",") { "${it.key}:${it.value}" }
        prefs.edit().apply {
            putString("sc_ipType", config.ipType)
            putInt("sc_port", config.port)
            putInt("sc_maxThreads", config.maxThreads)
            putInt("sc_delayMs", config.delayMs)
            putString("sc_coloFilter", config.coloFilter)
            putString("sc_domain", config.domain)
            putInt("sc_expectedCode", config.expectedCode)
            putBoolean("sc_random", config.random)
            putInt("sc_ipCount", config.ipCount)
            putBoolean("sc_useTls", config.useTls)
            putInt("sc_maxPerColo", config.maxPerColo)
            putString("sc_coloLimits", coloLimitsStr)
        }.apply()
    }

    private val _scanConfig = MutableStateFlow(loadScanConfig())
    val scanConfig: StateFlow<ScanConfig> = _scanConfig.asStateFlow()

    private val _isAutoSyncEnabled = MutableStateFlow(prefs.getBoolean("sc_autoSync", true))
    val isAutoSyncEnabled: StateFlow<Boolean> = _isAutoSyncEnabled.asStateFlow()

    // Global Cloudflare account config (Zone ID / email / API key), shared by all rules.
    private fun loadCfGlobalConfig(): CfGlobalConfig = CfGlobalConfig(
        zoneId = prefs.getString("cf_global_zone_id", "") ?: "",
        email = prefs.getString("cf_global_email", "") ?: "",
        apiKey = prefs.getString("cf_global_api_key", "") ?: ""
    )

    private val _cfGlobalConfig = MutableStateFlow(loadCfGlobalConfig())
    val cfGlobalConfig: StateFlow<CfGlobalConfig> = _cfGlobalConfig.asStateFlow()

    fun saveCfGlobalConfig(config: CfGlobalConfig) {
        _cfGlobalConfig.value = config
        prefs.edit().apply {
            putString("cf_global_zone_id", config.zoneId.trim())
            putString("cf_global_email", config.email.trim())
            putString("cf_global_api_key", config.apiKey.trim())
        }.apply()
    }

    init {
        // One-time migration: if the global config is still empty, seed it from
        // the first existing rule that carries credentials, so users upgrading
        // from per-rule credentials do not have to type them again.
        viewModelScope.launch {
            if (!_cfGlobalConfig.value.isConfigured) {
                val rules = repository.dnsRules.first()
                val seed = rules.firstOrNull { it.cfApiKey.isNotBlank() }
                if (seed != null) {
                    saveCfGlobalConfig(
                        CfGlobalConfig(
                            zoneId = seed.cfZoneId,
                            email = seed.cfEmail,
                            apiKey = seed.cfApiKey
                        )
                    )
                }
            }
        }
    }

    /** Effective rule for syncing: global credentials win, per-rule values are the fallback. */
    private fun withGlobalCredentials(rule: CfDnsRuleEntity): CfDnsRuleEntity {
        val global = _cfGlobalConfig.value
        if (!global.isConfigured) return rule
        return rule.copy(
            cfZoneId = global.zoneId.ifBlank { rule.cfZoneId },
            cfEmail = global.email.ifBlank { rule.cfEmail },
            cfApiKey = global.apiKey.ifBlank { rule.cfApiKey }
        )
    }

    private val syncChannel = kotlinx.coroutines.channels.Channel<List<ScannedIp>>(kotlinx.coroutines.channels.Channel.CONFLATED)

    init {
        viewModelScope.launch {
            for (scannedIps in syncChannel) {
                if (_isAutoSyncEnabled.value) {
                    autoSyncEnabledDnsRulesRealTime(scannedIps)
                }
            }
        }
    }

    // 流水线测速计数（本轮）：已测 / 还剩待测 / 达标数，本地储存页右上角显示；
    // 待测队列测空后清零，下一批重新数（无限模式数字不会无限涨）
    data class SpeedProgress(val done: Int = 0, val pending: Int = 0, val qualified: Int = 0, val infinite: Boolean = false)
    private val _speedProgress = MutableStateFlow(SpeedProgress())
    val speedProgress: StateFlow<SpeedProgress> = _speedProgress.asStateFlow()

    private val _speedThreshold = MutableStateFlow(prefs.getFloat("speed_threshold_mbps", 10f))
    val speedThreshold: StateFlow<Float> = _speedThreshold.asStateFlow()

    fun setSpeedThreshold(mbps: Float) {
        _speedThreshold.value = mbps
        prefs.edit().putFloat("speed_threshold_mbps", mbps).apply()
    }

    fun setAutoSyncEnabled(enabled: Boolean) {
        _isAutoSyncEnabled.value = enabled
        prefs.edit().putBoolean("sc_autoSync", enabled).apply()
    }

    fun updateScanConfig(config: ScanConfig) {
        _scanConfig.value = config
        saveScanConfig(config)
    }

    fun startScan() {
        viewModelScope.launch {
            val config = _scanConfig.value
            ruleLastSyncedIps.clear()
            
            // 锁定地区之外的已存 IP，每次扫描先删掉，只保留锁定地区的
            val lockedColos = config.coloFilter.split(",")
                .map { it.trim().uppercase() }
                .filter { it.isNotEmpty() && it != "ALL" }
                .toSet()
            if (lockedColos.isNotEmpty()) {
                val outOfRegion = repository.savedIps.first()
                    .filter { it.dataCenter.uppercase() !in lockedColos }
                    .map { it.ip }
                if (outOfRegion.isNotEmpty()) {
                    repository.deleteIps(outOfRegion)
                }
            }

            // 仓库里速度已低于门槛的，扫描一开始就清掉，不等复测排队
            val thresholdNow = _speedThreshold.value.toDouble()
            val belowThreshold = repository.savedIps.first()
                .filter { it.speedMbps > 0 && it.speedMbps < thresholdNow }
                .map { it.ip }
            if (belowThreshold.isNotEmpty()) {
                repository.deleteIps(belowThreshold)
            }

            // Get historical IPs to test first
            val historicalEntities = repository.savedIps.first() 
            val historicalIps = historicalEntities.map { it.ip }

            // 流水线：边扫边测速，达标即入库，同步攒批上传
            // （每攒够 5 个新达标、或距上次同步满 15 秒，同步一次）
            val infiniteMode = config.ipCount >= 10000
            _speedProgress.value = SpeedProgress(infinite = infiniteMode)
            val threshold = _speedThreshold.value.toDouble()
            val favoriteMapEarly = savedIps.value.associate { it.ip to it.isFavorite }
            val seenForSpeed = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
            val qualifiedList = java.util.concurrent.ConcurrentLinkedQueue<ScannedIp>()
            // 测速队列：最新扫到的先测（栈式取最新），3 个工人并行
            val speedQueue = java.util.concurrent.ConcurrentLinkedDeque<ScannedIp>()
            val speedJobs = java.util.concurrent.ConcurrentLinkedQueue<kotlinx.coroutines.Job>()
            val qualifiedSinceSync = java.util.concurrent.atomic.AtomicInteger(0)
            val lastSyncMs = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
            fun maybeBatchSync() {
                val now = System.currentTimeMillis()
                if (qualifiedSinceSync.get() >= 5 || now - lastSyncMs.get() >= 15_000) {
                    qualifiedSinceSync.set(0)
                    lastSyncMs.set(now)
                    val snapshot = qualifiedList.sortedWith(
                        compareByDescending<ScannedIp> { it.speedMbps }.thenBy { it.latencyMs }
                    )
                    if (snapshot.isNotEmpty()) syncChannel.trySend(snapshot)
                }
            }
            suspend fun processSpeedCandidate(candidate: ScannedIp) {
                val speed = scannerEngine.speedTestOne(candidate.ip, config.port)
                val sp = _speedProgress.value
                val newPending = (sp.pending - 1).coerceAtLeast(0)
                val newDone = sp.done + 1
                val newQualified = sp.qualified + if (speed >= threshold) 1 else 0
                _speedProgress.value = when {
                    // 无限模式：以 100 个为一轮，测满 100 清零重数
                    sp.infinite && newDone >= 100 ->
                        SpeedProgress(pending = newPending, infinite = true)
                    newPending == 0 && !sp.infinite ->
                        // 队列测空，本轮结束，清零等下一批
                        SpeedProgress()
                    else -> sp.copy(done = newDone, pending = newPending, qualified = newQualified)
                }
                if (speed < threshold && candidate.ip in historicalIps.toSet()) {
                    // 本地已保存的 IP 复测不合格，清出仓库
                    repository.deleteIp(candidate.ip)
                }
                if (speed >= threshold) {
                    val withSpeed = candidate.copy(speedMbps = speed)
                    qualifiedList.add(withSpeed)
                    repository.saveIp(
                        ScannedIpEntity(
                            ip = withSpeed.ip,
                            dataCenter = withSpeed.dataCenter,
                            region = withSpeed.region,
                            city = withSpeed.city,
                            latencyMs = withSpeed.latencyMs,
                            testedAt = withSpeed.testedAt,
                            ipVersion = withSpeed.ipVersion,
                            isFavorite = favoriteMapEarly[withSpeed.ip] ?: false,
                            port = config.port,
                            speedMbps = withSpeed.speedMbps
                        )
                    )
                    qualifiedSinceSync.incrementAndGet()
                    maybeBatchSync()
                }
            }
            // 3 个测速工人：永远先取队列里最新扫到的那个
            repeat(3) {
                val worker = viewModelScope.launch {
                    while (true) {
                        val candidate = speedQueue.pollFirst()
                        if (candidate == null) {
                            kotlinx.coroutines.delay(200)
                        } else {
                            processSpeedCandidate(candidate)
                        }
                    }
                }
                speedJobs.add(worker)
            }
            fun enqueueSpeedTest(candidate: ScannedIp) {
                if (!seenForSpeed.add(candidate.ip)) return
                speedQueue.addFirst(candidate)
                // 无限模式待测队列封顶 30：扫得比测得快时挤掉最旧的待测，
                // 数字不会无限涨；指定模式不封顶，总数本来就不固定
                var dropped = 0
                while (infiniteMode && speedQueue.size > 30) {
                    val old = speedQueue.pollLast() ?: break
                    seenForSpeed.remove(old.ip)
                    dropped++
                }
                val sp = _speedProgress.value
                _speedProgress.value = sp.copy(pending = (sp.pending + 1 - dropped).coerceAtLeast(0))
            }
            // 第一遍先扫本地已保存的：能通的立刻同步出去（按已存速度排），
            // 不通的由 onHistoricalResult 清掉；之后新扫到的走测速流水线，
            // 测速合格的再存回本地仓库并攒批同步。
            val historicalSet = historicalIps.toSet()
            val storedSpeed = historicalEntities.associate { it.ip to it.speedMbps }
            val reachableHistorical = java.util.concurrent.ConcurrentHashMap<String, ScannedIp>()
            scannerEngine.startScan(
                config,
                historicalIps,
                onIpFound = { currentResults ->
                    var historicalChanged = false
                    currentResults.forEach { ip ->
                        if (ip.ip in historicalSet) {
                            if (reachableHistorical.put(ip.ip, ip.copy(speedMbps = storedSpeed[ip.ip] ?: 0.0)) == null) {
                                historicalChanged = true
                            }
                        }
                        // 历史和新扫到的都进测速流水线，合格才留在/存回本地
                        enqueueSpeedTest(ip)
                    }
                    if (historicalChanged && reachableHistorical.isNotEmpty()) {
                        val snapshot = reachableHistorical.values.sortedWith(
                            compareByDescending<ScannedIp> { it.speedMbps }.thenBy { it.latencyMs }
                        )
                        syncChannel.trySend(snapshot)
                    }
                },
                onHistoricalResult = { tested, alive ->
                    // Dead historical IPs are removed from the local store so the
                    // next scan does not waste time re-testing them. Guard: if not
                    // a single historical IP passed, assume a network outage and
                    // keep the whole store untouched.
                    if (alive.isNotEmpty()) {
                        val dead = tested.filter { !alive.contains(it) }
                        if (dead.isNotEmpty()) {
                            repository.deleteIps(dead)
                        }
                    }
                }
            )

            // 扫描结束：最终名单里还没测过的补进流水线；
            // 不等测速全部跑完，剩下的在后台继续测、继续入库、继续攒批同步
            scannerEngine.progressState.value.results.forEach { enqueueSpeedTest(it) }
            val qualified = qualifiedList.distinctBy { it.ip }.sortedWith(
                compareByDescending<ScannedIp> { it.speedMbps }.thenBy { it.latencyMs }
            )

            // Save history when scan completes
            val state = scannerEngine.progressState.value
            if (qualified.isNotEmpty()) {
                val best = qualified.first()
                repository.addHistory(
                    ScanHistoryEntity(
                        ipType = config.ipType,
                        totalScanned = state.scannedCount,
                        validFound = qualified.size,
                        bestIp = best.ip,
                        bestLatencyMs = best.latencyMs,
                        bestColo = best.dataCenter
                    )
                )

                val currentSaved = savedIps.value
                val favoriteMap = currentSaved.associate { it.ip to it.isFavorite }

                // Save top scanned IPs into database automatically
                val entities = qualified.map { ip ->
                    ScannedIpEntity(
                        ip = ip.ip,
                        dataCenter = ip.dataCenter,
                        region = ip.region,
                        city = ip.city,
                        latencyMs = ip.latencyMs,
                        testedAt = ip.testedAt,
                        ipVersion = ip.ipVersion,
                        isFavorite = favoriteMap[ip.ip] ?: false,
                        port = config.port,
                        speedMbps = ip.speedMbps
                    )
                }
                repository.saveIps(entities)
                
                // Store exactly which IPs were in this scan, to perfectly restore them on next boot
                val ipString = qualified.joinToString(",") { it.ip }
                prefs.edit().putString("last_scan_ips", ipString).apply()

                // Auto-sync enabled Cloudflare DNS rules (final check)
                if (_isAutoSyncEnabled.value) {
                    autoSyncEnabledDnsRules(qualified)
                }
            }
        }
    }

    fun stopScan() {
        scannerEngine.stopScan()
    }

    // DNS Rule Actions
    fun saveDnsRule(rule: CfDnsRuleEntity) {
        viewModelScope.launch {
            repository.saveDnsRule(rule)
        }
    }

    fun updateDnsRule(rule: CfDnsRuleEntity) {
        viewModelScope.launch {
            repository.updateDnsRule(rule)
        }
    }

    fun deleteDnsRule(id: Long) {
        viewModelScope.launch {
            repository.deleteDnsRule(id)
        }
    }

    fun triggerSyncRule(rule: CfDnsRuleEntity) {
        viewModelScope.launch {
            repository.updateDnsRuleSyncResult(rule.id, "同步中...", "", System.currentTimeMillis())

            val currentResults = scanProgress.value.results
            val targetIps = findBestMatchingIps(rule, currentResults, rule.maxIpCount)

            if (targetIps.isEmpty()) {
                repository.updateDnsRuleSyncResult(
                    rule.id,
                    "错误: 未找到匹配过滤器 '${rule.coloFilter.ifBlank { "ALL" }}' 的 IP",
                    "",
                    System.currentTimeMillis()
                )
                return@launch
            }

            val ipSummaryStr = targetIps.joinToString(", ")
            when (val result = dnsSyncService.syncDnsRecords(withGlobalCredentials(rule), targetIps)) {
                is SyncResult.Success -> {
                    repository.updateDnsRuleSyncResult(
                        rule.id,
                        result.message,
                        ipSummaryStr,
                        System.currentTimeMillis()
                    )
                }
                is SyncResult.Error -> {
                    repository.updateDnsRuleSyncResult(
                        rule.id,
                        result.message,
                        ipSummaryStr,
                        System.currentTimeMillis()
                    )
                }
            }
        }
    }

    fun triggerSyncAllRules() {
        viewModelScope.launch {
            val rules = repository.getEnabledDnsRules()
            for (rule in rules) {
                triggerSyncRule(rule)
            }
        }
    }

    private val syncMutex = kotlinx.coroutines.sync.Mutex()
    private val ruleLastSyncedIps = mutableMapOf<Long, List<String>>()

    private suspend fun autoSyncEnabledDnsRulesRealTime(scannedIps: List<ScannedIp>) {
        syncMutex.withLock {
            val enabledRules = repository.getEnabledDnsRules()
            for (rule in enabledRules) {
                val targetIps = findBestMatchingIps(rule, scannedIps, rule.maxIpCount)
                if (targetIps.isNotEmpty()) {
                    val lastSynced = ruleLastSyncedIps[rule.id]
                    if (targetIps != lastSynced) {
                        val ipSummaryStr = targetIps.joinToString(", ")
                        when (val result = dnsSyncService.syncDnsRecords(withGlobalCredentials(rule), targetIps)) {
                            is SyncResult.Success -> {
                                repository.updateDnsRuleSyncResult(rule.id, result.message, ipSummaryStr, System.currentTimeMillis())
                                ruleLastSyncedIps[rule.id] = targetIps
                            }
                            is SyncResult.Error -> {
                                repository.updateDnsRuleSyncResult(rule.id, result.message, ipSummaryStr, System.currentTimeMillis())
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun autoSyncEnabledDnsRules(scannedIps: List<ScannedIp>) {
        val enabledRules = repository.getEnabledDnsRules()
        for (rule in enabledRules) {
            val targetIps = findBestMatchingIps(rule, scannedIps, rule.maxIpCount)
            if (targetIps.isNotEmpty()) {
                val ipSummaryStr = targetIps.joinToString(", ")
                when (val result = dnsSyncService.syncDnsRecords(withGlobalCredentials(rule), targetIps)) {
                    is SyncResult.Success -> {
                        repository.updateDnsRuleSyncResult(
                            rule.id,
                            result.message,
                            ipSummaryStr,
                            System.currentTimeMillis()
                        )
                    }
                    is SyncResult.Error -> {
                        repository.updateDnsRuleSyncResult(
                            rule.id,
                            result.message,
                            ipSummaryStr,
                            System.currentTimeMillis()
                        )
                    }
                }
            } else {
                repository.updateDnsRuleSyncResult(
                    rule.id,
                    "错误: 自动同步时未找到匹配过滤器 '${rule.coloFilter.ifBlank { "ALL" }}' 的 IP",
                    "",
                    System.currentTimeMillis()
                )
            }
        }
    }

    private fun findBestMatchingIps(rule: CfDnsRuleEntity, currentScanResults: List<ScannedIp>, limit: Int): List<String> {
        val filter = rule.coloFilter.trim()
        val resultList = mutableListOf<String>()
        val maxLimit = limit.coerceAtLeast(1)

        // 1. Try matching in current scan results FIRST
        if (currentScanResults.isNotEmpty()) {
            val scanMatches = if (filter.isBlank() || filter.equals("ALL", ignoreCase = true)) {
                currentScanResults
            } else {
                currentScanResults.filter { ip ->
                    ip.dataCenter.contains(filter, ignoreCase = true) ||
                            ip.city.contains(filter, ignoreCase = true) ||
                            ip.region.contains(filter, ignoreCase = true)
                }
            }
            for (match in scanMatches) {
                if (!resultList.contains(match.ip)) {
                    resultList.add(match.ip)
                    if (resultList.size >= maxLimit) break
                }
            }
            // If we have current scan results, we strictly use them.
            // We do NOT fallback to old saved IPs if the current scan didn't find enough.
            return resultList
        }

        // 2. Fallback to saved IPs in Room DB ONLY if no scan has been performed yet
        val saved = savedIps.value
        if (saved.isNotEmpty()) {
            val savedMatches = if (filter.isBlank() || filter.equals("ALL", ignoreCase = true)) {
                saved
            } else {
                saved.filter { ip ->
                    ip.dataCenter.contains(filter, ignoreCase = true) ||
                            ip.city.contains(filter, ignoreCase = true) ||
                            ip.region.contains(filter, ignoreCase = true)
                }
            }
            for (match in savedMatches) {
                if (!resultList.contains(match.ip)) {
                    resultList.add(match.ip)
                    if (resultList.size >= maxLimit) return resultList
                }
            }
        }

        return resultList
    }

    fun toggleProxy(localPort: Int = 1234) {
        val current = proxyStatus.value
        if (current.isRunning) {
            proxyServer.stopServer()
        } else {
            val config = _scanConfig.value
            val currentResults = scanProgress.value.results
            val targetPool = if (currentResults.isNotEmpty()) {
                currentResults
            } else {
                // Use saved IPs from Room DB
                savedIps.value.map { entity ->
                    ScannedIp(
                        ip = entity.ip,
                        dataCenter = entity.dataCenter,
                        region = entity.region,
                        city = entity.city,
                        latencyMs = entity.latencyMs,
                        ipVersion = entity.ipVersion,
                        isFavorite = entity.isFavorite
                    )
                }
            }

            if (targetPool.isEmpty()) {
                return
            }

            proxyServer.startServer(
                scope = viewModelScope,
                localPort = localPort,
                targetPort = config.port,
                initialIps = targetPool,
                maxDelayMs = config.delayMs,
                domain = config.domain,
                useTls = config.useTls
            )
        }
    }

    fun switchProxyTarget(ip: ScannedIp) {
        proxyServer.switchTargetIpManually(ip)
    }

    fun toggleFavorite(ip: String, isFavorite: Boolean) {
        viewModelScope.launch {
            repository.toggleFavorite(ip, isFavorite)
        }
    }

    fun saveSingleIp(ip: ScannedIp) {
        viewModelScope.launch {
            val entity = ScannedIpEntity(
                ip = ip.ip,
                dataCenter = ip.dataCenter,
                region = ip.region,
                city = ip.city,
                latencyMs = ip.latencyMs,
                testedAt = System.currentTimeMillis(),
                ipVersion = ip.ipVersion,
                isFavorite = true,
                speedMbps = ip.speedMbps
            )
            repository.saveIp(entity)
        }
    }

    fun deleteSavedIp(ip: String) {
        viewModelScope.launch {
            repository.deleteIp(ip)
        }
    }

    fun clearSavedIps() {
        viewModelScope.launch {
            repository.clearSavedIps()
        }
    }

    fun copyIpsToClipboard(context: Context, ips: List<String>, label: String = "Cloudflare IPs") {
        if (ips.isEmpty()) return
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = ips.joinToString("\n")
        val clip = ClipData.newPlainText(label, text)
        clipboard.setPrimaryClip(clip)
        Toast.makeText(context, "已复制 ${ips.size} 个 IP 到剪贴板！", Toast.LENGTH_SHORT).show()
    }

    override fun onCleared() {
        super.onCleared()
        proxyServer.stopServer()
    }
}

class MainViewModelFactory(
    private val repository: IpRepository,
    private val prefs: SharedPreferences,
    private val context: Context
) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(MainViewModel::class.java)) {
            @Suppress("UNCHECKED_CAST")
            return MainViewModel(repository, prefs, context) as T
        }
        throw IllegalArgumentException("Unknown ViewModel class")
    }
}
