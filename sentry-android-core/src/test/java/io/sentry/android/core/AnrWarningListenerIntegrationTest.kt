package io.sentry.android.core

import android.app.ActivityManager
import android.app.AnrTypes
import android.app.AnrWarningResult
import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.sentry.Breadcrumb
import io.sentry.IScopes
import io.sentry.ISentryExecutorService
import io.sentry.SentryLevel
import io.sentry.internal.InternalServices
import io.sentry.test.DeferredExecutorService
import io.sentry.test.ImmediateExecutorService
import io.sentry.test.NonOverridableNoOpSentryExecutorService
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.function.Consumer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.check
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
class AnrWarningListenerIntegrationTest {
  private class Fixture {
    val scopes = mock<IScopes>()
    val options = SentryAndroidOptions()
    var executorService: ISentryExecutorService = ImmediateExecutorService()

    fun register(sut: AnrWarningListenerIntegration) {
      sut.register(
        scopes,
        options,
        InternalServices.builder().executorService(executorService).buildForTest(),
      )
    }
  }

  private val fixture = Fixture()

  /**
   * Robolectric has no shadow for registerAnrWarningListener and offers no way to deliver a
   * warning, so the ActivityManager itself is mocked. Everything around it is real: the mock is
   * injected into the Robolectric application context as the system service.
   */
  private fun getSutWithActivityManager(
    activityManager: ActivityManager,
    sdkVersion: Int = 37,
    executorService: ISentryExecutorService = ImmediateExecutorService(),
  ): AnrWarningListenerIntegration {
    val application = ApplicationProvider.getApplicationContext<Application>()
    shadowOf(application).setSystemService(Context.ACTIVITY_SERVICE, activityManager)
    val buildInfoProvider = mock<BuildInfoProvider>()
    whenever(buildInfoProvider.sdkInfoVersion).thenReturn(sdkVersion)
    fixture.executorService = executorService
    return AnrWarningListenerIntegration(application, buildInfoProvider)
  }

  private fun anrWarningResult(
    anrType: Int = AnrTypes.ANR_TYPE_BROADCAST_OF_INTENT,
    anrId: Int = 7,
    description: String? = "Broadcast of Intent { act=android.intent.action.SCREEN_ON }",
    timeoutMillis: Long = 10_000,
    consumedMillis: Long = 7_500,
  ): AnrWarningResult =
    mock<AnrWarningResult>().also {
      whenever(it.anrType).thenReturn(anrType)
      whenever(it.anrId).thenReturn(anrId)
      whenever(it.description).thenReturn(description)
      whenever(it.timeoutMillis).thenReturn(timeoutMillis)
      whenever(it.consumedMillis).thenReturn(consumedMillis)
    }

  @Test
  @Config(sdk = [37])
  fun `ANR warning listener adds a breadcrumb and is unregistered on close`() {
    val activityManager = mock<ActivityManager>()
    val sut = getSutWithActivityManager(activityManager)

    fixture.register(sut)

    val consumerCaptor = argumentCaptor<Consumer<AnrWarningResult>>()
    verify(activityManager).registerAnrWarningListener(any(), consumerCaptor.capture())

    consumerCaptor.firstValue.accept(anrWarningResult())

    verify(fixture.scopes)
      .addBreadcrumb(
        check<Breadcrumb> {
          assertEquals("system", it.type)
          assertEquals("app.anr", it.category)
          assertEquals(SentryLevel.WARNING, it.level)
          assertEquals("ANR warning", it.message)
          assertEquals("broadcast_of_intent", it.getData("anr_type"))
          assertEquals(7, it.getData("anr_id"))
          assertEquals(10_000L, it.getData("timeout_ms"))
          assertEquals(7_500L, it.getData("consumed_ms"))
          assertEquals(
            "Broadcast of Intent { act=android.intent.action.SCREEN_ON }",
            it.getData("description"),
          )
        },
      )

    sut.close()

    verify(activityManager).unregisterAnrWarningListener(consumerCaptor.firstValue)
  }

  @Test
  @Config(sdk = [37])
  fun `a listener left registered after close no longer adds breadcrumbs`() {
    val activityManager = mock<ActivityManager>()
    val executorService = DeferredExecutorService()
    val sut = getSutWithActivityManager(activityManager, executorService = executorService)

    fixture.register(sut)
    executorService.runAll()
    val consumerCaptor = argumentCaptor<Consumer<AnrWarningResult>>()
    verify(activityManager).registerAnrWarningListener(any(), consumerCaptor.capture())

    // The unregister task is never run, as when executor shutdown drops it.
    sut.close()
    consumerCaptor.firstValue.accept(anrWarningResult())

    verify(activityManager, never()).unregisterAnrWarningListener(any())
    verify(fixture.scopes, never()).addBreadcrumb(any<Breadcrumb>())
  }

  @Test
  @Config(sdk = [37])
  fun `unknown ANR types are reported verbatim instead of being dropped`() {
    val activityManager = mock<ActivityManager>()
    val sut = getSutWithActivityManager(activityManager)

    fixture.register(sut)

    val consumerCaptor = argumentCaptor<Consumer<AnrWarningResult>>()
    verify(activityManager).registerAnrWarningListener(any(), consumerCaptor.capture())
    consumerCaptor.firstValue.accept(anrWarningResult(anrType = 42))

    verify(fixture.scopes)
      .addBreadcrumb(check<Breadcrumb> { assertEquals("unknown (42)", it.getData("anr_type")) })
  }

  @Test
  @Config(sdk = [37])
  fun `ANR warning listener is not registered when ANR warning breadcrumbs are disabled`() {
    val activityManager = mock<ActivityManager>()
    val sut = getSutWithActivityManager(activityManager)
    fixture.options.isEnableAnrWarningBreadcrumbs = false

    fixture.register(sut)

    verify(activityManager, never()).registerAnrWarningListener(any(), any())
  }

  @Test
  @Config(sdk = [37])
  fun `ANR warning listener is not registered below API 37`() {
    val activityManager = mock<ActivityManager>()
    val sut = getSutWithActivityManager(activityManager, sdkVersion = 36)

    fixture.register(sut)

    verify(activityManager, never()).registerAnrWarningListener(any(), any())
  }

  @Test
  @Config(sdk = [37])
  fun `a failure to register the ANR warning listener is not unregistered on close`() {
    val activityManager = mock<ActivityManager>()
    whenever(activityManager.registerAnrWarningListener(any(), any()))
      .thenThrow(RuntimeException("binder died"))
    val sut = getSutWithActivityManager(activityManager)

    fixture.register(sut)
    sut.close()

    verify(activityManager, never()).unregisterAnrWarningListener(any())
  }

  @Test
  @Config(sdk = [37])
  fun `closing twice unregisters the ANR warning listener only once`() {
    val activityManager = mock<ActivityManager>()
    val sut = getSutWithActivityManager(activityManager)

    fixture.register(sut)
    sut.close()
    sut.close()

    verify(activityManager, times(1)).unregisterAnrWarningListener(any())
  }

  @Test
  fun `ANR type names are mapped`() {
    assertEquals("other", AnrWarningListenerIntegration.getAnrTypeName(AnrTypes.ANR_TYPE_OTHER))
    assertEquals(
      "input_dispatch_no_focused_window",
      AnrWarningListenerIntegration.getAnrTypeName(
        AnrTypes.ANR_TYPE_INPUT_DISPATCH_NO_FOCUSED_WINDOW,
      ),
    )
    assertEquals(
      "broadcast_of_intent",
      AnrWarningListenerIntegration.getAnrTypeName(AnrTypes.ANR_TYPE_BROADCAST_OF_INTENT),
    )
    assertEquals(
      "start_foreground_service",
      AnrWarningListenerIntegration.getAnrTypeName(AnrTypes.ANR_TYPE_START_FOREGROUND_SERVICE),
    )
    assertEquals(
      "execute_service",
      AnrWarningListenerIntegration.getAnrTypeName(AnrTypes.ANR_TYPE_EXECUTE_SERVICE),
    )
    assertEquals(
      "content_provider_not_responding",
      AnrWarningListenerIntegration.getAnrTypeName(
        AnrTypes.ANR_TYPE_CONTENT_PROVIDER_NOT_RESPONDING,
      ),
    )
    assertEquals(
      "app_triggered",
      AnrWarningListenerIntegration.getAnrTypeName(AnrTypes.ANR_TYPE_APP_TRIGGERED),
    )
    assertEquals(
      "foreground_short_service_timeout",
      AnrWarningListenerIntegration.getAnrTypeName(
        AnrTypes.ANR_TYPE_FOREGROUND_SHORT_SERVICE_TIMEOUT,
      ),
    )
    assertEquals(
      "job_service_start",
      AnrWarningListenerIntegration.getAnrTypeName(AnrTypes.ANR_TYPE_JOB_SERVICE_START),
    )
    assertEquals(
      "application_start",
      AnrWarningListenerIntegration.getAnrTypeName(AnrTypes.ANR_TYPE_APPLICATION_START),
    )
    assertEquals("unknown (42)", AnrWarningListenerIntegration.getAnrTypeName(42))
  }

  @Test
  @Config(sdk = [37])
  fun `the binder calls run on the executor service, not on the calling thread`() {
    val activityManager = mock<ActivityManager>()
    val executorService = DeferredExecutorService()
    val sut = getSutWithActivityManager(activityManager, executorService = executorService)

    fixture.register(sut)
    verify(activityManager, never()).registerAnrWarningListener(any(), any())

    executorService.runAll()
    verify(activityManager).registerAnrWarningListener(any(), any())

    sut.close()
    verify(activityManager, never()).unregisterAnrWarningListener(any())

    executorService.runAll()
    verify(activityManager).unregisterAnrWarningListener(any())
  }

  @Test
  @Config(sdk = [37])
  fun `a register task still queued when close runs does not register the listener`() {
    val activityManager = mock<ActivityManager>()
    val executorService = DeferredExecutorService()
    val sut = getSutWithActivityManager(activityManager, executorService = executorService)

    fixture.register(sut)
    sut.close()
    executorService.runAll()

    verify(activityManager, never()).registerAnrWarningListener(any(), any())
    verify(activityManager, never()).unregisterAnrWarningListener(any())
  }

  @Test
  @Config(sdk = [37])
  fun `close does not wait for a running registration, which then unregisters the listener`() {
    val activityManager = mock<ActivityManager>()
    val sut = getSutWithActivityManager(activityManager)
    var closeReturned = false
    whenever(activityManager.registerAnrWarningListener(any(), any())).then {
      val closingThread = Thread { sut.close() }
      closingThread.start()
      closingThread.join(5_000)
      closeReturned = !closingThread.isAlive
      null
    }

    fixture.register(sut)

    assertTrue(closeReturned)
    val consumer = argumentCaptor<Consumer<AnrWarningResult>>()
    verify(activityManager).registerAnrWarningListener(any(), consumer.capture())
    verify(activityManager).unregisterAnrWarningListener(consumer.firstValue)
  }

  @Test
  @Config(sdk = [37])
  fun `ANR warning listener is registered when the Context has no application context`() {
    val activityManager = mock<ActivityManager>()
    val context = mock<Context>()
    whenever(context.getSystemService(Context.ACTIVITY_SERVICE)).thenReturn(activityManager)
    val buildInfoProvider = mock<BuildInfoProvider>()
    whenever(buildInfoProvider.sdkInfoVersion).thenReturn(37)
    fixture.executorService = ImmediateExecutorService()
    val sut = AnrWarningListenerIntegration(context, buildInfoProvider)

    fixture.register(sut)

    verify(activityManager).registerAnrWarningListener(any(), any())
  }

  @Test
  @Config(sdk = [37])
  fun `a dropped register task leaves the listener uninstalled`() {
    val activityManager = mock<ActivityManager>()
    val sut =
      getSutWithActivityManager(
        activityManager,
        executorService = NonOverridableNoOpSentryExecutorService(),
      )

    fixture.register(sut)

    verify(activityManager, never()).registerAnrWarningListener(any(), any())
  }

  @Test
  @Config(sdk = [37])
  fun `close unregisters inline when the executor service drops the task`() {
    val activityManager = mock<ActivityManager>()
    val executorService = mock<ISentryExecutorService>()
    whenever(executorService.submit(any<Runnable>())).thenAnswer {
      (it.arguments[0] as Runnable).run()
      mock<Future<*>>()
    }
    val sut = getSutWithActivityManager(activityManager, executorService = executorService)

    fixture.register(sut)
    verify(activityManager).registerAnrWarningListener(any(), any())

    // The executor is typically already shut down by the time integrations are closed, and a shut
    // down executor reports the task as cancelled.
    whenever(executorService.submit(any<Runnable>())).thenAnswer {
      FutureTask<Void?> { null }.apply { cancel(false) }
    }
    sut.close()

    verify(activityManager).unregisterAnrWarningListener(any())
  }
}
