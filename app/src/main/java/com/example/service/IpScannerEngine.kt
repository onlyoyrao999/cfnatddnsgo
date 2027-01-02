package com.example.service

import android.content.Context
import com.example.data.model.ScanConfig
import com.example.data.model.ScannedIp
import com.example.data.network.CloudflareCidrs
import com.example.data.network.CloudflareLocations
import com.example.data.network.IpGenerator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.security.cert.X509Certificate
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

data class ScanProgressState(
    val isScanning: Boolean = false,
    val scannedCount: Int = 0,
    val totalCount: Int = 0,
    val validCount: Int = 0,
    val progressPercentage: Float = 0f,
    val results: List<ScannedIp> = emptyList(),
    val statusMessage: String = "就绪",
    val isSpeedTesting: Boolean = false,
    val speedTestDone: Int = 0,
    val speedTestTotal: Int = 0
)

class IpScannerEngine(private val context: Context) {

    private val _progressState = MutableStateFlow(ScanProgressState())
    val progressState: StateFlow<ScanProgressState> = _progressState.asStateFlow()

    private val httpTraceClient = OkHttpClient.Builder()
        .connectTimeout(1, TimeUnit.SECONDS)
        .readTimeout(1, TimeUnit.SECONDS)
        .followRedirects(false)
        .build()

    @Volatile
    private var isCancelled = false

    
    fun setInitialResults(initialResults: List<ScannedIp>) {
        if (!_progressState.value.isScanning && _progressState.value.results.isEmpty()) {
            _progressState.value = _progressState.value.copy(
                results = initialResults,
                statusMessage = "就绪"
            )
        }
    }

    fun stopScan() {
        isCancelled = true
        _progressState.value = _progressState.value.copy(
            isScanning = false,
            statusMessage = "扫描已停止"
        )
    }

    suspend fun startScan(
        config: ScanConfig,
        historicalIps: List<String> = emptyList(),
        onIpFound: suspend (List<ScannedIp>) -> Unit = {},
        onHistoricalResult: suspend (tested: List<String>, alive: Set<String>) -> Unit = { _, _ -> }
    ) = withContext(Dispatchers.IO) {
        isCancelled = false
        _progressState.value = _progressState.value.copy(
            isScanning = true,
            statusMessage = "正在加载 Cloudflare 数据中心和子网...",
            results = emptyList(),
            scannedCount = 0,
            validCount = 0,
            progressPercentage = 0f
        )

        val locationsMap = CloudflareLocations.loadLocations()

        val isIpv6 = config.ipType == "6"
        val cidrs = CloudflareCidrs.fetchLocalIps(context, isIpv6)

        _progressState.value = _progressState.value.copy(
            statusMessage = "正在生成目标 IP 地址..."
        )

        val filters = if (config.coloFilter.isNotBlank()) {
            config.coloFilter.split(",").map { it.trim().uppercase() }.filter { it.isNotEmpty() }
        } else emptyList()
        val isAllRegions = filters.isEmpty() || filters.contains("ALL")
        val maxPerColoGlobal = config.maxPerColo
        val coloLimits = config.coloLimits
        

        val goalMet = java.util.concurrent.atomic.AtomicBoolean(false)
        val scannedCounter = AtomicInteger(0)
        val validCounter = AtomicInteger(0)
        val existingResults = emptyList<ScannedIp>()
        val resultsQueue = ConcurrentLinkedQueue<ScannedIp>(existingResults)
        
        var batchCount = 0
        var hasTestedHistorical = false

        while (!isCancelled && !goalMet.get()) {
            var batchIsHistorical = false
            var historicalTested: List<String> = emptyList()
            val historicalAlive = ConcurrentHashMap.newKeySet<String>()
            val historicalActuallyTested = ConcurrentHashMap.newKeySet<String>()
            val candidateIps = if (!hasTestedHistorical && historicalIps.isNotEmpty()) {
                hasTestedHistorical = true
                val filteredHistorical = historicalIps.filter {
                    (isIpv6 && it.contains(":")) || (!isIpv6 && it.contains("."))
                }
                if (filteredHistorical.isNotEmpty()) {
                    batchIsHistorical = true
                    historicalTested = filteredHistorical
                    filteredHistorical
                } else {
                    if (isIpv6) IpGenerator.getRandomIPv6s(cidrs, count = config.ipCount)
                    else IpGenerator.getRandomIPv4s(cidrs, count = config.ipCount)
                }
            } else {
                if (isIpv6) {
                    IpGenerator.getRandomIPv6s(cidrs, count = config.ipCount)
                } else {
                    IpGenerator.getRandomIPv4s(cidrs, count = config.ipCount)
                }
            }

            if (candidateIps.isEmpty()) {
                if (batchCount == 0) {
                    _progressState.value = ScanProgressState(
                        isScanning = false,
                        statusMessage = "未生成 IP 地址。"
                    )
                }
                break
            }

            batchCount++
            val total = candidateIps.size
            scannedCounter.set(0)

            _progressState.value = _progressState.value.copy(
                isScanning = true,
                scannedCount = 0,
                totalCount = total,
                validCount = resultsQueue.size,
                progressPercentage = 0f,
                results = existingResults,
                statusMessage = if (isAllRegions) "正在使用 ${config.maxThreads} 个线程扫描 $total 个 IP..." else "正在扫描(第 $batchCount 批)..."
            )

            val semaphore = Semaphore(config.maxThreads.coerceIn(5, 200))

            coroutineScope {
                candidateIps.forEach { ipAddr ->
                    if (isCancelled || goalMet.get()) return@forEach

                    launch {
                        semaphore.withPermit {
                            if (isCancelled || goalMet.get()) return@withPermit

                            if (batchIsHistorical) {
                                historicalActuallyTested.add(ipAddr)
                            }
                            val scannedIp = testIpAddress(
                                ip = ipAddr,
                                port = config.port,
                                timeoutMs = config.delayMs,
                                domain = config.domain,
                                expectedCode = config.expectedCode,
                                ipVersion = config.ipType
                            )

                            val currentScanned = scannedCounter.incrementAndGet()

                            if (scannedIp != null && scannedIp.isValid && !scannedIp.dataCenter.equals("CF", ignoreCase = true)) {
                                var matchesFilter = true
                                if (!isAllRegions && filters.isNotEmpty()) {
                                    matchesFilter = filters.any { filter ->
                                        scannedIp.dataCenter.equals(filter, ignoreCase = true)
                                    }
                                }
                                // 历史 IP 只有地区在锁定筛选内才算活着保留；
                                // 不在锁定地区的，本轮扫描后从本地仓库删掉。
                                if (batchIsHistorical && matchesFilter) {
                                    historicalAlive.add(scannedIp.ip)
                                }

                                if (matchesFilter) {
                                    val colo = scannedIp.dataCenter
                                    val limit = coloLimits[colo.uppercase()] ?: maxPerColoGlobal
                                    
                                    var isAddedOrUpdated = false
                                    synchronized(resultsQueue) {
                                        val currentRegionIps = resultsQueue.filter { it.dataCenter.equals(colo, true) }
                                        if (currentRegionIps.size < limit) {
                                            resultsQueue.add(scannedIp)
                                            isAddedOrUpdated = true
                                        } else {
                                            val slowest = currentRegionIps.maxByOrNull { it.latencyMs }
                                            if (slowest != null && scannedIp.latencyMs < slowest.latencyMs) {
                                                resultsQueue.remove(slowest)
                                                resultsQueue.add(scannedIp)
                                                isAddedOrUpdated = true
                                            }
                                        }
                                    }

                                    if (isAddedOrUpdated) {
                                        validCounter.set(resultsQueue.size)
                                        
                                        // Real-time callback for DNS sync
                                        val currentList = resultsQueue.toList()
                                        CoroutineScope(Dispatchers.Default).launch {
                                            onIpFound(currentList)
                                        }

                                        if (!isAllRegions && filters.isNotEmpty()) {
                                            val allMet = filters.all { f ->
                                                val targetLimit = coloLimits[f.uppercase()] ?: maxPerColoGlobal
                                                val count = resultsQueue.count { it.dataCenter.equals(f, true) }
                                                count >= targetLimit
                                            }
                                            if (allMet && config.ipCount < 10000) {
                                                goalMet.set(true)
                                            }
                                        }
                                    }
                                }
                            }

                            // Periodically update UI
                            if (currentScanned % 5 == 0 || currentScanned == total) {
                                val uniqueSorted = resultsQueue.distinctBy { it.ip }.sortedBy { it.latencyMs }
                                val validList = uniqueSorted.groupBy { it.dataCenter.uppercase() }
                                    .flatMap { it.value.take(coloLimits[it.key] ?: maxPerColoGlobal) }
                                    .sortedBy { it.latencyMs }
                                val pct = currentScanned.toFloat() / total.toFloat()

                                _progressState.value = ScanProgressState(
                                    isScanning = !isCancelled && currentScanned < total,
                                    scannedCount = currentScanned,
                                    totalCount = total,
                                    validCount = validList.size,
                                    progressPercentage = pct,
                                    results = validList.take(config.ipCount * 2),
                                    statusMessage = if (currentScanned < total) if (isAllRegions) "已扫描 $currentScanned / $total (${validList.size} 个有效)" else "第 $batchCount 批: 已扫描 $currentScanned / $total (${validList.size} 个有效)" else "完成批次扫描"
                                )
                            }
                        }
                    }
                }
            }

            // Report the historical batch outcome so dead IPs can be pruned from
            // the local store. Skipped when the scan was cancelled mid-batch,
            // because untested IPs must not be treated as dead.
            if (batchIsHistorical && !isCancelled) {
                onHistoricalResult(historicalActuallyTested.toList(), historicalAlive.toSet())
            }

            // Only scan once if ALL is selected, unless ipCount is 10000 (Unlimited)
            if (isAllRegions && config.ipCount < 10000) {
                if (hasTestedHistorical && batchCount == 1) {
                    continue
                }
                break
            }
        }

        val finalUniqueSorted = resultsQueue.distinctBy { it.ip }.sortedBy { it.latencyMs }
        val finalResults = finalUniqueSorted.groupBy { it.dataCenter.uppercase() }
            .flatMap { it.value.take(coloLimits[it.key] ?: maxPerColoGlobal) }
            .sortedBy { it.latencyMs }
            
        _progressState.value = _progressState.value.copy(
            isScanning = false,
            scannedCount = finalResults.size,
            totalCount = finalResults.size,
            validCount = finalResults.size,
            progressPercentage = 1f,
            results = finalResults,
            statusMessage = "扫描完成！提取了 ${finalResults.size} 个最佳 IP。"
        )
    }


    /**
     * 扫描后测速：对扫到的 IP 逐个真走 IP 下载测速（同 Senflare test_ip_speed），
     * 只保留速度 >= thresholdMbps 的，按速度从快到慢排，更新到 progressState 并返回。
     */
    suspend fun runSpeedTest(
        thresholdMbps: Double,
        port: Int = 443,
        onQualified: (suspend (ScannedIp) -> Unit)? = null
    ): List<ScannedIp> = withContext(Dispatchers.IO) {
        val candidates = _progressState.value.results
        if (candidates.isEmpty()) return@withContext emptyList()
        isCancelled = false
        _progressState.value = _progressState.value.copy(
            isSpeedTesting = true,
            speedTestDone = 0,
            speedTestTotal = candidates.size,
            statusMessage = "测速中: 0 / ${candidates.size} (≥${thresholdMbps.toInt()} Mbps 入库)"
        )
        val doneCounter = AtomicInteger(0)
        val tested = ConcurrentLinkedQueue<ScannedIp>()
        val semaphore = Semaphore(6)
        coroutineScope {
            candidates.forEach { candidate ->
                launch {
                    semaphore.withPermit {
                        if (isCancelled) return@withPermit
                        val speed = testIpSpeed(candidate.ip, port)
                        val withSpeed = candidate.copy(speedMbps = speed)
                        tested.add(withSpeed)
                        if (speed >= thresholdMbps) {
                            // 达标立刻入库，不等全部测完
                            try { onQualified?.invoke(withSpeed) } catch (_: Exception) {}
                        }
                        val done = doneCounter.incrementAndGet()
                        val qualifiedSoFar = tested.filter { it.speedMbps >= thresholdMbps }
                            .sortedByDescending { it.speedMbps }
                        _progressState.value = _progressState.value.copy(
                            speedTestDone = done,
                            results = qualifiedSoFar,
                            validCount = qualifiedSoFar.size,
                            statusMessage = "测速中: $done / ${candidates.size} (≥${thresholdMbps.toInt()} Mbps 入库)"
                        )
                    }
                }
            }
        }
        val qualified = tested.filter { it.speedMbps >= thresholdMbps }
            .sortedWith(compareByDescending<ScannedIp> { it.speedMbps }.thenBy { it.latencyMs })
        _progressState.value = _progressState.value.copy(
            isSpeedTesting = false,
            isScanning = false,
            results = qualified,
            validCount = qualified.size,
            statusMessage = "测速完成！${qualified.size} 个 IP 达到 ≥${thresholdMbps.toInt()} Mbps。"
        )
        qualified
    }

    /** 流水线用：测单个 IP 的下载速度 (Mbps)，失败 0.0 */
    suspend fun speedTestOne(ip: String, port: Int = 443): Double =
        withContext(Dispatchers.IO) { testIpSpeed(ip, port) }

    /** 真走被测 IP 下载 speed.cloudflare.com 测速文件，返回 Mbps，失败 0.0 */
    private fun testIpSpeed(ip: String, port: Int = 443, maxBytes: Long = 5L * 1024 * 1024, deadlineMs: Long = 6000): Double {
        val start = System.currentTimeMillis()
        var socket: SSLSocket? = null
        try {
            val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            })
            val ctx = SSLContext.getInstance("TLS")
            ctx.init(null, trustAll, null)
            val raw = Socket()
            raw.connect(InetSocketAddress(ip, port), 5000)
            socket = ctx.socketFactory.createSocket(raw, "speed.cloudflare.com", port, true) as SSLSocket
            val params = socket.sslParameters
            params.serverNames = listOf(SNIHostName("speed.cloudflare.com"))
            socket.sslParameters = params
            socket.soTimeout = 5000
            socket.startHandshake()
            val request = "GET /__down?bytes=$maxBytes HTTP/1.1\r\n" +
                    "Host: speed.cloudflare.com\r\n" +
                    "User-Agent: Mozilla/5.0\r\n" +
                    "Connection: close\r\n\r\n"
            socket.outputStream.write(request.toByteArray())
            socket.outputStream.flush()
            val input = socket.inputStream
            val buffer = ByteArray(65536)
            val headBuf = StringBuilder()
            var got = 0L
            var headerDone = false
            while (!headerDone) {
                val n = input.read(buffer)
                if (n <= 0) return 0.0
                val chunk = String(buffer, 0, n, Charsets.ISO_8859_1)
                val idx = chunk.indexOf("\r\n\r\n")
                if (idx >= 0) {
                    headBuf.append(chunk.substring(0, idx))
                    got += (n - (idx + 4)).toLong()
                    headerDone = true
                } else {
                    headBuf.append(chunk)
                    if (headBuf.length > 16384) return 0.0
                }
            }
            if (!headBuf.toString().substringBefore("\r\n").contains(" 200")) return 0.0
            val t0 = System.currentTimeMillis()
            while (got < maxBytes && System.currentTimeMillis() - start < deadlineMs) {
                val n = input.read(buffer)
                if (n <= 0) break
                got += n
            }
            val elapsedSec = (System.currentTimeMillis() - t0) / 1000.0
            if (got < 100 * 1024 || elapsedSec <= 0) return 0.0
            return got * 8.0 / elapsedSec / 1e6
        } catch (e: Exception) {
            return 0.0
        } finally {
            try { socket?.close() } catch (_: Exception) {}
        }
    }

    private fun testIpAddress(
        ip: String,
        port: Int,
        timeoutMs: Int,
        domain: String,
        expectedCode: Int,
        ipVersion: String
    ): ScannedIp? {
        val startTime = System.currentTimeMillis()
        var socket: Socket? = null
        var tcpLatency: Long = 0
        try {
            socket = Socket()
            socket.connect(InetSocketAddress(ip, port), timeoutMs)
            tcpLatency = System.currentTimeMillis() - startTime
        } catch (e: Exception) {
            return null
        } finally {
            try { socket?.close() } catch (_: Exception) {}
        }

        if (tcpLatency > timeoutMs) {
            return null
        }

        // Detect Colo code via HTTP trace or response headers
        val coloCode = detectColoCode(ip, port, domain) ?: "CF"
        val loc = CloudflareLocations.getLocation(coloCode)

        return ScannedIp(
            ip = ip,
            dataCenter = coloCode.uppercase(),
            region = loc.region.ifEmpty { "全球边缘节点" },
            city = loc.city.ifEmpty { coloCode },
            latencyMs = tcpLatency,
            isValid = true,
            ipVersion = ipVersion,
            testedAt = System.currentTimeMillis()
        )
    }

    private fun detectColoCode(ip: String, port: Int, domain: String): String? {
        val targetHost = domain.substringBefore("/")
        val protocol = if (port == 443) "https" else "http"
        val traceUrl = "$protocol://$targetHost/cdn-cgi/trace"

        // Use custom DNS to force the domain to resolve to our specific IP.
        // This solves the SNI issue for HTTPS perfectly without disabling TLS.
        val customClient = httpTraceClient.newBuilder()
            .dns(object : okhttp3.Dns {
                override fun lookup(hostname: String): List<java.net.InetAddress> {
                    if (hostname == targetHost) {
                        return listOf(java.net.InetAddress.getByName(ip))
                    }
                    return okhttp3.Dns.SYSTEM.lookup(hostname)
                }
            })
            .build()

        return try {
            val request = Request.Builder()
                .url(traceUrl)
                .header("User-Agent", "CloudflareScanner/1.0")
                .build()

            customClient.newCall(request).execute().use { response ->
                val body = response.body?.string() ?: ""
                if (body.contains("colo=")) {
                    body.lines().forEach { line ->
                        if (line.startsWith("colo=")) {
                            return line.substringAfter("colo=").trim()
                        }
                    }
                }
                val cfRay = response.header("CF-RAY")
                if (!cfRay.isNullOrEmpty() && cfRay.contains("-")) {
                    return cfRay.substringAfterLast("-").trim()
                }
            }
            null
        } catch (e: Exception) {
            null
        }
    }
}
