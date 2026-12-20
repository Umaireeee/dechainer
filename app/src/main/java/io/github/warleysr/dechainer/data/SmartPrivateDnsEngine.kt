package io.github.warleysr.dechainer.data

import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.UserManager
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import timber.log.Timber

data class SmartDnsProvider(
    val id: String,
    val name: String,
    val host: String,
    val ipv4: String,
    val flexible: Boolean
) {
    val strictFallback: Boolean get() = !flexible
}

const val SMART_DNS_PROBE_TIMEOUT_MS = 4500L
private const val FULL_POOL_CONFIRMATION_GAP_MS = 10_000L

val SMART_DNS_PROVIDERS: List<SmartDnsProvider> = listOf(
    SmartDnsProvider(
        id = "adguard_family",
        name = "AdGuard Family",
        host = "family.adguard-dns.com",
        ipv4 = "94.140.14.15",
        flexible = true
    ),
    SmartDnsProvider(
        id = "cleanbrowsing_adult",
        name = "CleanBrowsing Adult",
        host = "adult-filter-dns.cleanbrowsing.org",
        ipv4 = "185.228.168.10",
        flexible = true
    ),
    SmartDnsProvider(
        id = "controld_family",
        name = "Control D Family",
        host = "family.freedns.controld.com",
        ipv4 = "76.76.2.4",
        flexible = true
    ),
    SmartDnsProvider(
        id = "cloudflare_family",
        name = "Cloudflare for Families",
        host = "family.cloudflare-dns.com",
        ipv4 = "1.1.1.3",
        flexible = true
    ),
    SmartDnsProvider(
        id = "cleanbrowsing_family",
        name = "CleanBrowsing Family",
        host = "family-filter-dns.cleanbrowsing.org",
        ipv4 = "185.228.168.168",
        flexible = false
    )
)

val SMART_DNS_REACHABILITY_TARGETS: List<Pair<String, Int>> = listOf(
    "1.1.1.1" to 443,
    "8.8.8.8" to 443
)

data class DnsProbeResult(
    val reachable: Boolean,
    val latencyMs: Long? = null,
    val failureReason: String? = null
)

data class SmartDnsProviderStatus(
    val provider: SmartDnsProvider,
    val checked: Boolean = false,
    val reachable: Boolean? = null,
    val latencyMs: Long? = null
)

enum class SmartDnsTrigger {
    STARTUP,
    NETWORK_CHANGE,
    SCREEN_ON,
    MANUAL,
    PERIODIC
}

enum class SmartDnsCheckOutcome {
    DISABLED,
    STAYED,
    APPLIED,
    PROMOTED,
    FAILOVER,
    FAILOVER_FAILED,
    KEPT_LOCKED,
    ENTERED_FALLBACK,
    IN_FALLBACK,
    FALLBACK_FAILED,
    RELOCKED_FROM_FALLBACK,
    RELOCK_FAILED
}

interface DnsProbe {
    suspend fun probe(provider: SmartDnsProvider): DnsProbeResult
}

interface InternetReachabilityProbe {
    suspend fun isOnline(): Boolean
}

interface PrivateDnsSetter {
    fun setSpecifiedHost(host: String): Boolean
    fun setOpportunistic(): Boolean
}

/**
 * Pure failover/promotion state machine for Smart Private DNS. All Android I/O is behind the
 * probe/setter interfaces so the policy is unit-testable.
 */
class SmartPrivateDnsController(
    val providers: List<SmartDnsProvider> = SMART_DNS_PROVIDERS,
    private val probe: DnsProbe,
    private val reachability: InternetReachabilityProbe,
    private val setter: PrivateDnsSetter,
    initialEnabled: Boolean = true,
    initialActiveIndex: Int? = null,
    initialFallbackActive: Boolean = false,
    initialManualPinnedIndex: Int? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    @Volatile
    var enabled: Boolean = initialEnabled
        private set

    @Volatile
    var activeIndex: Int? = initialActiveIndex?.takeIf { it in providers.indices }
        private set

    @Volatile
    var fallbackActive: Boolean = initialFallbackActive
        private set

    @Volatile
    var manualPinnedIndex: Int? = initialManualPinnedIndex?.takeIf { it in providers.indices }
        private set

    var consecutiveActiveFailures: Int = 0
        private set

    private var consecutiveFullPoolFailures: Int = 0
    private var lastFullPoolFailureAtMs: Long? = null

    var lastTrigger: SmartDnsTrigger? = null
        private set

    var lastProbeAtMs: Long? = null
        private set

    private var statuses: List<SmartDnsProviderStatus> = providers.map { SmartDnsProviderStatus(it) }
    val currentStatuses: List<SmartDnsProviderStatus> get() = statuses

    fun updateEnabled(enabled: Boolean) {
        this.enabled = enabled
        if (!enabled) {
            fallbackActive = false
            consecutiveActiveFailures = 0
            consecutiveFullPoolFailures = 0
            lastFullPoolFailureAtMs = null
        }
    }

    /** Manual safe-provider switch. Always applies the specified host immediately and pins it. */
    fun selectProvider(index: Int): Boolean {
        if (index !in providers.indices) return false
        val applied = setter.setSpecifiedHost(providers[index].host)
        if (applied) {
            activeIndex = index
            manualPinnedIndex = index
            fallbackActive = false
            consecutiveActiveFailures = 0
            consecutiveFullPoolFailures = 0
            lastFullPoolFailureAtMs = null
        }
        return applied
    }

    suspend fun check(trigger: SmartDnsTrigger): SmartDnsCheckOutcome {
        if (!enabled) return SmartDnsCheckOutcome.DISABLED

        val results = coroutineScope {
            providers.map { provider ->
                async(Dispatchers.IO) {
                    runCatching { probe.probe(provider) }.getOrElse {
                        DnsProbeResult(reachable = false)
                    }
                }
            }.awaitAll()
        }

        statuses = providers.mapIndexed { index, provider ->
            val result = results[index]
            SmartDnsProviderStatus(
                provider = provider,
                checked = true,
                reachable = result.reachable,
                latencyMs = result.latencyMs
            )
        }
        lastTrigger = trigger
        lastProbeAtMs = clockMs()

        val healthyIndices = results.indices.filter { results[it].reachable }

        if (healthyIndices.isNotEmpty()) {
            consecutiveFullPoolFailures = 0
            lastFullPoolFailureAtMs = null
            val highestHealthy = healthyIndices.first()
            val previous = activeIndex
            val pinned = manualPinnedIndex?.takeIf { it in providers.indices }

            if (pinned != null) {
                if (results[pinned].reachable) {
                    consecutiveActiveFailures = 0
                    if (fallbackActive) {
                        val applied = applySpecified(pinned)
                        fallbackActive = false
                        return if (applied) SmartDnsCheckOutcome.RELOCKED_FROM_FALLBACK
                        else SmartDnsCheckOutcome.RELOCK_FAILED
                    }
                    if (previous != pinned) {
                        val applied = applySpecified(pinned)
                        return if (applied) SmartDnsCheckOutcome.APPLIED
                        else SmartDnsCheckOutcome.KEPT_LOCKED
                    }
                    setter.setSpecifiedHost(providers[pinned].host)
                    return SmartDnsCheckOutcome.STAYED
                }
                consecutiveActiveFailures++
                if (consecutiveActiveFailures >= 2) {
                    manualPinnedIndex = null
                    val applied = applySpecified(highestHealthy)
                    consecutiveActiveFailures = 0
                    return if (applied) SmartDnsCheckOutcome.FAILOVER
                    else SmartDnsCheckOutcome.FAILOVER_FAILED
                }
                setter.setSpecifiedHost(providers[pinned].host)
                return SmartDnsCheckOutcome.KEPT_LOCKED
            }

            if (fallbackActive) {
                val applied = applySpecified(highestHealthy)
                fallbackActive = false
                consecutiveActiveFailures = 0
                return if (applied) SmartDnsCheckOutcome.RELOCKED_FROM_FALLBACK
                else SmartDnsCheckOutcome.RELOCK_FAILED
            }

            if (previous == null) {
                applySpecified(highestHealthy)
                consecutiveActiveFailures = 0
                return SmartDnsCheckOutcome.APPLIED
            }

            val activeHealthy = results.getOrNull(previous)?.reachable == true
            if (!activeHealthy) {
                consecutiveActiveFailures++
                val immediateFailover = trigger == SmartDnsTrigger.NETWORK_CHANGE ||
                    trigger == SmartDnsTrigger.MANUAL ||
                    trigger == SmartDnsTrigger.STARTUP
                if (consecutiveActiveFailures >= 2 || immediateFailover) {
                    val applied = applySpecified(highestHealthy)
                    consecutiveActiveFailures = 0
                    return if (applied) SmartDnsCheckOutcome.FAILOVER
                    else SmartDnsCheckOutcome.FAILOVER_FAILED
                }
                // One failure only: keep the last safe host locked until the second failure.
                setter.setSpecifiedHost(providers[previous].host)
                return SmartDnsCheckOutcome.KEPT_LOCKED
            }

            consecutiveActiveFailures = 0
            if (highestHealthy != previous) {
                val applied = applySpecified(highestHealthy)
                return if (applied) SmartDnsCheckOutcome.PROMOTED
                else SmartDnsCheckOutcome.KEPT_LOCKED
            }
            setter.setSpecifiedHost(providers[previous].host)
            return SmartDnsCheckOutcome.STAYED
        }

        // All five port-853 probes failed.
        if (activeIndex != null) consecutiveActiveFailures++
        val online = runCatching { reachability.isOnline() }.getOrDefault(false)
        val keepIndex = activeIndex ?: manualPinnedIndex ?: 0

        if (!online) {
            // Offline / Airplane Mode: never fall back to Opportunistic; keep the last safe DNS locked.
            consecutiveFullPoolFailures = 0
            lastFullPoolFailureAtMs = null
            applySpecified(keepIndex)
            fallbackActive = false
            return SmartDnsCheckOutcome.KEPT_LOCKED
        }

        if (fallbackActive) return SmartDnsCheckOutcome.IN_FALLBACK

        val now = clockMs()
        if (consecutiveFullPoolFailures == 0) {
            consecutiveFullPoolFailures = 1
            lastFullPoolFailureAtMs = now
            setter.setSpecifiedHost(providers[keepIndex].host)
            return SmartDnsCheckOutcome.KEPT_LOCKED
        }

        val lastFailureAt = lastFullPoolFailureAtMs
        if (lastFailureAt != null && now - lastFailureAt >= FULL_POOL_CONFIRMATION_GAP_MS) {
            consecutiveFullPoolFailures++
            lastFullPoolFailureAtMs = now
            if (consecutiveFullPoolFailures >= 2) {
                val ok = setter.setOpportunistic()
                if (ok) {
                    fallbackActive = true
                    consecutiveFullPoolFailures = 0
                    lastFullPoolFailureAtMs = null
                    return SmartDnsCheckOutcome.ENTERED_FALLBACK
                }
                return SmartDnsCheckOutcome.FALLBACK_FAILED
            }
        } else {
            setter.setSpecifiedHost(providers[keepIndex].host)
        }
        return SmartDnsCheckOutcome.KEPT_LOCKED
    }

    private fun applySpecified(index: Int): Boolean {
        val provider = providers.getOrNull(index) ?: return false
        val applied = setter.setSpecifiedHost(provider.host)
        if (applied) {
            activeIndex = index
            fallbackActive = false
        }
        return applied
    }
}

class DirectDotProber(
    private val timeoutMs: Int = SMART_DNS_PROBE_TIMEOUT_MS.toInt(),
    private val queryHost: String = "example.com",
    private val sslContext: SSLContext = SSLContext.getDefault()
) : DnsProbe {

    override suspend fun probe(provider: SmartDnsProvider): DnsProbeResult = withContext(Dispatchers.IO) {
        var rawSocket: Socket? = null
        var sslSocket: SSLSocket? = null
        try {
            val startNs = System.nanoTime()
            val raw = Socket()
            rawSocket = raw
            raw.soTimeout = timeoutMs
            raw.connect(InetSocketAddress(provider.ipv4, 853), timeoutMs)

            val ssl = sslContext.socketFactory.createSocket(
                raw,
                provider.host,
                853,
                true
            ) as SSLSocket
            sslSocket = ssl
            ssl.soTimeout = timeoutMs
            val params = ssl.sslParameters
            params.endpointIdentificationAlgorithm = "HTTPS"
            params.serverNames = listOf(SNIHostName(provider.host))
            ssl.sslParameters = params
            ssl.startHandshake()

            val query = buildDnsQuery(queryHost)
            val output = ssl.outputStream
            output.write((query.size shr 8) and 0xFF)
            output.write(query.size and 0xFF)
            output.write(query)
            output.flush()

            val input = DataInputStream(ssl.inputStream)
            val responseLength = input.readUnsignedShort()
            if (responseLength !in 12..4096) {
                Log.w("SmartPrivateDns", "Invalid DNS response length from ${provider.host}: $responseLength")
                return@withContext DnsProbeResult(reachable = false, failureReason = "DNS response")
            }
            val response = ByteArray(responseLength)
            input.readFully(response)

            val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
            val responseId = ((response[0].toInt() and 0xFF) shl 8) or (response[1].toInt() and 0xFF)
            val isDnsResponse = (response[2].toInt() and 0x80) != 0
            if (responseId == DNS_QUERY_ID && isDnsResponse) {
                DnsProbeResult(reachable = true, latencyMs = elapsedMs)
            } else {
                Log.w(
                    "SmartPrivateDns",
                    "Invalid DNS response from ${provider.host}: id=$responseId response=$isDnsResponse"
                )
                DnsProbeResult(reachable = false, failureReason = "DNS response")
            }
        } catch (e: SocketTimeoutException) {
            Log.w("SmartPrivateDns", "Probe timeout for ${provider.host}", e)
            DnsProbeResult(reachable = false, failureReason = "Timeout")
        } catch (e: SSLException) {
            Log.w("SmartPrivateDns", "TLS error probing ${provider.host}", e)
            DnsProbeResult(reachable = false, failureReason = "TLS error")
        } catch (e: IOException) {
            Log.w("SmartPrivateDns", "Network error probing ${provider.host}: ${e.message}", e)
            DnsProbeResult(reachable = false, failureReason = "Offline")
        } catch (e: Exception) {
            Log.w("SmartPrivateDns", "Probe failed for ${provider.host}: ${e.message}", e)
            DnsProbeResult(reachable = false, failureReason = "Probe error")
        } finally {
            runCatching { sslSocket?.close() }
            runCatching { rawSocket?.close() }
        }
    }

    private fun buildDnsQuery(host: String): ByteArray {
        val out = ByteArrayOutputStream()
        out.write((DNS_QUERY_ID shr 8) and 0xFF)
        out.write(DNS_QUERY_ID and 0xFF)
        // Standard query, recursion desired.
        out.write(0x01)
        out.write(0x00)
        // QDCOUNT = 1, ANCOUNT/NSCOUNT/ARCOUNT = 0.
        out.write(0x00)
        out.write(0x01)
        repeat(6) { out.write(0x00) }
        host.split('.').forEach { label ->
            val bytes = label.toByteArray(Charsets.US_ASCII)
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0x00)
        // QTYPE A, QCLASS IN.
        out.write(0x00)
        out.write(0x01)
        out.write(0x00)
        out.write(0x01)
        return out.toByteArray()
    }

    private companion object {
        const val DNS_QUERY_ID = 0x4D2F
    }
}

/** Direct non-DNS TCP reachability test to literal IPs; proves internet without using DNS. */
class SocketReachabilityProbe(
    private val timeoutMs: Int = 2500,
    private val targets: List<Pair<String, Int>> = SMART_DNS_REACHABILITY_TARGETS
) : InternetReachabilityProbe {

    override suspend fun isOnline(): Boolean = withContext(Dispatchers.IO) {
        targets.any { (ip, port) ->
            runCatching {
                Socket().use { socket ->
                    socket.soTimeout = timeoutMs
                    socket.connect(InetSocketAddress(ip, port), timeoutMs)
                }
                true
            }.getOrDefault(false)
        }
    }
}

private class AndroidPrivateDnsSetter(private val context: Context) : PrivateDnsSetter {
    override fun setSpecifiedHost(host: String): Boolean = runCatching {
        val applied = DeviceAdmin.policyManager.setGlobalPrivateDnsModeSpecifiedHost(
            DeviceAdmin.component,
            host
        ) == DevicePolicyManager.PRIVATE_DNS_SET_NO_ERROR
        if (applied) SmartPrivateDnsEngine.recordAppliedSafeHost(context, host)
        applied
    }.getOrDefault(false)

    override fun setOpportunistic(): Boolean = runCatching {
        DeviceAdmin.policyManager.setGlobalPrivateDnsModeOpportunistic(DeviceAdmin.component) ==
            DevicePolicyManager.PRIVATE_DNS_SET_NO_ERROR
    }.getOrDefault(false)
}

data class SmartDnsUiState(
    val initialized: Boolean = false,
    val isEnabled: Boolean = false,
    val isChecking: Boolean = false,
    val activeIndex: Int? = null,
    val activeHost: String? = null,
    val fallbackActive: Boolean = false,
    val providers: List<SmartDnsProviderStatus> = SMART_DNS_PROVIDERS.map { SmartDnsProviderStatus(it) },
    val lastCheckedAtMs: Long? = null
)

object SmartPrivateDnsEngine {
    const val SMART_DNS_TARGET_KEY = "private_dns_smart"
    const val DEFAULT_SAFE_HOST = "family.adguard-dns.com"
    internal const val PREFS_NAME = "smart_private_dns_prefs"
    internal const val KEY_ENABLED = "enabled"
    internal const val KEY_ACTIVE_INDEX = "active_index"
    internal const val KEY_FALLBACK_ACTIVE = "fallback_active"
    internal const val KEY_MANUAL_PINNED_INDEX = "manual_pinned_index"
    internal const val PRIVATE_DNS_GUARD_PREFS_NAME = "private_dns_guard_prefs"
    internal const val KEY_LAST_SAFE_HOST = "last_safe_host"
    private const val RECONNECT_PROBE_DELAY_MS = 3000L
    private const val WATCHDOG_DEBOUNCE_MS = 75L
    private const val PRIVATE_DNS_MODE_HOSTNAME = "hostname"
    private const val PRIVATE_DNS_MODE_OPPORTUNISTIC = "opportunistic"
    private const val SETTING_PRIVATE_DNS_MODE = "private_dns_mode"
    private const val SETTING_PRIVATE_DNS_SPECIFIER = "private_dns_specifier"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val observerHandler = Handler(Looper.getMainLooper())
    private val _state = MutableStateFlow(SmartDnsUiState())
    val state: StateFlow<SmartDnsUiState> = _state.asStateFlow()
    val status: StateFlow<SmartDnsUiState> get() = state

    private var appContext: Context? = null
    private var prefs: SharedPreferences? = null
    @Volatile
    private var controller: SmartPrivateDnsController? = null
    private var monitoringStarted = false
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var screenReceiver: BroadcastReceiver? = null
    private var settingsObserver: ContentObserver? = null
    private var pendingPolicyEnforce: Runnable? = null

    fun ensureStarted(context: Context) {
        synchronized(this) {
            val app = context.applicationContext
            val existing = controller
            if (existing != null) {
                if (existing.enabled) {
                    if (!monitoringStarted) startMonitoring(app)
                    ensureSettingsObserver(app)
                }
                return
            }
            appContext = app
            prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val stored = prefs
            val enabled = stored?.getBoolean(KEY_ENABLED, false) ?: false
            val activeIndex = stored?.getInt(KEY_ACTIVE_INDEX, -1)
                ?.takeIf { it >= 0 && it < SMART_DNS_PROVIDERS.size }
            val fallback = stored?.getBoolean(KEY_FALLBACK_ACTIVE, false) ?: false
            val pinned = stored?.getInt(KEY_MANUAL_PINNED_INDEX, -1)
                ?.takeIf { it >= 0 && it < SMART_DNS_PROVIDERS.size }
            val created = SmartPrivateDnsController(
                probe = DirectDotProber(),
                reachability = SocketReachabilityProbe(),
                setter = AndroidPrivateDnsSetter(app),
                initialEnabled = enabled,
                initialActiveIndex = activeIndex,
                initialFallbackActive = fallback,
                initialManualPinnedIndex = pinned
            )
            controller = created
            publish(created)
            if (enabled) {
                startMonitoring(app)
                ensureSettingsObserver(app)
                scope.launch { runCheck(app, SmartDnsTrigger.STARTUP) }
            }
        }
    }

    /** Starts Smart DNS initialization/monitoring off the main thread (app startup and boot). */
    fun startFromBackground(context: Context) {
        val app = context.applicationContext
        scope.launch { ensureStarted(app) }
    }

    fun onAppResume(context: Context) {
        ensureStarted(context)
        val app = context.applicationContext
        triggerCheck(app, SmartDnsTrigger.SCREEN_ON)
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        ensureStarted(context)
        val app = context.applicationContext
        val ctrl = controller ?: return
        ctrl.updateEnabled(enabled)
        if (!enabled) {
            runCatching {
                val result = DeviceAdmin.policyManager
                    .setGlobalPrivateDnsModeOpportunistic(DeviceAdmin.component)
                if (result != DevicePolicyManager.PRIVATE_DNS_SET_NO_ERROR) {
                    Log.w("SmartPrivateDns", "setGlobalPrivateDnsModeOpportunistic returned $result")
                }
            }
            removeSettingsObserver(app)
            persist(app, ctrl)
            publish(ctrl)
        } else {
            persist(app, ctrl)
            publish(ctrl)
            startMonitoring(app)
            ensureSettingsObserver(app)
            scope.launch { runCheck(app, SmartDnsTrigger.STARTUP) }
        }
    }

    suspend fun selectProvider(context: Context, index: Int): Boolean {
        ensureStarted(context)
        val app = context.applicationContext
        return mutex.withLock {
            val ctrl = controller ?: return@withLock false
            val applied = ctrl.selectProvider(index)
            if (applied) {
                SMART_DNS_PROVIDERS.getOrNull(index)?.let { recordAppliedSafeHost(app, it.host) }
                persist(app, ctrl)
                publish(ctrl)
            }
            applied
        }
    }

    suspend fun checkNow(context: Context) {
        ensureStarted(context)
        val app = context.applicationContext
        runCheck(app, SmartDnsTrigger.MANUAL)
    }

    fun triggerCheck(context: Context, trigger: SmartDnsTrigger = SmartDnsTrigger.PERIODIC) {
        ensureStarted(context)
        val app = context.applicationContext
        val ctrl = controller ?: return
        if (!ctrl.enabled) return
        scope.launch { runCheck(app, trigger) }
    }

    private suspend fun runCheck(app: Context, trigger: SmartDnsTrigger) {
        mutex.withLock {
            val ctrl = controller ?: return
            if (!ctrl.enabled) {
                publish(ctrl, checking = false)
                return@withLock
            }
            _state.value = _state.value.copy(isChecking = true)
            try {
                ctrl.check(trigger)
                if (!ctrl.fallbackActive) {
                    ctrl.activeIndex?.let { SMART_DNS_PROVIDERS.getOrNull(it)?.host }
                        ?.let { recordAppliedSafeHost(app, it) }
                }
                persist(app, ctrl)
            } finally {
                publish(ctrl, checking = false)
            }
        }
    }

    private fun persist(context: Context, ctrl: SmartPrivateDnsController) {
        prefs?.edit()?.apply {
            putBoolean(KEY_ENABLED, ctrl.enabled)
            putInt(KEY_ACTIVE_INDEX, ctrl.activeIndex ?: -1)
            putBoolean(KEY_FALLBACK_ACTIVE, ctrl.fallbackActive)
            putInt(KEY_MANUAL_PINNED_INDEX, ctrl.manualPinnedIndex ?: -1)
        }?.apply()
    }

    private fun guardPrefs(context: Context): SharedPreferences =
        context.applicationContext
            .createDeviceProtectedStorageContext()
            .getSharedPreferences(PRIVATE_DNS_GUARD_PREFS_NAME, Context.MODE_PRIVATE)

    fun lastAppliedSafeHost(context: Context): String =
        guardPrefs(context).getString(KEY_LAST_SAFE_HOST, null)
            ?.takeIf { it.isNotBlank() } ?: DEFAULT_SAFE_HOST

    internal fun recordAppliedSafeHost(context: Context, host: String) {
        if (host.isBlank()) return
        guardPrefs(context).edit().putString(KEY_LAST_SAFE_HOST, host).apply()
    }

    private fun smartDnsPrefs(context: Context): SharedPreferences? = runCatching {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }.getOrNull()

    private fun isSmartDnsActive(context: Context): Boolean =
        runCatching { smartDnsPrefs(context)?.getBoolean(KEY_ENABLED, false) == true }
            .getOrDefault(false)

    private fun isSmartDnsFallbackActive(context: Context): Boolean =
        runCatching { smartDnsPrefs(context)?.getBoolean(KEY_FALLBACK_ACTIVE, false) == true }
            .getOrDefault(false)

    private fun isPrivateDnsConfigDisallowed(context: Context): Boolean {
        val app = context.applicationContext
        val fromUserManager = runCatching {
            app.getSystemService(UserManager::class.java)
                ?.hasUserRestriction(UserManager.DISALLOW_CONFIG_PRIVATE_DNS) == true
        }.getOrDefault(false)
        if (fromUserManager) return true
        return runCatching {
            DeviceAdmin.policyManager.getUserRestrictions(DeviceAdmin.component)
                .getBoolean(UserManager.DISALLOW_CONFIG_PRIVATE_DNS, false)
        }.getOrDefault(false)
    }

    /** Coalesces rapid Settings.Global callbacks into one instant snap-back pass. */
    fun onPrivateDnsSettingsChanged(context: Context) {
        val app = context.applicationContext
        synchronized(this) {
            pendingPolicyEnforce?.let { observerHandler.removeCallbacks(it) }
            val runnable = Runnable {
                synchronized(this) { pendingPolicyEnforce = null }
                enforcePrivateDnsPolicy(app)
            }
            pendingPolicyEnforce = runnable
            observerHandler.postDelayed(runnable, WATCHDOG_DEBOUNCE_MS)
        }
    }

    /**
     * Instantly restores the last safe private DNS host when Smart Private DNS is active (outside
     * verified-online opportunistic fallback) or DISALLOW_CONFIG_PRIVATE_DNS is enforced.
     * Does not run any network probe.
     */
    fun enforcePrivateDnsPolicy(context: Context): Boolean {
        val app = context.applicationContext
        val smartActive = isSmartDnsActive(app)
        val fallbackActive = isSmartDnsFallbackActive(app)
        val restrictionActive = isPrivateDnsConfigDisallowed(app)
        val resolver = app.contentResolver
        val expectedHost = lastAppliedSafeHost(app)
        val mode = runCatching {
            Settings.Global.getString(resolver, SETTING_PRIVATE_DNS_MODE)
        }.getOrNull()
        val specifier = runCatching {
            Settings.Global.getString(resolver, SETTING_PRIVATE_DNS_SPECIFIER)
        }.getOrNull()
        val verifiedOnlineFallback = fallbackActive &&
            mode == PRIVATE_DNS_MODE_OPPORTUNISTIC
        Timber.d(
            "PrivateDnsWatchdog: enforce check smartActive=%s fallbackActive=%s verifiedOnlineFallback=%s restriction=%s mode=%s specifier=%s expectedHost=%s",
            smartActive,
            fallbackActive,
            verifiedOnlineFallback,
            restrictionActive,
            mode,
            specifier,
            expectedHost
        )
        if (!restrictionActive && (!smartActive || verifiedOnlineFallback)) {
            Timber.d(
                "PrivateDnsWatchdog: skip restore restriction=%s smartActive=%s verifiedOnlineFallback=%s",
                restrictionActive,
                smartActive,
                verifiedOnlineFallback
            )
            return false
        }
        if (mode == PRIVATE_DNS_MODE_HOSTNAME && specifier == expectedHost) {
            Timber.d("PrivateDnsWatchdog: already compliant host=%s", expectedHost)
            return false
        }

        Timber.d(
            "PrivateDnsWatchdog: restoring private DNS to hostname/%s from mode=%s specifier=%s",
            expectedHost,
            mode,
            specifier
        )
        runCatching {
            val result = DeviceAdmin.policyManager.setGlobalPrivateDnsModeSpecifiedHost(
                DeviceAdmin.component,
                expectedHost
            )
            if (result != DevicePolicyManager.PRIVATE_DNS_SET_NO_ERROR) {
                Log.w("SmartPrivateDns", "Reapply specified host returned $result")
            }
        }.onFailure {
            Log.w("SmartPrivateDns", "Failed to reapply private DNS host", it)
        }

        val modeAfter = runCatching {
            Settings.Global.getString(resolver, SETTING_PRIVATE_DNS_MODE)
        }.getOrNull()
        val specifierAfter = runCatching {
            Settings.Global.getString(resolver, SETTING_PRIVATE_DNS_SPECIFIER)
        }.getOrNull()
        if (modeAfter == PRIVATE_DNS_MODE_HOSTNAME && specifierAfter == expectedHost) {
            Timber.d("PrivateDnsWatchdog: restored via device admin host=%s", expectedHost)
            return true
        }

        Timber.d(
            "PrivateDnsWatchdog: device admin mismatch after restore mode=%s specifier=%s, forcing Settings.Global",
            modeAfter,
            specifierAfter
        )
        runCatching {
            Settings.Global.putString(resolver, SETTING_PRIVATE_DNS_MODE, PRIVATE_DNS_MODE_HOSTNAME)
            Settings.Global.putString(resolver, SETTING_PRIVATE_DNS_SPECIFIER, expectedHost)
        }.onFailure {
            Log.w("SmartPrivateDns", "Failed to force-write private DNS settings", it)
        }
        val finalMode = runCatching {
            Settings.Global.getString(resolver, SETTING_PRIVATE_DNS_MODE)
        }.getOrNull()
        val finalSpecifier = runCatching {
            Settings.Global.getString(resolver, SETTING_PRIVATE_DNS_SPECIFIER)
        }.getOrNull()
        Timber.d(
            "PrivateDnsWatchdog: restored via Settings.Global mode=%s specifier=%s",
            finalMode,
            finalSpecifier
        )
        return true
    }

    private fun ensureSettingsObserver(context: Context) {
        synchronized(this) {
            if (settingsObserver != null) return
            val app = context.applicationContext
            val observer = object : ContentObserver(observerHandler) {
                override fun onChange(selfChange: Boolean) {
                    Timber.d(
                        "PrivateDnsWatchdog: engine observer fired selfChange=%s uri=null",
                        selfChange
                    )
                    onPrivateDnsSettingsChanged(app)
                }

                override fun onChange(selfChange: Boolean, uri: Uri?) {
                    Timber.d(
                        "PrivateDnsWatchdog: engine observer fired selfChange=%s uri=%s",
                        selfChange,
                        uri
                    )
                    onPrivateDnsSettingsChanged(app)
                }
            }
            val resolver = app.contentResolver
            runCatching {
                resolver.registerContentObserver(
                    Settings.Global.getUriFor(SETTING_PRIVATE_DNS_MODE),
                    false,
                    observer
                )
                resolver.registerContentObserver(
                    Settings.Global.getUriFor(SETTING_PRIVATE_DNS_SPECIFIER),
                    false,
                    observer
                )
            }.onSuccess {
                settingsObserver = observer
            }.onFailure {
                Log.w("SmartPrivateDns", "Failed to register private DNS settings observer", it)
            }
        }
    }

    private fun removeSettingsObserver(context: Context) {
        synchronized(this) {
            val observer = settingsObserver ?: return
            runCatching { context.applicationContext.contentResolver.unregisterContentObserver(observer) }
            settingsObserver = null
        }
    }

    private fun publish(
        ctrl: SmartPrivateDnsController,
        checking: Boolean = _state.value.isChecking
    ) {
        val activeProvider = ctrl.activeIndex?.let { SMART_DNS_PROVIDERS.getOrNull(it) }
        _state.value = SmartDnsUiState(
            initialized = true,
            isEnabled = ctrl.enabled,
            isChecking = checking,
            activeIndex = ctrl.activeIndex,
            activeHost = activeProvider?.host,
            fallbackActive = ctrl.fallbackActive,
            providers = ctrl.currentStatuses,
            lastCheckedAtMs = ctrl.lastProbeAtMs
        )
    }

    private fun startMonitoring(context: Context) {
        synchronized(this) {
            if (monitoringStarted) return
            val app = context.applicationContext
            ensureSettingsObserver(app)
            val cm = app.getSystemService(ConnectivityManager::class.java)
            val reconnectProbe = Runnable {
                triggerCheck(app, SmartDnsTrigger.NETWORK_CHANGE)
            }
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    observerHandler.removeCallbacks(reconnectProbe)
                    observerHandler.postDelayed(reconnectProbe, RECONNECT_PROBE_DELAY_MS)
                }

                override fun onLost(network: Network) {
                    observerHandler.removeCallbacks(reconnectProbe)
                    triggerCheck(app, SmartDnsTrigger.NETWORK_CHANGE)
                }
            }
            val registered = if (cm == null) {
                false
            } else {
                runCatching { cm.registerDefaultNetworkCallback(callback) }
                    .onFailure { Log.w("SmartPrivateDns", "Failed to register network callback", it) }
                    .isSuccess
            }
            if (!registered) return
            networkCallback = callback
            monitoringStarted = true

            if (screenReceiver == null) {
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(context: Context?, intent: Intent?) {
                        if (intent?.action == Intent.ACTION_SCREEN_ON) {
                            triggerCheck(context ?: appContext ?: return, SmartDnsTrigger.SCREEN_ON)
                        }
                    }
                }
                runCatching {
                    ContextCompat.registerReceiver(
                        app,
                        receiver,
                        IntentFilter(Intent.ACTION_SCREEN_ON),
                        ContextCompat.RECEIVER_NOT_EXPORTED
                    )
                }.onSuccess { screenReceiver = receiver }
                    .onFailure { Log.w("SmartPrivateDns", "Failed to register screen receiver", it) }
            }
        }
    }
}
