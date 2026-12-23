package io.sentry

import com.google.common.truth.Truth.assertThat
import io.sentry.SentryFeedbackOptions.IFormHandler
import io.sentry.SentryOptions.ProfilesSamplerCallback
import io.sentry.SentryOptions.TracesSamplerCallback
import io.sentry.backpressure.BackpressureMonitor
import io.sentry.backpressure.IBackpressureMonitor
import io.sentry.backpressure.NoOpBackpressureMonitor
import io.sentry.cache.EnvelopeCache
import io.sentry.cache.IEnvelopeCache
import io.sentry.cache.PersistingScopeObserver
import io.sentry.internal.InternalIntegration
import io.sentry.internal.InternalServices
import io.sentry.internal.debugmeta.IDebugMetaLoader
import io.sentry.internal.debugmeta.ResourcesDebugMetaLoader
import io.sentry.internal.modules.CompositeModulesLoader
import io.sentry.internal.modules.IModulesLoader
import io.sentry.internal.modules.NoOpModulesLoader
import io.sentry.profiling.ContinuousProfilerStub
import io.sentry.protocol.Feedback
import io.sentry.protocol.SdkVersion
import io.sentry.protocol.SentryId
import io.sentry.protocol.SentryThread
import io.sentry.test.DeferredExecutorService
import io.sentry.test.ImmediateExecutorService
import io.sentry.test.NonOverridableNoOpSentryExecutorService
import io.sentry.test.applyTestOptions
import io.sentry.test.createSentryClientMock
import io.sentry.test.initForTest
import io.sentry.test.injectForField
import io.sentry.transport.ITransport
import io.sentry.util.PlatformTestManipulator
import io.sentry.util.thread.IThreadChecker
import io.sentry.util.thread.ThreadChecker
import java.io.Closeable
import java.io.File
import java.io.FileReader
import java.nio.file.Files
import java.util.Properties
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.awaitility.kotlin.await
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argThat
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.check
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.same
import org.mockito.kotlin.spy
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class SentryTest {
  private val dsn = "http://key@localhost/proj"

  @get:Rule val tmpDir = TemporaryFolder()

  @BeforeTest
  @AfterTest
  fun beforeTest() {
    Sentry.close()
    SentryCrashLastRunState.getInstance().reset()
  }

  @Test
  fun `init multiple times calls scopes close with isRestarting true`() {
    val scopes = mock<IScopes>()
    initForTest { it.dsn = dsn }
    Sentry.setCurrentScopes(scopes)
    initForTest { it.dsn = dsn }
    verify(scopes).close(eq(true))
  }

  @Test
  fun `init multiple times calls close on previous options not new`() {
    val profiler1 = mock<ITransactionProfiler>()
    val profiler2 = mock<ITransactionProfiler>()
    initForTest {
      it.dsn = dsn
      it.setTransactionProfiler(profiler1)
    }
    verify(profiler1, never()).close()

    initForTest {
      it.dsn = dsn
      it.setTransactionProfiler(profiler2)
    }
    verify(profiler2, never()).close()
    verify(profiler1).close()

    Sentry.close()
    verify(profiler2).close()
  }

  @Test
  fun `init multiple times calls close on previous integrations not new`() {
    val integration1 = mock<CloseableIntegration>()
    val integration2 = mock<CloseableIntegration>()
    initForTest {
      it.dsn = dsn
      it.addIntegration(integration1)
    }
    verify(integration1, never()).close()

    initForTest {
      it.dsn = dsn
      it.addIntegration(integration2)
    }
    verify(integration2, never()).close()
    verify(integration1).close()

    Sentry.close()
    verify(integration2).close()
  }

  @Test
  fun `if a single integration crashes, the SDK and other integrations are still initialized`() {
    val goodIntegrationInitialized = AtomicBoolean(false)
    val goodIntegration = Integration { scopes, options ->
      // no-op
      goodIntegrationInitialized.set(true)
    }

    val badIntegration = Integration { scopes, options ->
      throw IllegalStateException("bad integration")
    }

    initForTest {
      it.dsn = dsn
      it.integrations.clear()
      it.integrations.add(badIntegration)
      it.integrations.add(goodIntegration)
    }

    assertTrue(Sentry.isEnabled())
    assertTrue(goodIntegrationInitialized.get())
  }

  @Test
  fun `init hands the internal services only to an InternalIntegration`() {
    val internalIntegration = mock<InternalIntegration>()
    val integration = mock<Integration>()

    initForTest {
      it.dsn = dsn
      it.addIntegration(internalIntegration)
      it.addIntegration(integration)
    }

    val services = assertNotNull(InternalServices.getCurrent())
    verify(internalIntegration).register(any(), any(), eq(services))
    verify(internalIntegration, never()).register(any(), any())
    verify(integration).register(any(), any())
  }

  @Test
  fun `the current internal services are set by init and cleared by close`() {
    assertNull(InternalServices.getCurrent())

    initForTest { it.dsn = dsn }
    val services = assertNotNull(InternalServices.getCurrent())
    assertSame(Sentry.getCurrentScopes().options.executorService, services.executorService)
    assertSame(
      Sentry.getCurrentScopes().options.timerExecutorService,
      services.timerExecutorService,
    )

    Sentry.close()
    assertNull(InternalServices.getCurrent())
  }

  @Test
  fun `close shuts down the internal services' executor`() {
    val executor = mock<ISentryExecutorService>()
    initForTest {
      it.dsn = dsn
      it.executorService = executor
    }

    Sentry.close()

    verify(executor).close(any())
  }

  @Test
  fun `close shuts down an executor injected through the internal services`() {
    val executor = mock<ISentryExecutorService>()
    Sentry.init(
      OptionsContainer.create(SentryOptions::class.java),
      { options: SentryOptions ->
        applyTestOptions(options)
        options.dsn = dsn
      },
      InternalServices.builder().executorService(executor),
      false,
    )

    Sentry.close()

    verify(executor).close(any())
  }

  @Test
  fun `re-init shuts down the previous internal services' executor`() {
    val previous = spy(ImmediateExecutorService())
    initForTest {
      it.dsn = dsn
      it.executorService = previous
    }

    initForTest { it.dsn = dsn }

    verify(previous).close(any())
  }

  @Test
  fun `re-init with reused options does not reuse the executor it is closing`() {
    // holds back the queued shutdown, as an executor still busy with earlier work would
    val previous = DeferredExecutorService()
    val options =
      SentryOptions().also {
        it.dsn = dsn
        it.executorService = previous
      }
    initForTest(options)

    initForTest(options)

    assertThat(options.executorService).isNotSameInstanceAs(previous)
    assertThat(InternalServices.getCurrent()?.executorService)
      .isSameInstanceAs(options.executorService)
  }

  @Test
  fun `close through a fork made before a re-init shuts down the current executor`() {
    initForTest { it.dsn = dsn }
    val stale = Sentry.forkedScopes("stale")
    val current = mock<ISentryExecutorService>()
    initForTest {
      it.dsn = dsn
      it.executorService = current
    }
    // a thread that forked before the re-init still holds that fork
    Sentry.setCurrentScopes(stale)

    Sentry.close()

    verify(current).close(any())
  }

  interface CloseableIntegration : Integration, Closeable

  @Test
  fun `global client is enabled after restart`() {
    val scopes = mock<IScopes>()
    whenever(scopes.close()).then { Sentry.getGlobalScope().client.close() }
    whenever(scopes.close(anyOrNull())).then { Sentry.getGlobalScope().client.close() }

    initForTest { it.dsn = dsn }
    Sentry.setCurrentScopes(scopes)
    initForTest { it.dsn = dsn }
    verify(scopes).close(eq(true))
    assertTrue(Sentry.getGlobalScope().client.isEnabled)
  }

  @Test
  fun `global client is disabled after close`() {
    val scopes = mock<IScopes>()
    whenever(scopes.close()).then { Sentry.getGlobalScope().client.close() }
    whenever(scopes.close(anyOrNull())).then { Sentry.getGlobalScope().client.close() }

    initForTest { it.dsn = dsn }
    Sentry.setCurrentScopes(scopes)
    Sentry.close()
    verify(scopes).close(eq(false))
    assertFalse(Sentry.getGlobalScope().client.isEnabled)
  }

  @Test
  fun `init persists pre-init global scope environment`() {
    val options =
      SentryOptions().apply {
        dsn = this@SentryTest.dsn
        cacheDirPath = getTempPath()
        executorService = ImmediateExecutorService()
        addScopeObserver(PersistingScopeObserver(this))
      }
    Sentry.getGlobalScope().environment = "pre-init-environment"

    try {
      initForTest(options)

      assertEquals(
        "pre-init-environment",
        PersistingScopeObserver(options)
          .read(options, PersistingScopeObserver.ENVIRONMENT_FILENAME, String::class.java),
      )
    } finally {
      Sentry.close()
      Sentry.getGlobalScope().replaceOptions(SentryOptions.empty())
      Sentry.getGlobalScope().environment = null
    }
  }

  @Test
  fun `manual Logs and Metrics reach transport when automatic collection is disabled`() {
    val transport = mock<ITransport>()
    val transportFactory = mock<ITransportFactory>()
    whenever(transportFactory.create(any(), any())).thenReturn(transport)
    initForTest {
      it.dsn = dsn
      it.logs.isEnabled = false
      it.metrics.isEnabled = false
      it.setTransportFactory(transportFactory)
      it.shutdownTimeoutMillis = 5_000
    }

    Sentry.logger().info("manual log")
    Sentry.metrics().count("manual metric")
    Sentry.flush(5_000)

    val envelopes = argumentCaptor<SentryEnvelope>()
    verify(transport, atLeastOnce()).send(envelopes.capture())
    val itemTypes =
      envelopes.allValues.flatMap { envelope -> envelope.items.map { it.header.type } }
    assertThat(itemTypes).containsAtLeast(SentryItemType.Log, SentryItemType.TraceMetric)
  }

  @Test
  fun `close calls scopes close with isRestarting false`() {
    val scopes = mock<IScopes>()
    initForTest { it.dsn = dsn }
    Sentry.setCurrentScopes(scopes)
    Sentry.close()
    verify(scopes).close(eq(false))
  }

  @Test
  fun `outboxPath is not created during initialization`() {
    var sentryOptions: SentryOptions? = null
    initForTest {
      it.dsn = dsn
      it.cacheDirPath = getTempPath()
      sentryOptions = it
    }

    // The outbox dir is created lazily by its consumers (file observer, native SDK), not at init.
    val file = File(sentryOptions!!.outboxPath!!)
    assertFalse(file.exists())
  }

  @Test
  fun `cacheDirPath is not created during initialization`() {
    var sentryOptions: SentryOptions? = null
    initForTest {
      it.dsn = dsn
      it.cacheDirPath = getTempPath()
      sentryOptions = it
    }

    // The cache dir is created lazily on the first envelope store, not at init.
    val file = File(sentryOptions!!.cacheDirPath!!)
    assertFalse(file.exists())
  }

  @Test
  fun `cacheDirPathWithoutDsn is not created during initialization`() {
    var sentryOptions: SentryOptions? = null
    initForTest {
      it.dsn = dsn
      it.cacheDirPath = getTempPath()
      sentryOptions = it
    }

    val cacheDirPathWithoutDsn = sentryOptions!!.cacheDirPathWithoutDsn!!
    val file = File(cacheDirPathWithoutDsn)
    assertFalse(file.exists())
  }

  @Test
  fun `Init sets SystemOutLogger if logger is NoOp and debug is enabled`() {
    var sentryOptions: SentryOptions? = null
    initForTest {
      it.dsn = dsn
      it.cacheDirPath = getTempPath()
      sentryOptions = it
      it.setDebug(true)
    }

    assertTrue((sentryOptions!!.logger as DiagnosticLogger).logger is SystemOutLogger)
  }

  @Test
  fun `scope changes are isolated to a thread`() {
    initForTest { it.dsn = dsn }
    Sentry.configureScope { it.setTag("a", "a") }

    CompletableFuture.runAsync {
        Sentry.configureScope { it.setTag("b", "b") }

        Sentry.configureScope { assertEquals(setOf("a", "b"), it.tags.keys) }
      }
      .get()

    Sentry.configureScope { assertEquals(setOf("a"), it.tags.keys) }
  }

  @Test
  fun `warns about multiple Sentry initializations`() {
    val logger = mock<ILogger>()
    initForTest { it.dsn = dsn }
    initForTest {
      it.dsn = dsn
      it.setDebug(true)
      it.setLogger(logger)
    }
    verify(logger)
      .log(
        eq(SentryLevel.WARNING),
        eq("Sentry has been already initialized. Previous configuration will be overwritten."),
      )
  }

  @Test
  fun `warns about multiple Sentry initializations with string overload`() {
    val logger = mock<ILogger>()
    initForTest(dsn)
    initForTest {
      it.dsn = dsn
      it.setDebug(true)
      it.setLogger(logger)
    }
    verify(logger)
      .log(
        eq(SentryLevel.WARNING),
        eq("Sentry has been already initialized. Previous configuration will be overwritten."),
      )
  }

  @Test
  fun `initializes Sentry using external properties`() {
    // create a sentry.properties file in temporary folder
    val temporaryFolder = TemporaryFolder()
    temporaryFolder.create()
    val file = temporaryFolder.newFile("sentry.properties")
    file.writeText("dsn=http://key@localhost/proj")
    // set location of the sentry.properties file
    System.setProperty("sentry.properties.file", file.absolutePath)

    try {
      // initialize Sentry with empty DSN and enable loading properties from external sources
      initForTest { it.isEnableExternalConfiguration = true }
      assertTrue(ScopesAdapter.getInstance().isEnabled)
    } finally {
      temporaryFolder.delete()
    }
  }

  @Test
  fun `initializes Sentry with enabled=false, thus disabling Sentry even if dsn is set`() {
    initForTest {
      it.isEnabled = false
      it.dsn = "http://key@localhost/proj"
    }

    Sentry.setTag("none", "shouldNotExist")

    var value: String? = null
    Sentry.getCurrentScopes().configureScope { value = it.tags[value] }
    assertTrue(Sentry.getCurrentScopes().isNoOp)
    assertNull(value)
  }

  @Test
  fun `initializes Sentry with enabled=false, thus disabling Sentry even if dsn is null`() {
    initForTest { it.isEnabled = false }

    Sentry.setTag("none", "shouldNotExist")

    var value: String? = null
    Sentry.getCurrentScopes().configureScope { value = it.tags[value] }
    assertTrue(Sentry.getCurrentScopes().isNoOp)
    assertNull(value)
  }

  @Test
  fun `initializes Sentry with dsn = null, throwing IllegalArgumentException`() {
    val exception = assertThrows(java.lang.IllegalArgumentException::class.java) { initForTest() }
    assertEquals(
      "DSN is required. Use empty string or set enabled to false in SentryOptions to disable SDK.",
      exception.message,
    )
  }

  @Test
  fun `captureUserFeedback gets forwarded to client`() {
    initForTest { it.dsn = dsn }

    val client = createSentryClientMock()
    Sentry.getCurrentScopes().bindClient(client)

    val userFeedback = UserFeedback(SentryId.EMPTY_ID)
    Sentry.captureUserFeedback(userFeedback)

    verify(client).captureUserFeedback(argThat { eventId == userFeedback.eventId })
  }

  @Test
  fun `startTransaction sets operation and description`() {
    initForTest {
      it.dsn = dsn
      it.tracesSampleRate = 1.0
    }

    val transaction = Sentry.startTransaction("name", "op", "desc", TransactionOptions())
    assertEquals("name", transaction.name)
    assertEquals("op", transaction.operation)
    assertEquals("desc", transaction.description)
  }

  @Test
  fun `isCrashedLastRun returns true if crashedLastRun is set`() {
    initForTest { it.dsn = dsn }

    SentryCrashLastRunState.getInstance().setCrashedLastRun(true)

    assertTrue(Sentry.isCrashedLastRun()!!)
  }

  @Test
  fun `profilingTracesDirPath should be created and cleared at initialization when profiling is enabled`() {
    val tempPath = getTempPath()
    var sentryOptions: SentryOptions? = null
    initForTest {
      it.dsn = dsn
      it.profilesSampleRate = 1.0
      it.cacheDirPath = tempPath
      sentryOptions = it
    }

    assertTrue(File(sentryOptions?.profilingTracesDirPath!!).exists())
    assertTrue(File(sentryOptions?.profilingTracesDirPath!!).list()!!.isEmpty())
  }

  @Test
  fun `profilingTracesDirPath should be created and cleared at initialization when continuous profiling is enabled`() {
    val tempPath = getTempPath()
    var sentryOptions: SentryOptions? = null
    initForTest {
      it.dsn = dsn
      it.profileSessionSampleRate = 1.0
      it.cacheDirPath = tempPath
      sentryOptions = it
    }

    assertTrue(File(sentryOptions?.profilingTracesDirPath!!).exists())
    assertTrue(File(sentryOptions?.profilingTracesDirPath!!).list()!!.isEmpty())
  }

  @Test
  fun `profilingTracesDirPath should not be created when no profiling is enabled`() {
    val tempPath = getTempPath()
    var sentryOptions: SentryOptions? = null
    initForTest {
      it.dsn = dsn
      it.profileSessionSampleRate = 0.0
      it.cacheDirPath = tempPath
      sentryOptions = it
    }

    assertFalse(File(sentryOptions?.profilingTracesDirPath!!).exists())
  }

  @Test
  fun `only old profiles in profilingTracesDirPath should be cleared when profiling is enabled`() {
    val tempPath = getTempPath()
    val options =
      SentryOptions().also {
        it.dsn = dsn
        it.cacheDirPath = tempPath
      }
    val dir = File(options.profilingTracesDirPath!!)
    val oldProfile = File(dir, "oldProfile")
    val newProfile = File(dir, "newProfile")

    // Create all files
    dir.mkdirs()
    oldProfile.createNewFile()
    newProfile.createNewFile()
    // Make the old profile look like it's created earlier
    oldProfile.setLastModified(10000)
    // Make the new profile look like it's created later
    newProfile.setLastModified(System.currentTimeMillis() + 10000)

    // Assert both file exist
    assertTrue(oldProfile.exists())
    assertTrue(newProfile.exists())

    initForTest {
      it.dsn = dsn
      it.profilesSampleRate = 1.0
      it.cacheDirPath = tempPath
      it.executorService = ImmediateExecutorService()
    }

    // Assert only the new profile exists
    assertFalse(oldProfile.exists())
    assertTrue(newProfile.exists())
  }

  @Test
  fun `profilingTracesDirPath should not be created and cleared when profiling is disabled`() {
    val tempPath = getTempPath()
    var sentryOptions: SentryOptions? = null
    initForTest {
      it.dsn = dsn
      it.profilesSampleRate = 0.0
      it.cacheDirPath = tempPath
      sentryOptions = it
    }

    assertFalse(File(sentryOptions?.profilingTracesDirPath!!).exists())
  }

  @Test
  fun `using sentry before calling init creates NoOpScopes but after init Sentry uses a new clone`() {
    // noop as not yet initialized, caches NoOpScopes in ThreadLocal
    Sentry.captureMessage("noop caused")

    assertTrue(Sentry.getCurrentScopes().isNoOp)

    // init Sentry in another thread
    val thread = Thread {
      initForTest {
        it.dsn = dsn
        it.isDebug = true
      }
    }
    thread.start()
    thread.join()

    Sentry.captureMessage("should work now")

    val scopes = Sentry.getCurrentScopes()
    assertNotNull(scopes)
    assertFalse(scopes.isNoOp)
  }

  @Test
  fun `main scopes can be cloned and does not share scope with current scopes`() {
    // noop as not yet initialized, caches NoOpScopes in ThreadLocal
    Sentry.addBreadcrumb("breadcrumbNoOp")
    Sentry.captureMessage("messageNoOp")

    assertTrue(Sentry.getCurrentScopes().isNoOp)

    val capturedEvents = mutableListOf<SentryEvent>()

    // init Sentry in another thread
    val thread = Thread {
      initForTest {
        it.dsn = dsn
        it.isDebug = true
        it.beforeSend = SentryOptions.BeforeSendCallback { event, hint ->
          capturedEvents.add(event)
          event
        }
      }
    }
    thread.start()
    thread.join()

    Sentry.addBreadcrumb("breadcrumbCurrent")

    val scopes = Sentry.getCurrentScopes()
    assertNotNull(scopes)
    assertFalse(Sentry.getCurrentScopes().isNoOp)

    val forkedRootScopes = Sentry.forkedRootScopes("test")
    forkedRootScopes.addBreadcrumb("breadcrumbMainClone")

    scopes.captureMessage("messageCurrent")
    forkedRootScopes.captureMessage("messageMainClone")

    assertEquals(2, capturedEvents.size)
    val mainCloneEvent = capturedEvents.firstOrNull { it.message?.formatted == "messageMainClone" }
    val currentScopesEvent = capturedEvents.firstOrNull {
      it.message?.formatted == "messageCurrent"
    }

    assertNotNull(mainCloneEvent)
    assertNotNull(mainCloneEvent.breadcrumbs?.firstOrNull { it.message == "breadcrumbMainClone" })
    assertNull(mainCloneEvent.breadcrumbs?.firstOrNull { it.message == "breadcrumbCurrent" })
    assertNull(mainCloneEvent.breadcrumbs?.firstOrNull { it.message == "breadcrumbNoOp" })

    assertNotNull(currentScopesEvent)
    assertNull(currentScopesEvent.breadcrumbs?.firstOrNull { it.message == "breadcrumbMainClone" })
    assertNotNull(currentScopesEvent.breadcrumbs?.firstOrNull { it.message == "breadcrumbCurrent" })
    assertNull(currentScopesEvent.breadcrumbs?.firstOrNull { it.message == "breadcrumbNoOp" })
  }

  @Test
  fun `main scopes is not cloned in global scopes mode and shares scope with current scopes`() {
    // noop as not yet initialized, caches NoOpScopes in ThreadLocal
    Sentry.addBreadcrumb("breadcrumbNoOp")
    Sentry.captureMessage("messageNoOp")

    assertTrue(Sentry.getCurrentScopes().isNoOp)

    val capturedEvents = mutableListOf<SentryEvent>()

    // init Sentry in another thread
    val thread = Thread {
      initForTest(
        {
          it.dsn = dsn
          it.isDebug = true
          it.beforeSend = SentryOptions.BeforeSendCallback { event, hint ->
            capturedEvents.add(event)
            event
          }
        },
        true,
      )
    }
    thread.start()
    thread.join()

    Sentry.addBreadcrumb("breadcrumbCurrent")

    val scopes = Sentry.getCurrentScopes()
    assertNotNull(scopes)
    assertFalse(scopes.isNoOp)

    val forkedRootScopes = Sentry.forkedRootScopes("test")
    forkedRootScopes.addBreadcrumb("breadcrumbMainClone")

    scopes.captureMessage("messageCurrent")
    forkedRootScopes.captureMessage("messageMainClone")

    assertEquals(2, capturedEvents.size)
    val mainCloneEvent = capturedEvents.firstOrNull { it.message?.formatted == "messageMainClone" }
    val currentScopesEvent = capturedEvents.firstOrNull {
      it.message?.formatted == "messageCurrent"
    }

    assertNotNull(mainCloneEvent)
    assertNotNull(mainCloneEvent.breadcrumbs?.firstOrNull { it.message == "breadcrumbMainClone" })
    assertNotNull(mainCloneEvent.breadcrumbs?.firstOrNull { it.message == "breadcrumbCurrent" })
    assertNull(mainCloneEvent.breadcrumbs?.firstOrNull { it.message == "breadcrumbNoOp" })

    assertNotNull(currentScopesEvent)
    assertNotNull(
      currentScopesEvent.breadcrumbs?.firstOrNull { it.message == "breadcrumbMainClone" },
    )
    assertNotNull(currentScopesEvent.breadcrumbs?.firstOrNull { it.message == "breadcrumbCurrent" })
    assertNull(currentScopesEvent.breadcrumbs?.firstOrNull { it.message == "breadcrumbNoOp" })
  }

  @Test
  fun `when init is called and configure throws an exception then an error is logged`() {
    val logger = mock<ILogger>()
    val initException = Exception("init")

    initForTest(
      {
        it.dsn = dsn
        it.isDebug = true
        it.setLogger(logger)
        throw initException
      },
      true,
    )

    verify(logger).log(eq(SentryLevel.ERROR), any(), eq(initException))
  }

  @Test
  fun `when init with a SentryOptions Subclass is called and configure throws an exception then an error is logged`() {
    class ExtendedSentryOptions : SentryOptions()

    val logger = mock<ILogger>()
    val initException = Exception("init")

    Sentry.init(OptionsContainer.create(ExtendedSentryOptions::class.java)) {
      options: ExtendedSentryOptions ->
      options.dsn = dsn
      options.isDebug = true
      options.setLogger(logger)
      throw initException
    }

    verify(logger).log(eq(SentryLevel.ERROR), any(), eq(initException))
  }

  @Test
  fun `overrides envelope cache if it's not set`() {
    var sentryOptions: SentryOptions? = null

    initForTest {
      it.dsn = dsn
      it.cacheDirPath = getTempPath()
      sentryOptions = it
    }

    assertTrue { sentryOptions!!.envelopeDiskCache is EnvelopeCache }
  }

  @Test
  fun `does not override envelope cache if it's already set`() {
    var sentryOptions: SentryOptions? = null

    initForTest {
      it.dsn = dsn
      it.cacheDirPath = getTempPath()
      it.setEnvelopeDiskCache(CustomEnvelopCache())
      sentryOptions = it
    }

    assertTrue { sentryOptions!!.envelopeDiskCache is CustomEnvelopCache }
  }

  @Test
  fun `overrides modules loader if it's not set`() {
    var sentryOptions: SentryOptions? = null

    initForTest {
      it.dsn = dsn
      sentryOptions = it
    }

    assertTrue { sentryOptions!!.modulesLoader is CompositeModulesLoader }
  }

  @Test
  fun `does not override modules loader if it's already set`() {
    var sentryOptions: SentryOptions? = null

    initForTest {
      it.dsn = dsn
      it.setModulesLoader(CustomModulesLoader())
      sentryOptions = it
    }

    assertTrue { sentryOptions!!.modulesLoader is CustomModulesLoader }
  }

  @Test
  fun `overrides debug meta loader if it's not set`() {
    var sentryOptions: SentryOptions? = null

    initForTest {
      it.dsn = dsn
      sentryOptions = it
    }

    assertTrue { sentryOptions!!.debugMetaLoader is ResourcesDebugMetaLoader }
  }

  @Test
  fun `does not override debug meta loader if it's already set`() {
    var sentryOptions: SentryOptions? = null

    initForTest {
      it.dsn = dsn
      it.setDebugMetaLoader(CustomDebugMetaLoader())
      sentryOptions = it
    }

    assertTrue { sentryOptions!!.debugMetaLoader is CustomDebugMetaLoader }
  }

  @Test
  fun `overrides main thread checker if it's not set`() {
    var sentryOptions: SentryOptions? = null

    initForTest {
      it.dsn = dsn
      sentryOptions = it
    }

    assertTrue { sentryOptions!!.threadChecker is ThreadChecker }
  }

  @Test
  fun `does not override main thread checker if it's already set`() {
    var sentryOptions: SentryOptions? = null

    initForTest {
      it.dsn = dsn
      it.threadChecker = CustomThreadChecker()
      sentryOptions = it
    }

    assertTrue { sentryOptions!!.threadChecker is CustomThreadChecker }
  }

  @Test
  fun `overrides collector if it's not set`() {
    var sentryOptions: SentryOptions? = null

    initForTest {
      it.dsn = dsn
      sentryOptions = it
    }

    assertTrue { sentryOptions!!.performanceCollectors.any { it is JavaMemoryCollector } }
  }

  @Test
  fun `does not override collector if it's already set`() {
    var sentryOptions: SentryOptions? = null

    initForTest {
      it.dsn = dsn
      it.addPerformanceCollector(CustomMemoryCollector())
      sentryOptions = it
    }

    assertTrue { sentryOptions!!.performanceCollectors.any { it is CustomMemoryCollector } }
  }

  @Test
  fun `init replaces a shut down executor before using it`() {
    val logger = mock<ILogger>()
    val closed = SentryExecutorService()
    closed.close(0)

    initForTest {
      it.dsn = dsn
      it.profilesSampleRate = 1.0
      it.cacheDirPath = getTempPath()
      it.setLogger(logger)
      it.executorService = closed
      it.isDebug = true
    }

    assertThat(Sentry.getCurrentScopes().options.executorService).isNotSameInstanceAs(closed)
    verify(logger, never())
      .log(
        eq(SentryLevel.ERROR),
        eq(
          "Failed to call the executor. Old profiles will not be deleted. Did you call Sentry.close()?",
        ),
        any(),
      )
  }

  @Test
  fun `init replaces a timer executor that a previous init closed`() {
    val options = SentryOptions().apply { dsn = this@SentryTest.dsn }
    initForTest(options)
    val closed = options.timerExecutorService
    Sentry.close()
    assertTrue(closed.isClosed)

    initForTest(options)

    val timerExecutorService = assertNotNull(InternalServices.getCurrent()).timerExecutorService
    assertNotSame(closed, timerExecutorService)
    assertFalse(timerExecutorService.isClosed)
    assertSame(timerExecutorService, options.timerExecutorService)
  }

  @Test
  fun `a restart leaves the previous timer executor running`() {
    initForTest { it.dsn = dsn }
    val previous = assertNotNull(InternalServices.getCurrent()).timerExecutorService

    initForTest { it.dsn = dsn }

    assertFalse(previous.isClosed)
    previous.close(0)
  }

  @Test
  fun `reportFullyDisplayed calls scopes reportFullyDisplayed`() {
    val scopes = mock<IScopes>()
    initForTest { it.dsn = dsn }
    Sentry.setCurrentScopes(scopes)
    Sentry.reportFullyDisplayed()
    verify(scopes).reportFullyDisplayed()
  }

  @Test
  fun `ignores executorService if it is closed`() {
    var sentryOptions: SentryOptions? = null
    val executorService = mock<ISentryExecutorService>()
    whenever(executorService.isClosed).thenReturn(true)

    initForTest {
      it.dsn = dsn
      it.executorService = executorService
      sentryOptions = it
    }

    assertNotEquals(executorService, sentryOptions!!.executorService)
  }

  @Test
  fun `accept executorService if it is not closed`() {
    var sentryOptions: SentryOptions? = null
    val executorService = mock<ISentryExecutorService>()
    whenever(executorService.isClosed).thenReturn(false)

    initForTest {
      it.dsn = dsn
      it.executorService = executorService
      sentryOptions = it
    }

    assertEquals(executorService, sentryOptions!!.executorService)
  }

  @Test
  fun `init notifies option observers`() {
    val optionsObserver = InMemoryOptionsObserver()

    initForTest {
      it.dsn = dsn

      it.executorService = ImmediateExecutorService()

      it.addOptionsObserver(optionsObserver)

      it.release = "io.sentry.sample@1.1.0+220"
      it.proguardUuid = "uuid"
      it.dist = "220"
      it.sdkVersion = SdkVersion("sentry.java.android", "6.13.0")
      it.environment = "debug"
      it.setTag("one", "two")
      it.sessionReplay.onErrorSampleRate = 0.5
    }

    assertEquals("io.sentry.sample@1.1.0+220", optionsObserver.release)
    assertEquals("debug", optionsObserver.environment)
    assertEquals("220", optionsObserver.dist)
    assertEquals("uuid", optionsObserver.proguardUuid)
    assertEquals(mapOf("one" to "two"), optionsObserver.tags)
    assertEquals(SdkVersion("sentry.java.android", "6.13.0"), optionsObserver.sdkVersion)
    assertEquals(0.5, optionsObserver.replayErrorSampleRate)
  }

  @Test
  fun `if there is work enqueued, init notifies options observers after that work is done`() {
    val optionsObserver =
      InMemoryOptionsObserver().apply {
        setRelease("io.sentry.sample@2.0.0")
        setEnvironment("production")
      }
    val triggered = AtomicBoolean(false)

    initForTest {
      it.dsn = dsn

      it.addOptionsObserver(optionsObserver)

      it.release = "io.sentry.sample@1.1.0+220"
      it.environment = "debug"

      it.executorService = SentryExecutorService()
      it.executorService.submit {
        // here the values should be still old. Sentry.init will submit another runnable
        // to notify the options observers, but because the executor is single-threaded, the
        // work will be enqueued and the observers will be notified after current work is
        // finished, ensuring that even if something is using the options observer from a
        // different thread, it will still use the old values.
        Thread.sleep(1000L)
        assertEquals("io.sentry.sample@2.0.0", optionsObserver.release)
        assertEquals("production", optionsObserver.environment)
        triggered.set(true)
      }
    }

    await.untilTrue(triggered)
    assertEquals("io.sentry.sample@1.1.0+220", optionsObserver.release)
    assertEquals("debug", optionsObserver.environment)
  }

  @Test
  fun `init finalizes previous session`() {
    lateinit var previousSessionFile: File

    initForTest {
      it.dsn = dsn
      it.isDebug = true
      it.setLogger(SystemOutLogger())

      it.release = "io.sentry.sample@2.0"
      it.cacheDirPath = tmpDir.newFolder().absolutePath

      it.executorService = ImmediateExecutorService()

      previousSessionFile = EnvelopeCache.getPreviousSessionFile(it.cacheDirPath!!)
      previousSessionFile.parentFile.mkdirs()
      it.serializer.serialize(
        Session(null, null, "release", "io.sentry.samples@2.0"),
        previousSessionFile.bufferedWriter(),
      )
      assertEquals(
        "release",
        it.serializer
          .deserialize(previousSessionFile.bufferedReader(), Session::class.java)!!
          .environment,
      )
      it.sessionFlushTimeoutMillis = 100
    }

    assertFalse(previousSessionFile.exists())
  }

  @Test
  fun `if there is work enqueued, init finalizes previous session after that work is done`() {
    lateinit var previousSessionFile: File
    val triggered = AtomicBoolean(false)

    initForTest {
      it.dsn = dsn

      it.release = "io.sentry.sample@2.0"
      it.cacheDirPath = tmpDir.newFolder().absolutePath

      previousSessionFile = EnvelopeCache.getPreviousSessionFile(it.cacheDirPath!!)
      previousSessionFile.parentFile.mkdirs()
      it.serializer.serialize(
        Session(null, null, "release", "io.sentry.sample@1.0"),
        previousSessionFile.bufferedWriter(),
      )

      it.executorService = SentryExecutorService()
      it.executorService.submit {
        // here the previous session should still exist. Sentry.init will submit another runnable
        // to finalize the previous session, but because the executor is single-threaded, the
        // work will be enqueued and the previous session will be finalized after current work is
        // finished, ensuring that even if something is using the previous session from a
        // different thread, it will still be able to access it.
        Thread.sleep(1000L)
        val session =
          it.serializer.deserialize(previousSessionFile.bufferedReader(), Session::class.java)
        assertEquals("io.sentry.sample@1.0", session!!.release)
        assertEquals("release", session.environment)
        triggered.set(true)
      }
    }

    await.untilTrue(triggered)
    // The PreviousSessionFinalizer runs as a separate task after the test's task in the
    // single-threaded executor, so we need to wait for it to delete the file too.
    await.until { !previousSessionFile.exists() }
  }

  @Test
  fun `captureFeedback gets forwarded to client`() {
    initForTest { it.dsn = dsn }

    val client = createSentryClientMock()
    Sentry.getCurrentScopes().bindClient(client)

    val feedback = Feedback("message")
    val hint = Hint()

    Sentry.captureFeedback(feedback)
    Sentry.captureFeedback(feedback, hint)
    Sentry.captureFeedback(feedback, hint) { it.setTag("testKey", "testValue") }

    verify(client).captureFeedback(eq(feedback), eq(null), anyOrNull())
    verify(client)
      .captureFeedback(
        eq(feedback),
        eq(hint),
        check { assertFalse(it.tags.containsKey("testKey")) },
      )
    verify(client)
      .captureFeedback(
        eq(feedback),
        eq(hint),
        check { assertEquals("testValue", it.tags["testKey"]) },
      )
  }

  @Test
  fun `captureCheckIn gets forwarded to client`() {
    initForTest { it.dsn = dsn }

    val client = createSentryClientMock()
    Sentry.getCurrentScopes().bindClient(client)

    val checkIn = CheckIn("some_slug", CheckInStatus.OK)
    Sentry.captureCheckIn(checkIn)

    verify(client)
      .captureCheckIn(argThat { checkInId == checkIn.checkInId }, anyOrNull(), anyOrNull())
  }

  @Test
  fun `if send modules is false, uses NoOpModulesLoader`() {
    var sentryOptions: SentryOptions? = null
    initForTest {
      it.dsn = dsn
      it.isSendModules = false
      sentryOptions = it
    }

    assertIs<NoOpModulesLoader>(sentryOptions?.modulesLoader)
  }

  @Test
  fun `if Sentry is disabled through options with scope callback is executed`() {
    initForTest { it.isEnabled = false }

    val scopeCallback = mock<ScopeCallback>()

    Sentry.withScope(scopeCallback)

    verify(scopeCallback).run(any())
  }

  @Test
  fun `if Sentry is not initialized with scope callback is executed`() {
    val scopeCallback = mock<ScopeCallback>()

    Sentry.withScope(scopeCallback)

    verify(scopeCallback).run(any())
  }

  @Test
  fun `getSpan calls scopes getSpan`() {
    val scopes = mock<IScopes>()
    val options = SentryOptions().also { it.dsn = dsn }
    whenever(scopes.options).thenReturn(options)

    initForTest(options)

    Sentry.setCurrentScopes(scopes)
    Sentry.getSpan()
    verify(scopes).span
  }

  @Test
  fun `getSpan calls returns root span if globalHubMode is enabled on Android`() {
    var sentryOptions: CustomAndroidOptions? = null
    PlatformTestManipulator.pretendIsAndroid(true)
    Sentry.init(
      OptionsContainer.create(CustomAndroidOptions::class.java),
      {
        it.dsn = dsn
        it.tracesSampleRate = 1.0
        it.sampleRate = 1.0
        it.mockName()
        sentryOptions = it
      },
      true,
    )
    sentryOptions?.resetName()

    val transaction =
      Sentry.startTransaction(
        "name",
        "op-root",
        TransactionOptions().also { it.isBindToScope = true },
      )
    transaction.startChild("op-child")

    val span = Sentry.getSpan()!!
    assertEquals("op-root", span.operation)
    PlatformTestManipulator.pretendIsAndroid(false)
  }

  @Test
  fun `getSpan calls returns child span if globalHubMode is enabled, but the platform is not Android`() {
    PlatformTestManipulator.pretendIsAndroid(false)
    initForTest(
      {
        it.dsn = dsn
        it.tracesSampleRate = 1.0
        it.sampleRate = 1.0
      },
      false,
    )

    val transaction =
      Sentry.startTransaction(
        "name",
        "op-root",
        TransactionOptions().also { it.isBindToScope = true },
      )
    transaction.startChild("op-child")

    val span = Sentry.getSpan()!!
    assertEquals("op-child", span.operation)
  }

  @Test
  fun `getSpan calls returns child span if globalHubMode is disabled`() {
    initForTest(
      {
        it.dsn = dsn
        it.tracesSampleRate = 1.0
        it.sampleRate = 1.0
      },
      false,
    )

    val transaction =
      Sentry.startTransaction(
        "name",
        "op-root",
        TransactionOptions().also { it.isBindToScope = true },
      )
    transaction.startChild("op-child")

    val span = Sentry.getSpan()!!
    assertEquals("op-child", span.operation)
  }

  @Test
  fun `backpressure monitor is a NoOp if handling is disabled`() {
    var sentryOptions: SentryOptions? = null
    initForTest {
      it.dsn = dsn
      it.isEnableBackpressureHandling = false
      sentryOptions = it
    }
    assertIs<NoOpBackpressureMonitor>(sentryOptions?.backpressureMonitor)
  }

  @Test
  fun `backpressure monitor is set if handling is enabled`() {
    var sentryOptions: SentryOptions? = null

    initForTest {
      it.dsn = dsn
      it.isEnableBackpressureHandling = true
      sentryOptions = it
    }
    assertIs<BackpressureMonitor>(sentryOptions?.backpressureMonitor)
  }

  @Test
  fun `re-init with reused options builds a backpressure monitor on the new executor`() {
    val options =
      SentryOptions().also {
        it.dsn = dsn
        it.isEnableBackpressureHandling = true
      }
    initForTest(options)
    val firstMonitor = options.backpressureMonitor
    Sentry.close()

    val newExecutor = mock<ISentryExecutorService>()
    options.executorService = newExecutor
    initForTest(options)

    val secondMonitor = options.backpressureMonitor
    assertIs<BackpressureMonitor>(secondMonitor)
    assertThat(secondMonitor).isNotSameInstanceAs(firstMonitor)
    verify(newExecutor).schedule(same(secondMonitor), any())
  }

  @Test
  fun `re-init with reused options keeps and starts a custom backpressure monitor`() {
    val customMonitor = mock<IBackpressureMonitor>()
    val options =
      SentryOptions().also {
        it.dsn = dsn
        it.isEnableBackpressureHandling = true
        it.backpressureMonitor = customMonitor
      }
    initForTest(options)
    Sentry.close()
    initForTest(options)

    assertSame(customMonitor, options.backpressureMonitor)
    verify(customMonitor, times(2)).start()
  }

  @Test
  fun `init calls samplers if isEnableAppStartProfiling is true`() {
    val mockSampleTracer = mock<TracesSamplerCallback>()
    val mockProfilesSampler = mock<ProfilesSamplerCallback>()
    initForTest {
      it.dsn = dsn
      it.tracesSampleRate = 1.0
      it.isEnableAppStartProfiling = true
      it.profilesSampleRate = 1.0
      it.tracesSampler = mockSampleTracer
      it.profilesSampler = mockProfilesSampler
      it.executorService = ImmediateExecutorService()
      it.cacheDirPath = getTempPath()
    }
    // Samplers are called with isForNextAppStart flag set to true
    verify(mockSampleTracer)
      .sample(
        check {
          assertEquals("app.launch", it.transactionContext.name)
          assertEquals("profile", it.transactionContext.operation)
          assertTrue(it.transactionContext.isForNextAppStart)
        },
      )
    verify(mockProfilesSampler)
      .sample(
        check {
          assertEquals("app.launch", it.transactionContext.name)
          assertEquals("profile", it.transactionContext.operation)
          assertTrue(it.transactionContext.isForNextAppStart)
        },
      )
  }

  @Test
  fun `init calls samplers if isStartProfilerOnAppStart is true`() {
    val mockSampleTracer = mock<TracesSamplerCallback>()
    val mockProfilesSampler = mock<ProfilesSamplerCallback>()
    initForTest {
      it.dsn = dsn
      it.tracesSampleRate = 1.0
      it.isStartProfilerOnAppStart = true
      it.profilesSampleRate = 1.0
      it.tracesSampler = mockSampleTracer
      it.profilesSampler = mockProfilesSampler
      it.executorService = ImmediateExecutorService()
      it.cacheDirPath = getTempPath()
    }
    // Samplers are not called
    verify(mockSampleTracer, never()).sample(any())
    verify(mockProfilesSampler, never()).sample(any())
  }

  @Test
  fun `init calls app start profiling samplers in the background`() {
    val mockSampleTracer = mock<TracesSamplerCallback>()
    val mockProfilesSampler = mock<ProfilesSamplerCallback>()
    initForTest {
      it.dsn = dsn
      it.tracesSampleRate = 1.0
      it.isEnableAppStartProfiling = true
      it.profilesSampleRate = 1.0
      it.tracesSampler = mockSampleTracer
      it.profilesSampler = mockProfilesSampler
      it.executorService = NonOverridableNoOpSentryExecutorService()
      it.cacheDirPath = getTempPath()
    }
    // Samplers are called with isForNextAppStart flag set to true
    verify(mockSampleTracer, never()).sample(any())
    verify(mockProfilesSampler, never()).sample(any())
  }

  @Test
  fun `init does not call app start profiling samplers if cache dir is null`() {
    val mockSampleTracer = mock<TracesSamplerCallback>()
    val mockProfilesSampler = mock<ProfilesSamplerCallback>()
    initForTest {
      it.dsn = dsn
      it.tracesSampleRate = 1.0
      it.isEnableAppStartProfiling = true
      it.profilesSampleRate = 1.0
      it.tracesSampler = mockSampleTracer
      it.profilesSampler = mockProfilesSampler
      it.executorService = NonOverridableNoOpSentryExecutorService()
      it.cacheDirPath = null
    }
    // Samplers are called with isForNextAppStart flag set to true
    verify(mockSampleTracer, never()).sample(any())
    verify(mockProfilesSampler, never()).sample(any())
  }

  @Test
  fun `init does not call app start profiling samplers if performance is disabled`() {
    val logger = mock<ILogger>()
    val mockProfilesSampler = mock<ProfilesSamplerCallback>()
    initForTest {
      it.dsn = dsn
      it.tracesSampleRate = null
      it.isEnableAppStartProfiling = true
      it.profilesSampleRate = 1.0
      it.profilesSampler = mockProfilesSampler
      it.executorService = ImmediateExecutorService()
      it.cacheDirPath = getTempPath()
      it.isDebug = true
      it.setLogger(logger)
    }
    verify(logger)
      .log(eq(SentryLevel.INFO), eq("Tracing is disabled and app start profiling will not start."))
    verify(mockProfilesSampler, never()).sample(any())
  }

  @Test
  fun `init deletes app start profiling config`() {
    val path = getTempPath()
    File(path).mkdirs()
    val appStartProfilingConfigFile = File(path, "app_start_profiling_config")
    appStartProfilingConfigFile.createNewFile()
    assertTrue(appStartProfilingConfigFile.exists())
    initForTest {
      it.dsn = dsn
      it.executorService = ImmediateExecutorService()
      it.cacheDirPath = path
    }
    assertFalse(appStartProfilingConfigFile.exists())
  }

  @Test
  fun `init creates app start profiling config if isEnableAppStartProfiling and performance is enabled`() {
    val path = getTempPath()
    File(path).mkdirs()
    val appStartProfilingConfigFile = File(path, "app_start_profiling_config")
    appStartProfilingConfigFile.createNewFile()
    assertTrue(appStartProfilingConfigFile.exists())
    initForTest {
      it.dsn = dsn
      it.cacheDirPath = path
      it.isEnableAppStartProfiling = true
      it.profilesSampleRate = 1.0
      it.tracesSampleRate = 1.0
      it.executorService = ImmediateExecutorService()
    }
    assertTrue(appStartProfilingConfigFile.exists())
  }

  @Test
  fun `init creates app start profiling config if isStartProfilerOnAppStart, even with performance disabled`() {
    val path = getTempPath()
    File(path).mkdirs()
    val appStartProfilingConfigFile = File(path, "app_start_profiling_config")
    appStartProfilingConfigFile.createNewFile()
    assertTrue(appStartProfilingConfigFile.exists())
    initForTest {
      it.dsn = dsn
      it.cacheDirPath = path
      it.isEnableAppStartProfiling = false
      it.isStartProfilerOnAppStart = true
      it.tracesSampleRate = 0.0
      it.executorService = ImmediateExecutorService()
    }
    assertTrue(appStartProfilingConfigFile.exists())
  }

  @Test
  fun `init creates app start profiling config when the cache dir does not exist yet`() {
    val path = getTempPath()
    // Profiling is left disabled on purpose: it is the only other init-time consumer that creates
    // the cache dir, so with it off nothing materializes the dir before the config is written.
    initForTest {
      it.dsn = dsn
      it.cacheDirPath = path
      it.isEnableAppStartProfiling = false
      it.isStartProfilerOnAppStart = true
      it.tracesSampleRate = 0.0
      it.profilesSampleRate = null
      it.executorService = ImmediateExecutorService()
    }
    assertTrue(File(path, "app_start_profiling_config").exists())
  }

  @Test
  fun `init saves SentryAppStartProfilingOptions to disk`() {
    var options = SentryOptions()
    val path = getTempPath()
    initForTest {
      it.dsn = dsn
      it.cacheDirPath = path
      it.tracesSampleRate = 0.5
      it.isEnableAppStartProfiling = true
      it.isStartProfilerOnAppStart = true
      it.profilesSampleRate = 0.2
      it.executorService = ImmediateExecutorService()
      options = it
    }
    val appStartProfilingConfigFile = File(path, "app_start_profiling_config")
    assertTrue(appStartProfilingConfigFile.exists())
    val appStartOption =
      JsonSerializer(options)
        .deserialize(
          FileReader(appStartProfilingConfigFile),
          SentryAppStartProfilingOptions::class.java,
        )
    assertNotNull(appStartOption)
    assertEquals(0.5, appStartOption.traceSampleRate)
    assertEquals(0.2, appStartOption.profileSampleRate)
    assertTrue(appStartOption.isProfilingEnabled)
    assertTrue(appStartOption.isEnableAppStartProfiling)
    assertTrue(appStartOption.isStartProfilerOnAppStart)
  }

  @Test
  fun `init on Android throws when not using SentryAndroidOptions`() {
    PlatformTestManipulator.pretendIsAndroid(true)
    assertFails("You are running Android. Please, use SentryAndroid.init.") {
      initForTest { it.dsn = dsn }
    }
    PlatformTestManipulator.pretendIsAndroid(false)
  }

  @Test
  fun `init on Android works when using SentryAndroidOptions`() {
    PlatformTestManipulator.pretendIsAndroid(true)
    val options =
      CustomAndroidOptions().also {
        it.dsn = dsn
        it.mockName()
      }
    initForTest(options)
    options.resetName()
    PlatformTestManipulator.pretendIsAndroid(false)
  }

  @Test
  fun `init on Java works when not using SentryAndroidOptions`() {
    initForTest { it.dsn = dsn }
  }

  @Test
  fun `if globalHubMode on options is not set, uses false from init param`() {
    initForTest({ o -> o.dsn = dsn }, false)
    val s1 = Sentry.forkedRootScopes("s1")
    val s2 = Sentry.forkedRootScopes("s2")
    assertNotSame(s1, s2)
  }

  @Test
  fun `if globalHubMode on options is not set, uses true from init param`() {
    initForTest({ o -> o.dsn = dsn }, true)
    val s1 = Sentry.forkedRootScopes("s1")
    val s2 = Sentry.forkedRootScopes("s2")
    assertSame(s1, s2)
  }

  @Test
  fun `if globalHubMode on options is set, ignores false from init param`() {
    initForTest(
      { o ->
        o.dsn = dsn
        o.isGlobalHubMode = true
      },
      false,
    )
    val s1 = Sentry.forkedRootScopes("s1")
    val s2 = Sentry.forkedRootScopes("s2")
    assertSame(s1, s2)
  }

  @Test
  fun `if globalHubMode on options is set, ignores true from init param`() {
    initForTest(
      { o ->
        o.dsn = dsn
        o.isGlobalHubMode = false
      },
      true,
    )
    val s1 = Sentry.forkedRootScopes("s1")
    val s2 = Sentry.forkedRootScopes("s2")
    assertNotSame(s1, s2)
  }

  private fun initCapturingEvents(globalHubMode: Boolean): MutableList<SentryEvent> {
    val events = mutableListOf<SentryEvent>()
    initForTest(
      { o ->
        o.dsn = dsn
        o.beforeSend = SentryOptions.BeforeSendCallback { event, _ ->
          events.add(event)
          null
        }
      },
      globalHubMode,
    )
    return events
  }

  @Test
  fun `withScope data is applied to events captured inside the callback`() {
    for (globalHubMode in listOf(false, true)) {
      val events = initCapturingEvents(globalHubMode)

      Sentry.withScope { scope ->
        scope.setTag("http-url", "https://example.com")
        Sentry.captureException(RuntimeException("failed"))
      }

      assertThat(events.single().tags).containsEntry("http-url", "https://example.com")
    }
  }

  @Test
  fun `withIsolationScope data is applied to events captured inside the callback`() {
    for (globalHubMode in listOf(false, true)) {
      val events = initCapturingEvents(globalHubMode)

      Sentry.withIsolationScope { scope ->
        scope.setTag("http-url", "https://example.com")
        Sentry.captureException(RuntimeException("failed"))
      }

      assertThat(events.single().tags).containsEntry("http-url", "https://example.com")
    }
  }

  @Test
  fun `withScope data does not leak into events captured after the callback`() {
    for (globalHubMode in listOf(false, true)) {
      val events = initCapturingEvents(globalHubMode)

      Sentry.withScope { scope -> scope.setTag("http-url", "https://example.com") }
      Sentry.captureException(RuntimeException("failed"))

      assertThat(events.single().tags?.get("http-url")).isNull()
    }
  }

  @Test
  fun `in globalHubMode scopes are not forked for a thread that has none`() {
    initForTest({ o -> o.dsn = dsn }, true)

    val fromOtherThread = CompletableFuture.supplyAsync { Sentry.getCurrentScopes() }.get()

    assertSame(Sentry.getCurrentScopes(), fromOtherThread)
  }

  @Test
  fun `in globalHubMode scopes left over from a closed SDK are ignored`() {
    initForTest({ o -> o.dsn = dsn }, true)
    val stale = Sentry.forkedCurrentScope("stale")

    Sentry.close()
    // close only clears the storage of the calling thread, other threads may still hold stale ones
    Sentry.setCurrentScopes(stale)

    assertTrue(Sentry.getCurrentScopes().isNoOp)
  }

  @Test
  fun `in globalHubMode scopes left over from a previous init are ignored`() {
    initForTest({ o -> o.dsn = dsn }, true)
    val stale = Sentry.forkedCurrentScope("stale")

    initForTest({ o -> o.dsn = dsn }, true)
    Sentry.setCurrentScopes(stale)

    assertNotSame(stale, Sentry.getCurrentScopes())
  }

  @Test
  fun `startProfiler starts the continuous profiler`() {
    val profiler = mock<IContinuousProfiler>()
    initForTest {
      it.dsn = dsn
      it.setContinuousProfiler(profiler)
      it.profileSessionSampleRate = 1.0
    }
    Sentry.startProfiler()
    verify(profiler).startProfiler(eq(ProfileLifecycle.MANUAL), any())
  }

  @Test
  fun `startProfiler is ignored when continuous profiling is disabled`() {
    val profiler = mock<IContinuousProfiler>()
    initForTest {
      it.dsn = dsn
      it.setContinuousProfiler(profiler)
      it.profilesSampleRate = 1.0
    }
    Sentry.startProfiler()
    verify(profiler, never()).startProfiler(eq(ProfileLifecycle.MANUAL), any())
  }

  @Test
  fun `startProfiler is ignored when profile lifecycle is TRACE`() {
    val profiler = mock<IContinuousProfiler>()
    val logger = mock<ILogger>()
    initForTest {
      it.dsn = dsn
      it.setContinuousProfiler(profiler)
      it.profileSessionSampleRate = 1.0
      it.profileLifecycle = ProfileLifecycle.TRACE
      it.isDebug = true
      it.setLogger(logger)
    }
    Sentry.startProfiler()
    verify(profiler, never()).startProfiler(any(), any())
    verify(logger)
      .log(
        eq(SentryLevel.WARNING),
        eq("Profiling lifecycle is %s. Profiling cannot be started manually."),
        eq(ProfileLifecycle.TRACE.name),
      )
  }

  @Test
  fun `stopProfiler stops the continuous profiler`() {
    val profiler = mock<IContinuousProfiler>()
    initForTest {
      it.dsn = dsn
      it.setContinuousProfiler(profiler)
      it.profileSessionSampleRate = 1.0
    }
    Sentry.stopProfiler()
    verify(profiler).stopProfiler(eq(ProfileLifecycle.MANUAL))
  }

  @Test
  fun `stopProfiler is ignored when continuous profiling is disabled`() {
    val profiler = mock<IContinuousProfiler>()
    initForTest {
      it.dsn = dsn
      it.setContinuousProfiler(profiler)
      it.profilesSampleRate = 1.0
    }
    Sentry.stopProfiler()
    verify(profiler, never()).stopProfiler(eq(ProfileLifecycle.MANUAL))
  }

  @Test
  fun `re-init with reused options replaces the continuous profiler the SDK loaded`() {
    val options =
      SentryOptions().also {
        it.dsn = dsn
        it.profileSessionSampleRate = 1.0
        it.cacheDirPath = getTempPath()
      }
    initForTest(options)
    val firstProfiler = options.continuousProfiler
    Sentry.close()
    initForTest(options)

    assertIs<ContinuousProfilerStub>(firstProfiler)
    assertIs<ContinuousProfilerStub>(options.continuousProfiler)
    assertNotSame(firstProfiler, options.continuousProfiler)
  }

  @Test
  fun `re-init with reused options keeps a continuous profiler the user set`() {
    val profiler = mock<IContinuousProfiler>()
    val options =
      SentryOptions().also {
        it.dsn = dsn
        it.profileSessionSampleRate = 1.0
        it.cacheDirPath = getTempPath()
        it.setContinuousProfiler(profiler)
      }
    initForTest(options)
    Sentry.close()
    initForTest(options)

    assertSame(profiler, options.continuousProfiler)
  }

  @Test
  fun `replay API is forwarded to replay controller`() {
    val replayController = mock<ReplayController>()
    initForTest {
      it.dsn = dsn
      it.setReplayController(replayController)
    }
    Sentry.replay().start()
    Sentry.replay().startBuffering()
    Sentry.replay().pause()
    Sentry.replay().resume()
    Sentry.replay().flush()
    Sentry.replay().stop()

    verify(replayController).start()
    verify(replayController).startBuffering()
    verify(replayController).pause()
    verify(replayController).resume()
    verify(replayController).flush()
    verify(replayController).stop()

    Sentry.replay().enableDebugMaskingOverlay()
    Sentry.replay().disableDebugMaskingOverlay()
    verify(replayController).enableDebugMaskingOverlay()
    verify(replayController).disableDebugMaskingOverlay()
  }

  @Test
  fun `feedback show forwards to feedbackOptions_formHandler`() {
    val mockFormHandler = mock<IFormHandler>()
    initForTest {
      it.dsn = dsn
      it.feedbackOptions.setFormHandler(mockFormHandler)
    }
    Sentry.feedback().show()
    verify(mockFormHandler).showForm(eq(null), eq(null))
  }

  @Test
  fun `feedback show forwards to feedbackOptions_formHandler with configurator`() {
    val mockFormHandler = mock<IFormHandler>()
    val configurator = mock<SentryFeedbackOptions.OptionsConfigurator>()
    initForTest {
      it.dsn = dsn
      it.feedbackOptions.setFormHandler(mockFormHandler)
    }
    Sentry.feedback().show(configurator)
    verify(mockFormHandler).showForm(eq(null), eq(configurator))
  }

  @Test
  fun `feedback show forwards to feedbackOptions_formHandler with associatedEventId and configurator`() {
    val mockFormHandler = mock<IFormHandler>()
    val configurator = mock<SentryFeedbackOptions.OptionsConfigurator>()
    val associatedEventId = SentryId()
    initForTest {
      it.dsn = dsn
      it.feedbackOptions.setFormHandler(mockFormHandler)
    }
    Sentry.feedback().show(associatedEventId, configurator)
    verify(mockFormHandler).showForm(eq(associatedEventId), eq(configurator))
  }

  @Test
  fun `init calls movePreviousSession before registering integrations`() {
    val mockExecutorService = mock<ISentryExecutorService>()
    val mockIntegration = mock<Integration>()

    initForTest {
      it.dsn = dsn
      it.cacheDirPath = getTempPath()
      it.isEnableAutoSessionTracking = true
      it.executorService = mockExecutorService
      it.addIntegration(mockIntegration)
    }

    // Verify that movePreviousSession is called before integration registration
    // This ensures the session move happens early in the init process
    val inOrder = inOrder(mockExecutorService, mockIntegration)
    inOrder.verify(mockExecutorService).submit(any<MovePreviousSession>())
    inOrder.verify(mockIntegration).register(any(), any())
  }

  @Test
  fun `delayed init move preserves the last run when the scope has switched sessions`() {
    val executor = mock<ISentryExecutorService>()
    val transport = mock<ITransport>()
    initForTest {
      it.dsn = dsn
      it.release = "test@1"
      it.cacheDirPath = tmpDir.newFolder().absolutePath
      it.executorService = executor
      it.setTransportFactory { _, _ -> transport }
    }
    val options = Sentry.getCurrentScopes().options
    val current = EnvelopeCache.getCurrentSessionFile(options.cacheDirPath!!)
    val previous = EnvelopeCache.getPreviousSessionFile(options.cacheDirPath!!)
    current.parentFile.mkdirs()
    val lastRun = Session(null, null, "test", "test@1")
    current.bufferedWriter().use { options.serializer.serialize(lastRun, it) }
    val move = argumentCaptor<MovePreviousSession>()
    verify(executor).submit(move.capture())

    Sentry.startSession()
    val first = Sentry.getCurrentScopes().isolationScope.session!!
    (options.envelopeDiskCache as EnvelopeCache).persistCurrentSession(first)
    Sentry.startSession()
    assertThat(Sentry.getCurrentScopes().isolationScope.session!!.sessionId)
      .isNotEqualTo(first.sessionId)
    move.firstValue.run()

    fun readId(file: File) =
      file.bufferedReader().use {
        options.serializer.deserialize(it, Session::class.java)?.sessionId
      }
    assertThat(readId(previous)).isEqualTo(lastRun.sessionId)
    assertThat(readId(current)).isEqualTo(first.sessionId)
  }

  @Test
  fun `reinitializing with the same cache moves the first initialization's session`() {
    val options =
      SentryOptions().apply {
        dsn = this@SentryTest.dsn
        cacheDirPath = tmpDir.newFolder().absolutePath
        executorService = ImmediateExecutorService()
        setTransportFactory { _, _ -> mock<ITransport>() }
      }
    initForTest(options)
    val cache = options.envelopeDiskCache as EnvelopeCache
    val first = Session(null, null, "test", "test@1")
    cache.persistCurrentSession(first)
    val previous = EnvelopeCache.getPreviousSessionFile(options.cacheDirPath!!)
    var recovered: String? = null
    options.addIntegration { _, _ ->
      if (previous.exists()) {
        recovered =
          previous.bufferedReader().use {
            options.serializer.deserialize(it, Session::class.java)?.sessionId
          }
      }
    }

    // Re-init replaces the previous executor, so supply a fresh one to move the file before
    // registration.
    options.executorService = ImmediateExecutorService()
    initForTest(options)

    assertThat(options.envelopeDiskCache).isSameInstanceAs(cache)
    assertThat(recovered).isEqualTo(first.sessionId)
  }

  @Test
  fun `init moves previous session to its own file`() {
    val cacheDir = tmpDir.newFolder().absolutePath
    lateinit var currentSessionFile: File

    val previousSessionFile = EnvelopeCache.getPreviousSessionFile(cacheDir)
    assertFalse(previousSessionFile.exists())

    initForTest {
      it.dsn = dsn
      it.isDebug = true
      it.setLogger(SystemOutLogger())

      it.release = "io.sentry.sample@2.0"

      it.cacheDirPath = tmpDir.newFolder().absolutePath
      it.executorService = ImmediateExecutorService()

      currentSessionFile = EnvelopeCache.getCurrentSessionFile(it.cacheDirPath!!)
      currentSessionFile.parentFile.mkdirs()
      it.serializer.serialize(
        Session(null, null, "release", "io.sentry.samples@2.0"),
        currentSessionFile.bufferedWriter(),
      )
      assertEquals(
        "release",
        it.serializer
          .deserialize(currentSessionFile.bufferedReader(), Session::class.java)!!
          .environment,
      )

      it.addIntegration { scopes, _ ->
        // this is just a hack to assert previous session has been moved to its own file.
        // Integrations are being registered after moving but before finalizing previous session
        // (== deleting the file) so we can check it's been moved here
        assertFalse(currentSessionFile.exists())
        assertTrue(previousSessionFile.exists())
        assertEquals(
          "release",
          it.serializer
            .deserialize(previousSessionFile.bufferedReader(), Session::class.java)!!
            .environment,
        )
      }
    }
  }

  private class InMemoryOptionsObserver : IOptionsObserver {
    var release: String? = null
      private set

    var environment: String? = null
      private set

    var proguardUuid: String? = null
      private set

    var sdkVersion: SdkVersion? = null
      private set

    var dist: String? = null
      private set

    var tags: Map<String, String> = mapOf()
      private set

    var replayErrorSampleRate: Double? = null
      private set

    override fun setRelease(release: String?) {
      this.release = release
    }

    override fun setEnvironment(environment: String?) {
      this.environment = environment
    }

    override fun setProguardUuid(proguardUuid: String?) {
      this.proguardUuid = proguardUuid
    }

    override fun setSdkVersion(sdkVersion: SdkVersion?) {
      this.sdkVersion = sdkVersion
    }

    override fun setDist(dist: String?) {
      this.dist = dist
    }

    override fun setTags(tags: MutableMap<String, String>) {
      this.tags = tags
    }

    override fun setReplayErrorSampleRate(replayErrorSampleRate: Double?) {
      this.replayErrorSampleRate = replayErrorSampleRate
    }
  }

  private class CustomThreadChecker : IThreadChecker {
    override fun isMainThread(threadId: Long): Boolean = false

    override fun isMainThread(thread: Thread): Boolean = false

    override fun isMainThread(): Boolean = false

    override fun isMainThread(sentryThread: SentryThread): Boolean = false

    override fun currentThreadSystemId(): Long = 0

    override fun getCurrentThreadName(): String = ""
  }

  private class CustomMemoryCollector : IPerformanceSnapshotCollector {
    override fun setup() {}

    override fun collect(performanceCollectionData: PerformanceCollectionData) {}
  }

  private class CustomModulesLoader : IModulesLoader {
    override fun getOrLoadModules(): MutableMap<String, String>? = null
  }

  private class CustomDebugMetaLoader : IDebugMetaLoader {
    override fun loadDebugMeta(): List<Properties>? = null
  }

  private class CustomEnvelopCache : IEnvelopeCache {
    override fun iterator(): MutableIterator<SentryEnvelope> = TODO()

    override fun store(envelope: SentryEnvelope, hint: Hint) = Unit

    override fun discard(envelope: SentryEnvelope) = Unit
  }

  private fun getTempPath(): String {
    val tempFile = Files.createTempDirectory("cache").toFile()
    tempFile.delete()

    // sanity check
    assertFalse(tempFile.exists())
    return tempFile.absolutePath
  }

  /**
   * Custom SentryOptions for Android. It needs to call [mockName] to change its name in
   * io.sentry.android.core.SentryAndroidOptions. The name cannot be changed right away, because
   * Sentry.init instantiates the options through reflection. So the name should be changed in
   * option configuration. After the test, it needs to call [resetName] to reset the name back to
   * io.sentry.SentryTest$CustomAndroidOptions, since it's cached internally and would break
   * subsequent tests otherwise.
   */
  private class CustomAndroidOptions : SentryOptions() {
    init {
      resetName()
    }

    fun mockName() {
      javaClass.injectForField("name", "io.sentry.android.core.SentryAndroidOptions")
    }

    fun resetName() {
      javaClass.injectForField("name", "io.sentry.SentryTest\$CustomAndroidOptions")
    }
  }

  @Test
  fun `when scopesStorageFactory is set, it is used instead of default storage`() {
    val customStorage = mock<IScopesStorage>()
    whenever(customStorage.set(anyOrNull())).thenReturn(mock())
    whenever(customStorage.get()).thenReturn(null)

    initForTest {
      it.dsn = dsn
      it.scopesStorageFactory = IScopesStorageFactory { _ -> customStorage }
    }

    verify(customStorage).init()
    // get() always returns null here, so every later getCurrentScopes() call forks the root scopes
    // and calls set() again, e.g. the BackpressureMonitor health check on the executor
    verify(customStorage, atLeastOnce()).set(any())
  }

  @Test
  fun `when scopesStorageFactory is null, default auto-detection is used`() {
    initForTest {
      it.dsn = dsn
      it.scopesStorageFactory = null
    }

    // Should work normally with DefaultScopesStorage
    val scopes = Sentry.getCurrentScopes()
    assertFalse(scopes.isNoOp)
  }

  @Test
  fun `custom scopes storage from factory is functional`() {
    val backingStorage = DefaultScopesStorage()
    val factoryCalled = AtomicBoolean(false)

    initForTest {
      it.dsn = dsn
      it.scopesStorageFactory = IScopesStorageFactory { _ ->
        factoryCalled.set(true)
        backingStorage
      }
    }

    assertTrue(factoryCalled.get())

    val scopes = Sentry.getCurrentScopes()
    assertFalse(scopes.isNoOp)
  }

  // region app start extension

  private fun initWithExtender(extender: IAppStartExtender) {
    initForTest {
      it.dsn = dsn
      it.setAppStartExtender(extender)
    }
  }

  @Test
  fun `extendAppStart delegates to the app start extender`() {
    val extender = mock<IAppStartExtender>()
    initWithExtender(extender)

    Sentry.extendAppStart()

    verify(extender).extendAppStart()
  }

  @Test
  fun `finishExtendedAppStart delegates to the app start extender`() {
    val extender = mock<IAppStartExtender>()
    initWithExtender(extender)

    Sentry.finishExtendedAppStart()

    verify(extender).finishExtendedAppStart()
  }

  @Test
  fun `getExtendedAppStartSpan delegates to the app start extender`() {
    val span = mock<ISpan>()
    val extender = mock<IAppStartExtender>()
    whenever(extender.extendedAppStartSpan).thenReturn(span)
    initWithExtender(extender)

    assertSame(span, Sentry.getExtendedAppStartSpan())
  }

  @Test
  fun `app start extension api is a no-op when the SDK is disabled`() {
    // beforeTest called Sentry.close(), so the current scopes are NoOp.
    Sentry.extendAppStart()
    Sentry.finishExtendedAppStart()
    assertNull(Sentry.getExtendedAppStartSpan())
  }

  // endregion
}
