package com.xingzhi.trustedtime

import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class TrustedClockTest {
    private val base = Instant.parse("2026-08-13T12:00:00Z")

    @Test
    fun `uses source consensus and advances with monotonic time`() = runTest {
        val device = FakeDeviceTime()
        val store = MemoryStore()
        val clock = clock(
            device = device,
            store = store,
            readings = listOf(base, base.plusSeconds(2), base.plusSeconds(300)),
        )

        assertEquals(base.plusSeconds(2), clock.now().getOrThrow().instant)
        device.elapsed += Duration.ofMinutes(5)

        assertEquals(base.plusSeconds(302), clock.now().getOrThrow().instant)
    }

    @Test
    fun `reboot invalidates cached anchor and refreshes`() = runTest {
        val device = FakeDeviceTime()
        val store = MemoryStore()
        val clock = clock(device, store, listOf(base, base, base))
        clock.now().getOrThrow()

        device.boot = "boot-2"
        device.elapsed = Duration.ZERO
        val refreshed = clock(device, store, listOf(base.plusSeconds(600), base.plusSeconds(601), base.plusSeconds(900)))

        assertEquals(base.plusSeconds(601), refreshed.now().getOrThrow().instant)
    }

    @Test
    fun `fails closed when sources do not agree`() = runTest {
        val result = clock(
            FakeDeviceTime(),
            MemoryStore(),
            listOf(base, base.plusSeconds(60), base.plusSeconds(120)),
        ).now()

        assertTrue(result.exceptionOrNull() is TrustedTimeException.SourcesDisagree)
    }

    @Test
    fun `propagates cancellation from a time source`() = runTest {
        val clock = TrustedClock(
            sources = listOf(
                TimeSource { throw CancellationException("cancel") },
                TimeSource { base },
            ),
            store = MemoryStore(),
            deviceTime = FakeDeviceTime(),
        )

        assertThrows<CancellationException> { clock.refresh() }
    }

    @Test
    fun `reports whether available time came from network or cache`() = runTest {
        val device = FakeDeviceTime()
        val store = MemoryStore()
        val clock = clock(device, store, listOf(base, base, base.plusSeconds(30)))

        clock.now().getOrThrow()
        val network = clock.status.value as TrustedTimeStatus.Available
        assertTrue(!network.fromCache)
        assertEquals(2, network.agreeingSources)

        clock.now().getOrThrow()
        val cached = clock.status.value as TrustedTimeStatus.Available
        assertTrue(cached.fromCache)
    }

    @Test
    fun `expired anchor requires successful refresh`() = runTest {
        val device = FakeDeviceTime()
        val store = MemoryStore().apply {
            anchor = TimeAnchor(base, device.bootId(), Duration.ZERO)
        }
        device.elapsed = Duration.ofDays(2)
        val clock = TrustedClock(
            sources = listOf(TimeSource { error("offline") }, TimeSource { error("offline") }),
            store = store,
            deviceTime = device,
        )

        assertTrue(clock.now().exceptionOrNull() is TrustedTimeException.SourceFailed)
    }

    @Test
    fun `two agreeing sources cancel a slow third and save the anchor`() = runTest {
        val store = MemoryStore()
        var cancelled = false
        val clock = TrustedClock(
            listOf(
                TimeSource { try { awaitCancellation() } finally { cancelled = true } },
                TimeSource { delay(120); base },
                TimeSource { delay(180); base.plusSeconds(1) },
            ), store, FakeDeviceTime(),
        )
        assertEquals(base.plusSeconds(1), clock.now().getOrThrow().instant)
        assertEquals(180L, currentTime)
        assertTrue(cancelled)
        assertEquals(base.plusSeconds(1), store.anchor?.trustedInstant)
        assertEquals(2, (clock.status.value as TrustedTimeStatus.Available).agreeingSources)
    }

    @Test
    fun `disagreement waits for the deciding reading`() = runTest {
        val clock = TrustedClock(
            listOf(
                TimeSource { base },
                TimeSource { base.plusSeconds(30) },
                TimeSource { delay(500); base.plusSeconds(2) },
            ), MemoryStore(), FakeDeviceTime(),
        )
        assertEquals(base.plusSeconds(2), clock.refresh().getOrThrow().instant)
        assertEquals(500L, currentTime)
    }

    @Test
    fun `an early majority does not override a stricter agreement requirement`() = runTest {
        val store = MemoryStore()
        val clock = TrustedClock(
            listOf(TimeSource { base }, TimeSource { base }, TimeSource { delay(500); error("offline") }),
            store, FakeDeviceTime(), minimumSourceAgreement = 3,
        )
        assertTrue(clock.refresh().exceptionOrNull() is TrustedTimeException.SourceFailed)
        assertEquals(null, store.anchor)
        assertEquals(500L, currentTime)
    }

    @Test
    fun `a minority waits for the complete set before applying the configured minimum`() = runTest {
        val clock = TrustedClock(
            listOf(TimeSource { base }, TimeSource { base }, TimeSource { delay(200); error("offline") },
                TimeSource { delay(500); base.plusSeconds(60) }),
            MemoryStore(), FakeDeviceTime(), minimumSourceAgreement = 2,
        )
        assertEquals(base, clock.now().getOrThrow().instant)
        assertEquals(500L, currentTime)
    }

    private fun clock(
        device: FakeDeviceTime,
        store: MemoryStore,
        readings: List<Instant>,
    ) = TrustedClock(
        sources = readings.map { reading -> TimeSource { reading } },
        store = store,
        deviceTime = device,
        minimumSourceAgreement = 2,
    )

    private class MemoryStore : TimeAnchorStore {
        var anchor: TimeAnchor? = null
        override suspend fun load() = anchor
        override suspend fun save(anchor: TimeAnchor) { this.anchor = anchor }
    }

    private class FakeDeviceTime : DeviceTime {
        var elapsed: Duration = Duration.ZERO
        var boot = "boot-1"
        override fun monotonic() = elapsed
        override fun bootId() = boot
    }
}
