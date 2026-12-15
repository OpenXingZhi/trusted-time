# XingZhi Trusted Time

Rollback-resistant trusted time for JVM and Android applications.

```kotlin
val clock = TrustedClock(
    sources = listOf(
        HttpsDateTimeSource(URI("https://www.baidu.com/")),
        HttpsDateTimeSource(URI("https://www.qq.com/")),
        HttpsDateTimeSource(URI("https://www.aliyun.com/")),
    ),
    store = applicationTimeAnchorStore,
    deviceTime = androidDeviceTime,
)

val trustedNow = clock.now().getOrThrow().instant
val health = clock.status.value // cache/network origin, agreement count, or last failure
```

The module requires agreement from independent TLS-authenticated sources, stores a trusted anchor, and advances it with a monotonic clock. Cached anchors are rejected after reboot, monotonic rollback, or expiry. It never treats the user-editable wall clock as trusted time. Coroutine cancellation propagates normally, and `TrustedTimeProvider` is the small seam for application and test adapters.

Since 1.2.0 the clock can finish as soon as a group within the configured skew meets both the minimum agreement and a strict majority of configured sources. With three endpoints and the default minimum of two, two agreeing replies are enough. A disagreement waits for the third. The median and agreement count reflect the accepted replies, so a later reply can no longer shift that reading. Without an early majority, the original full-set consensus rule applies. HTTPS requests that are no longer needed are cancelled. Connection and read timeouts apply separately.

Applications provide small storage and platform-clock adapters. The library contains no Android, database, DI, or license-policy dependency.
