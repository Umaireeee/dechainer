package io.github.warleysr.dechainer.data

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeDnsProbe(
    private val healthyHosts: MutableSet<String> = mutableSetOf(),
    private val latencyMs: Long = 42L
) : DnsProbe {
    override suspend fun probe(provider: SmartDnsProvider): DnsProbeResult {
        return if (provider.host in healthyHosts) {
            DnsProbeResult(reachable = true, latencyMs = latencyMs)
        } else {
            DnsProbeResult(reachable = false)
        }
    }

    fun setHealthy(vararg indices: Int) {
        healthyHosts.clear()
        indices.forEach { healthyHosts += SMART_DNS_PROVIDERS[it].host }
    }
}

private class FakeReachability(var online: Boolean = true) : InternetReachabilityProbe {
    override suspend fun isOnline(): Boolean = online
}

private class FakeClock(var nowMs: Long = 0L)

private class FakeSetter(
    var currentHost: String? = null,
    var opportunistic: Boolean = false
) : PrivateDnsSetter {
    val specifiedHosts = mutableListOf<String>()
    var opportunisticCalls = 0

    override fun setSpecifiedHost(host: String): Boolean {
        specifiedHosts += host
        currentHost = host
        opportunistic = false
        return true
    }

    override fun setOpportunistic(): Boolean {
        opportunisticCalls++
        opportunistic = true
        return true
    }
}

private fun controller(
    probe: FakeDnsProbe,
    reachability: FakeReachability = FakeReachability(),
    setter: FakeSetter = FakeSetter(),
    initialActiveIndex: Int? = 0,
    initialEnabled: Boolean = true,
    initialFallbackActive: Boolean = false,
    initialManualPinnedIndex: Int? = null,
    clock: FakeClock = FakeClock()
) = SmartPrivateDnsController(
    providers = SMART_DNS_PROVIDERS,
    probe = probe,
    reachability = reachability,
    setter = setter,
    initialEnabled = initialEnabled,
    initialActiveIndex = initialActiveIndex,
    initialFallbackActive = initialFallbackActive,
    initialManualPinnedIndex = initialManualPinnedIndex,
    clockMs = { clock.nowMs }
)

class SmartPrivateDnsControllerTest {

    @Test
    fun `fails over down the priority list after two consecutive active failures`() = runTest {
        val probe = FakeDnsProbe().apply { setHealthy(1) }
        val setter = FakeSetter(currentHost = SMART_DNS_PROVIDERS[0].host)
        val controller = controller(probe, setter = setter)

        val first = controller.check(SmartDnsTrigger.PERIODIC)
        assertEquals(SmartDnsCheckOutcome.KEPT_LOCKED, first)
        assertEquals(0, controller.activeIndex)
        assertEquals(1, controller.consecutiveActiveFailures)

        val second = controller.check(SmartDnsTrigger.PERIODIC)
        assertEquals(SmartDnsCheckOutcome.FAILOVER, second)
        assertEquals(1, controller.activeIndex)
        assertEquals(SMART_DNS_PROVIDERS[1].host, setter.currentHost)
        assertFalse(setter.opportunistic)
    }

    @Test
    fun `network change fails over immediately to highest healthy provider`() = runTest {
        val probe = FakeDnsProbe().apply { setHealthy(2, 4) }
        val setter = FakeSetter(currentHost = SMART_DNS_PROVIDERS[0].host)
        val controller = controller(probe, setter = setter)

        val outcome = controller.check(SmartDnsTrigger.NETWORK_CHANGE)

        assertEquals(SmartDnsCheckOutcome.FAILOVER, outcome)
        assertEquals(2, controller.activeIndex)
        assertEquals(SMART_DNS_PROVIDERS[2].host, setter.currentHost)
    }

    @Test
    fun `promotes back up to highest healthy Flexible provider when it recovers`() = runTest {
        val probe = FakeDnsProbe().apply { setHealthy(3) }
        val setter = FakeSetter(currentHost = SMART_DNS_PROVIDERS[3].host)
        val controller = controller(probe, setter = setter, initialActiveIndex = 3)

        val stays = controller.check(SmartDnsTrigger.PERIODIC)
        assertEquals(SmartDnsCheckOutcome.STAYED, stays)
        assertEquals(3, controller.activeIndex)

        probe.setHealthy(0, 3)
        val promoted = controller.check(SmartDnsTrigger.SCREEN_ON)

        assertEquals(SmartDnsCheckOutcome.PROMOTED, promoted)
        assertEquals(0, controller.activeIndex)
        assertEquals(SMART_DNS_PROVIDERS[0].host, setter.currentHost)
    }

    @Test
    fun `promotes off strict fallback back to Flexible when it recovers`() = runTest {
        val probe = FakeDnsProbe().apply { setHealthy(4) }
        val setter = FakeSetter(currentHost = SMART_DNS_PROVIDERS[4].host)
        val controller = controller(probe, setter = setter, initialActiveIndex = 4)

        assertEquals(SmartDnsCheckOutcome.STAYED, controller.check(SmartDnsTrigger.PERIODIC))
        assertEquals(4, controller.activeIndex)

        probe.setHealthy(0, 4)
        val promoted = controller.check(SmartDnsTrigger.MANUAL)

        assertEquals(SmartDnsCheckOutcome.PROMOTED, promoted)
        assertEquals(0, controller.activeIndex)
        assertEquals(SMART_DNS_PROVIDERS[0].host, setter.currentHost)
    }

    @Test
    fun `stays locked to last safe provider when offline or Airplane Mode`() = runTest {
        val probe = FakeDnsProbe().apply { setHealthy() }
        val reachability = FakeReachability(online = false)
        val setter = FakeSetter(currentHost = SMART_DNS_PROVIDERS[2].host)
        val controller = controller(
            probe = probe,
            reachability = reachability,
            setter = setter,
            initialActiveIndex = 2
        )

        val outcome = controller.check(SmartDnsTrigger.NETWORK_CHANGE)

        assertEquals(SmartDnsCheckOutcome.KEPT_LOCKED, outcome)
        assertFalse(controller.fallbackActive)
        assertEquals(0, setter.opportunisticCalls)
        assertFalse(setter.opportunistic)
        assertEquals(2, controller.activeIndex)
        assertEquals(SMART_DNS_PROVIDERS[2].host, setter.currentHost)
    }

    @Test
    fun `enters verified-online fallback only after two full failed sweeps 10s apart`() = runTest {
        val probe = FakeDnsProbe().apply { setHealthy() }
        val reachability = FakeReachability(online = true)
        val setter = FakeSetter(currentHost = SMART_DNS_PROVIDERS[0].host)
        val clock = FakeClock()
        val controller = controller(
            probe = probe,
            reachability = reachability,
            setter = setter,
            initialActiveIndex = 0,
            clock = clock
        )

        assertEquals(SmartDnsCheckOutcome.KEPT_LOCKED, controller.check(SmartDnsTrigger.PERIODIC))
        assertEquals(0, setter.opportunisticCalls)
        assertFalse(controller.fallbackActive)

        clock.nowMs += 9_999
        assertEquals(SmartDnsCheckOutcome.KEPT_LOCKED, controller.check(SmartDnsTrigger.PERIODIC))
        assertEquals(0, setter.opportunisticCalls)

        clock.nowMs += 10_000
        val outcome = controller.check(SmartDnsTrigger.PERIODIC)

        assertEquals(SmartDnsCheckOutcome.ENTERED_FALLBACK, outcome)
        assertTrue(controller.fallbackActive)
        assertEquals(1, setter.opportunisticCalls)
        assertTrue(setter.opportunistic)
        assertEquals(SMART_DNS_PROVIDERS[0].host, setter.currentHost)
    }

    @Test
    fun `exits verified-online fallback and re-locks highest healthy provider when any responds`() = runTest {
        val probe = FakeDnsProbe().apply { setHealthy() }
        val reachability = FakeReachability(online = true)
        val setter = FakeSetter(currentHost = SMART_DNS_PROVIDERS[1].host)
        val clock = FakeClock()
        val controller = controller(
            probe = probe,
            reachability = reachability,
            setter = setter,
            initialActiveIndex = 1,
            clock = clock
        )

        assertEquals(SmartDnsCheckOutcome.KEPT_LOCKED, controller.check(SmartDnsTrigger.PERIODIC))
        clock.nowMs += 10_000
        assertEquals(SmartDnsCheckOutcome.ENTERED_FALLBACK, controller.check(SmartDnsTrigger.PERIODIC))
        assertTrue(controller.fallbackActive)

        probe.setHealthy(3)
        val outcome = controller.check(SmartDnsTrigger.SCREEN_ON)

        assertEquals(SmartDnsCheckOutcome.RELOCKED_FROM_FALLBACK, outcome)
        assertFalse(controller.fallbackActive)
        assertEquals(3, controller.activeIndex)
        assertEquals(SMART_DNS_PROVIDERS[3].host, setter.currentHost)
        assertFalse(setter.opportunistic)
    }

    @Test
    fun `leaves fallback and restores last safe host if device goes offline`() = runTest {
        val probe = FakeDnsProbe().apply { setHealthy() }
        val reachability = FakeReachability(online = true)
        val setter = FakeSetter(currentHost = SMART_DNS_PROVIDERS[1].host)
        val clock = FakeClock()
        val controller = controller(
            probe = probe,
            reachability = reachability,
            setter = setter,
            initialActiveIndex = 1,
            clock = clock
        )

        assertEquals(SmartDnsCheckOutcome.KEPT_LOCKED, controller.check(SmartDnsTrigger.PERIODIC))
        clock.nowMs += 10_000
        assertEquals(SmartDnsCheckOutcome.ENTERED_FALLBACK, controller.check(SmartDnsTrigger.PERIODIC))
        assertTrue(controller.fallbackActive)

        reachability.online = false
        val outcome = controller.check(SmartDnsTrigger.NETWORK_CHANGE)

        assertEquals(SmartDnsCheckOutcome.KEPT_LOCKED, outcome)
        assertFalse(controller.fallbackActive)
        assertEquals(1, controller.activeIndex)
        assertEquals(SMART_DNS_PROVIDERS[1].host, setter.currentHost)
    }

    @Test
    fun `single failed sweep after reconnect never calls setOpportunistic`() = runTest {
        val probe = FakeDnsProbe().apply { setHealthy() }
        val reachability = FakeReachability(online = true)
        val setter = FakeSetter(currentHost = SMART_DNS_PROVIDERS[0].host)
        val controller = controller(
            probe = probe,
            reachability = reachability,
            setter = setter,
            initialActiveIndex = 0
        )

        val outcome = controller.check(SmartDnsTrigger.NETWORK_CHANGE)

        assertEquals(SmartDnsCheckOutcome.KEPT_LOCKED, outcome)
        assertEquals(0, setter.opportunisticCalls)
        assertFalse(setter.opportunistic)
        assertFalse(controller.fallbackActive)
    }

    @Test
    fun `manual safe provider switch is applied immediately even when active is healthy`() = runTest {
        val probe = FakeDnsProbe().apply { setHealthy(0, 2) }
        val setter = FakeSetter(currentHost = SMART_DNS_PROVIDERS[0].host)
        val controller = controller(probe, setter = setter, initialActiveIndex = 0)

        val applied = controller.selectProvider(2)

        assertTrue(applied)
        assertEquals(2, controller.activeIndex)
        assertEquals(SMART_DNS_PROVIDERS[2].host, setter.currentHost)
        assertFalse(controller.fallbackActive)
    }

    @Test
    fun `manual pin is not overwritten by auto promotion`() = runTest {
        val probe = FakeDnsProbe().apply { setHealthy(0, 3) }
        val setter = FakeSetter(currentHost = SMART_DNS_PROVIDERS[0].host)
        val controller = controller(probe, setter = setter, initialActiveIndex = 0)

        assertTrue(controller.selectProvider(3))
        assertEquals(SmartDnsCheckOutcome.STAYED, controller.check(SmartDnsTrigger.PERIODIC))
        assertEquals(3, controller.activeIndex)
        assertEquals(3, controller.manualPinnedIndex)
        assertEquals(SMART_DNS_PROVIDERS[3].host, setter.currentHost)

        probe.setHealthy(0)
        assertEquals(SmartDnsCheckOutcome.KEPT_LOCKED, controller.check(SmartDnsTrigger.PERIODIC))
        assertEquals(3, controller.activeIndex)
        assertEquals(SMART_DNS_PROVIDERS[3].host, setter.currentHost)

        assertEquals(SmartDnsCheckOutcome.FAILOVER, controller.check(SmartDnsTrigger.PERIODIC))
        assertEquals(0, controller.activeIndex)
        assertEquals(SMART_DNS_PROVIDERS[0].host, setter.currentHost)
    }
}
