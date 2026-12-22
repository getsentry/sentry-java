package io.sentry.android.core

import com.google.common.truth.Truth.assertThat
import io.sentry.ITransactionProfiler
import io.sentry.NoOpTransactionProfiler
import io.sentry.protocol.DebugImage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.mockito.kotlin.mock

class SentryAndroidOptionsTest {
  @Test
  fun `init should raise maxCacheItems to 100 and keep maxQueueSize at 30`() {
    val sentryOptions = SentryAndroidOptions()

    assertEquals(100, sentryOptions.maxCacheItems)
    assertEquals(30, sentryOptions.maxQueueSize)
  }

  @Test
  fun `init should set clientName`() {
    val sentryOptions = SentryAndroidOptions()

    val clientName = "${BuildConfig.SENTRY_ANDROID_SDK_NAME}/${BuildConfig.VERSION_NAME}"

    assertEquals(clientName, sentryOptions.sentryClientName)
  }

  @Test
  fun `init should set SdkVersion`() {
    val sentryOptions = SentryAndroidOptions()
    assertNotNull(sentryOptions.sdkVersion)
    val sdkVersion = sentryOptions.sdkVersion!!

    assertEquals(BuildConfig.SENTRY_ANDROID_SDK_NAME, sdkVersion.name)
    assertEquals(BuildConfig.VERSION_NAME, sdkVersion.version)

    assertTrue(
      sdkVersion.packageSet.any {
        it.name == "maven:io.sentry:sentry-android-core" && it.version == BuildConfig.VERSION_NAME
      },
    )

    assertTrue(
      sdkVersion.packageSet.any {
        it.name == "maven:io.sentry:sentry" && it.version == BuildConfig.VERSION_NAME
      },
    )
  }

  @Test
  fun `init should set NoOpDebugImagesLoader`() {
    val sentryOptions = SentryAndroidOptions()
    assertEquals(NoOpDebugImagesLoader.getInstance(), sentryOptions.debugImagesLoader)
  }

  @Test
  fun `set debugImagesLoader accepts non null value`() {
    val sentryOptions =
      SentryAndroidOptions().apply { debugImagesLoader = CustomDebugImagesLoader() }
    assertNotNull(sentryOptions.debugImagesLoader)
  }

  @Test
  fun `init should set NoOpTransactionProfiler`() {
    val sentryOptions = SentryAndroidOptions()
    assertEquals(NoOpTransactionProfiler.getInstance(), sentryOptions.transactionProfiler)
  }

  @Test
  fun `set transactionProfiler accepts non null value`() {
    val profiler = mock<ITransactionProfiler>()
    val sentryOptions = SentryAndroidOptions().apply { setTransactionProfiler(profiler) }
    assertEquals(profiler, sentryOptions.transactionProfiler)
  }

  @Test
  fun `set transactionProfiler to null is ignored`() {
    val sentryOptions = SentryAndroidOptions().apply { setTransactionProfiler(null) }
    assertEquals(NoOpTransactionProfiler.getInstance(), sentryOptions.transactionProfiler)
  }

  @Test
  fun `set transactionProfiler multiple times is ignored`() {
    val profiler = mock<ITransactionProfiler>()
    val sentryOptions =
      SentryAndroidOptions().apply {
        setTransactionProfiler(profiler)
        setTransactionProfiler(mock())
      }
    assertEquals(profiler, sentryOptions.transactionProfiler)
  }

  @Test
  fun `enable scope sync by default for Android`() {
    val sentryOptions = SentryAndroidOptions()

    assertTrue(sentryOptions.isEnableScopeSync)
  }

  @Test
  fun `Timber log capture is disabled by default`() {
    val sentryOptions = SentryAndroidOptions()

    assertFalse(sentryOptions.timberLogCaptureEnabled)
  }

  @Test
  fun `Timber log capture can be enabled`() {
    val sentryOptions = SentryAndroidOptions()
    sentryOptions.timberLogCaptureEnabled = true

    assertTrue(sentryOptions.timberLogCaptureEnabled)
  }

  @Test
  fun `Logcat log capture is disabled by default`() {
    assertThat(SentryAndroidOptions().logcatLogCaptureEnabled).isFalse()
  }

  @Test
  fun `Logcat log capture can be enabled`() {
    val sentryOptions = SentryAndroidOptions()
    sentryOptions.logcatLogCaptureEnabled = true

    assertThat(sentryOptions.logcatLogCaptureEnabled).isTrue()
  }

  @Test
  fun `attach screenshots disabled by default for Android`() {
    val sentryOptions = SentryAndroidOptions()

    assertFalse(sentryOptions.isAttachScreenshot)
  }

  @Test
  fun `user interaction tracing disabled by default for Android`() {
    val sentryOptions = SentryAndroidOptions()

    assertFalse(sentryOptions.isEnableUserInteractionTracing)
  }

  @Test
  fun `attach view hierarchy is disabled by default for Android`() {
    val sentryOptions = SentryAndroidOptions()

    assertFalse(sentryOptions.isAttachViewHierarchy)
  }

  @Test
  fun `native sdk name is null by default`() {
    val sentryOptions = SentryAndroidOptions()
    assertNull(sentryOptions.nativeSdkName)
  }

  @Test
  fun `native sdk name can be properly set`() {
    val sentryOptions = SentryAndroidOptions()
    sentryOptions.nativeSdkName = "test_ndk_name"
    assertEquals("test_ndk_name", sentryOptions.nativeSdkName)
  }

  @Test
  fun `native sdk name can be properly set to null`() {
    val sentryOptions = SentryAndroidOptions()
    sentryOptions.nativeSdkName = "test_ndk_name"
    sentryOptions.nativeSdkName = null
    assertNull(sentryOptions.nativeSdkName)
  }

  @Test
  fun `enableScopeSync can be properly disabled`() {
    val options = SentryAndroidOptions()
    options.isEnableScopeSync = false

    assertFalse(options.isEnableScopeSync)
  }

  @Test
  fun `standalone app start tracing is enabled by default`() {
    val sentryOptions = SentryAndroidOptions()
    assertTrue(sentryOptions.isEnableStandaloneAppStartTracing)
  }

  fun `when options is initialized, enableScopeSync is enabled by default`() {
    assertTrue(SentryAndroidOptions().isEnableScopeSync)
  }

  @Test
  fun `ndk handler option defaults to default strategy`() {
    val sentryOptions = SentryAndroidOptions()
    assertEquals(
      NdkHandlerStrategy.SENTRY_HANDLER_STRATEGY_DEFAULT.value,
      sentryOptions.ndkHandlerStrategy,
    )
  }

  @Test
  fun `ndk handler strategy option can be changed`() {
    val sentryOptions = SentryAndroidOptions()
    sentryOptions.setNativeHandlerStrategy(
      NdkHandlerStrategy.SENTRY_HANDLER_STRATEGY_CHAIN_AT_START,
    )
    assertEquals(
      NdkHandlerStrategy.SENTRY_HANDLER_STRATEGY_CHAIN_AT_START.value,
      sentryOptions.ndkHandlerStrategy,
    )
  }

  @Test
  fun `ANR warning breadcrumbs are enabled by default`() {
    assertTrue(SentryAndroidOptions().isEnableAnrWarningBreadcrumbs)
  }

  @Test
  fun `enableAllAutoBreadcrumbs also switches ANR warning breadcrumbs`() {
    val sentryOptions = SentryAndroidOptions()

    sentryOptions.enableAllAutoBreadcrumbs(false)
    assertFalse(sentryOptions.isEnableAnrWarningBreadcrumbs)

    sentryOptions.enableAllAutoBreadcrumbs(true)
    assertTrue(sentryOptions.isEnableAnrWarningBreadcrumbs)
  }

  @Test
  fun `system event breadcrumbs extras disabled by default`() {
    val sentryOptions = SentryAndroidOptions()

    assertFalse(sentryOptions.isEnableSystemEventBreadcrumbsExtras)
  }

  @Test
  fun `system event breadcrumbs extras can be enabled`() {
    val sentryOptions = SentryAndroidOptions()
    sentryOptions.isEnableSystemEventBreadcrumbsExtras = true
    assertTrue(sentryOptions.isEnableSystemEventBreadcrumbsExtras)
  }

  @Test
  fun `anr profiling sample rate is null by default`() {
    val sentryOptions = SentryAndroidOptions()

    assertNull(sentryOptions.anrProfilingSampleRate)
    assertFalse(sentryOptions.isAnrProfilingEnabled)
  }

  @Test
  fun `anr profiling can be enabled via sample rate`() {
    val sentryOptions = SentryAndroidOptions()
    sentryOptions.anrProfilingSampleRate = 1.0
    assertEquals(1.0, sentryOptions.anrProfilingSampleRate)
    assertTrue(sentryOptions.isAnrProfilingEnabled)
  }

  @Test
  fun `anr profiling can be disabled via null sample rate`() {
    val sentryOptions = SentryAndroidOptions()
    sentryOptions.anrProfilingSampleRate = 1.0
    sentryOptions.anrProfilingSampleRate = null
    assertNull(sentryOptions.anrProfilingSampleRate)
    assertFalse(sentryOptions.isAnrProfilingEnabled)
  }

  @Test
  fun `anr profiling is disabled when sample rate is zero`() {
    val sentryOptions = SentryAndroidOptions()
    sentryOptions.anrProfilingSampleRate = 0.0
    assertFalse(sentryOptions.isAnrProfilingEnabled)
  }

  @Test(expected = IllegalArgumentException::class)
  fun `anr profiling rejects invalid sample rate`() {
    val sentryOptions = SentryAndroidOptions()
    sentryOptions.anrProfilingSampleRate = 2.0
  }

  @Test
  fun `non fatal anr defaults`() {
    val sentryOptions = SentryAndroidOptions()

    assertNull(sentryOptions.nonFatalAnrSampleRate)
    assertEquals(700L, sentryOptions.nonFatalAnrThresholdMs)
  }

  @Test(expected = IllegalArgumentException::class)
  fun `non fatal anr rejects invalid sample rate`() {
    SentryAndroidOptions().nonFatalAnrSampleRate = -0.1
  }

  @Test
  fun `non fatal anr ignores a negative threshold`() {
    val sentryOptions = SentryAndroidOptions()
    sentryOptions.nonFatalAnrThresholdMs = 1_500

    sentryOptions.nonFatalAnrThresholdMs = -1

    assertEquals(1_500L, sentryOptions.nonFatalAnrThresholdMs)
  }

  @Test
  fun `app hang tracking is disabled by default with a 5s timeout`() {
    val sentryOptions = SentryAndroidOptions()
    assertFalse(sentryOptions.isEnableNdkAppHangTracking)
    assertEquals(5000L, sentryOptions.ndkAppHangTimeoutIntervalMillis)
  }

  @Test
  fun `tombstone merge time threshold defaults to 5s and is configurable`() {
    val sentryOptions = SentryAndroidOptions()
    assertEquals(5000L, sentryOptions.tombstoneMergeTimeThresholdMillis)

    sentryOptions.tombstoneMergeTimeThresholdMillis = 10000L
    assertEquals(10000L, sentryOptions.tombstoneMergeTimeThresholdMillis)
  }

  @Test
  fun `webView tracing allowed hosts are empty by default and copied when set`() {
    val sentryOptions = SentryAndroidOptions()
    assertTrue(sentryOptions.webViewTracing.allowedHosts.isEmpty())

    val hosts = mutableListOf("example.com")
    sentryOptions.webViewTracing.allowedHosts = hosts
    hosts.add("other.com")

    assertEquals(listOf("example.com"), sentryOptions.webViewTracing.allowedHosts)
  }

  private class CustomDebugImagesLoader : IDebugImagesLoader {
    override fun loadDebugImages(): List<DebugImage>? = null

    override fun loadDebugImagesForAddresses(addresses: Set<String>?): Set<DebugImage>? = null

    override fun clearDebugImages() {}
  }
}
