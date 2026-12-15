package com.xingzhi.trustedtime

import java.time.Duration
import java.time.Instant
import kotlin.math.absoluteValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Supplies rollback-resistant time from a short-lived authenticated anchor.
 *
 * Cached time advances only with the platform monotonic clock. A reboot invalidates the anchor,
 * forcing an authenticated refresh instead of falling back to the editable wall clock.
 */
class TrustedClock(
    private val sources: List<TimeSource>,
    private val store: TimeAnchorStore,
    private val deviceTime: DeviceTime,
    private val maxAnchorAge: Duration = Duration.ofDays(1),
    private val maxSourceSkew: Duration = Duration.ofSeconds(10),
    private val minimumSourceAgreement: Int = 2,
) : TrustedTimeProvider {
    private val mutex = Mutex()
    private val _status = MutableStateFlow<TrustedTimeStatus>(TrustedTimeStatus.Idle)
    val status = _status.asStateFlow()

    init {
        require(sources.isNotEmpty()) { "At least one trusted time source is required." }
        require(minimumSourceAgreement in 1..sources.size) {
            "minimumSourceAgreement must be between 1 and the number of sources."
        }
        require(!maxAnchorAge.isNegative && !maxAnchorAge.isZero)
        require(!maxSourceSkew.isNegative)
    }

    /** Returns a valid cached reading or refreshes it from authenticated sources. */
    override suspend fun now(): Result<TrustedTime> = mutex.withLock {
        resultOf {
            cachedNow(store.load())?.also { time ->
                _status.value = TrustedTimeStatus.Available(time, fromCache = true, agreeingSources = 0)
            } ?: refreshInternal()
        }
    }

    /** Forces remote synchronization and atomically replaces the persisted anchor. */
    override suspend fun refresh(): Result<TrustedTime> = mutex.withLock {
        resultOf { refreshInternal() }
    }

    private fun cachedNow(anchor: TimeAnchor?): TrustedTime? {
        if (anchor == null || anchor.bootId != deviceTime.bootId()) return null
        val elapsed = deviceTime.monotonic() - anchor.monotonicMark
        if (elapsed.isNegative || elapsed > maxAnchorAge) return null
        return TrustedTime(anchor.trustedInstant.plus(elapsed))
    }

    private suspend fun refreshInternal(): TrustedTime {
        _status.value = TrustedTimeStatus.Synchronizing
        val before = deviceTime.monotonic()
        val consensus = collectConsensus()
        val after = deviceTime.monotonic()
        if (after < before) throw TrustedTimeException.RefreshRequired
        val trustedInstant = consensus.sorted()[consensus.size / 2]
            .plus((after - before).dividedBy(2))
        val anchor = TimeAnchor(
            trustedInstant = trustedInstant,
            bootId = deviceTime.bootId(),
            monotonicMark = after,
        )
        store.save(anchor)
        return TrustedTime(trustedInstant).also { time ->
            _status.value = TrustedTimeStatus.Available(
                time = time,
                fromCache = false,
                agreeingSources = consensus.size,
            )
        }
    }

    // The threshold alone may be a minority on clocks configured with more than three sources.
    // Only stop early for a strict majority. Otherwise keep the full-set selection and tie order.
    private suspend fun collectConsensus(): List<Instant> = coroutineScope {
        val replies = Channel<Pair<Int, Result<Instant>>>(sources.size)
        val requests = sources.mapIndexed { index, source ->
            launch {
                val reading = runCatching { source.now() }
                replies.trySend(index to reading)
            }
        }
        val readings = arrayOfNulls<Instant>(sources.size)
        val majority = maxOf(minimumSourceAgreement, sources.size / 2 + 1)
        repeat(sources.size) {
            val (index, result) = replies.receive()
            result.exceptionOrNull()?.rethrowCancellation()
            readings[index] = result.getOrNull()
            val successful = readings.filterNotNull()
            if (successful.size >= majority && it < sources.lastIndex) {
                val consensus = largestConsensus(successful)
                if (consensus.size >= majority) {
                    requests.forEach { request -> request.cancel() }
                    return@coroutineScope consensus
                }
            }
        }
        val successful = readings.filterNotNull()
        if (successful.size < minimumSourceAgreement) {
            throw TrustedTimeException.SourceFailed(
                IllegalStateException("Only ${successful.size} trusted time source(s) succeeded."),
            )
        }
        val consensus = largestConsensus(successful)
        if (consensus.size < minimumSourceAgreement) throw TrustedTimeException.SourcesDisagree
        consensus
    }

    private fun largestConsensus(readings: List<Instant>): List<Instant> = readings
        .map { candidate ->
            readings.filter { reading ->
                Duration.between(candidate, reading).toMillis().absoluteValue <= maxSourceSkew.toMillis()
            }
        }
        .maxByOrNull(List<Instant>::size)
        .orEmpty()

    private suspend inline fun <T> resultOf(crossinline block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (error: Throwable) {
        error.rethrowCancellation()
        _status.value = TrustedTimeStatus.Unavailable(error)
        Result.failure(error)
    }

    private fun Throwable.rethrowCancellation() {
        if (this is CancellationException) throw this
    }
}
