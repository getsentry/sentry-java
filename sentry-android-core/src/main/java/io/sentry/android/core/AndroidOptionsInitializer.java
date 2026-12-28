package io.sentry.android.core;

import static io.sentry.android.core.NdkIntegration.SENTRY_NDK_CLASS_NAME;
import static io.sentry.android.core.NdkIntegration.SENTRY_NDK_OUTPROC_CLASS_NAME;
import static io.sentry.util.IntegrationUtils.addIntegrationToSdkVersion;

import android.annotation.SuppressLint;
import android.app.Application;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import io.sentry.CompositePerformanceCollector;
import io.sentry.DeduplicateMultithreadedEventProcessor;
import io.sentry.DefaultCompositePerformanceCollector;
import io.sentry.DefaultVersionDetector;
import io.sentry.HybridSdkApi;
import io.sentry.IContinuousProfiler;
import io.sentry.IDebugManager;
import io.sentry.ILogger;
import io.sentry.ISentryExecutorService;
import io.sentry.ISentryLifecycleToken;
import io.sentry.ITransactionProfiler;
import io.sentry.NoOpCompositePerformanceCollector;
import io.sentry.NoOpConnectionStatusProvider;
import io.sentry.NoOpContinuousProfiler;
import io.sentry.NoOpReplayBreadcrumbConverter;
import io.sentry.NoOpSocketTagger;
import io.sentry.NoOpTransactionProfiler;
import io.sentry.NoopVersionDetector;
import io.sentry.ScopeType;
import io.sentry.SendFireAndForgetEnvelopeSender;
import io.sentry.SendFireAndForgetOutboxSender;
import io.sentry.SentryLevel;
import io.sentry.SentryOpenTelemetryMode;
import io.sentry.android.core.anr.AnrProfileRotationHelper;
import io.sentry.android.core.anr.AnrProfileStore;
import io.sentry.android.core.anr.AnrProfilingIntegration;
import io.sentry.android.core.cache.AndroidEnvelopeCache;
import io.sentry.android.core.hang.HandlerThreadPoster;
import io.sentry.android.core.hang.HangCollectorSetup;
import io.sentry.android.core.hang.HangManager;
import io.sentry.android.core.hang.ThreadHangSignal;
import io.sentry.android.core.hang.ThreadPoster;
import io.sentry.android.core.hang.ThreadSampleCollector;
import io.sentry.android.core.internal.debugmeta.AssetsDebugMetaLoader;
import io.sentry.android.core.internal.gestures.AndroidViewGestureTargetLocator;
import io.sentry.android.core.internal.modules.AssetsModulesLoader;
import io.sentry.android.core.internal.util.AndroidConnectionStatusProvider;
import io.sentry.android.core.internal.util.AndroidThreadChecker;
import io.sentry.android.core.internal.util.SentryFrameMetricsCollector;
import io.sentry.android.core.performance.AppStartMetrics;
import io.sentry.android.distribution.DistributionIntegration;
import io.sentry.android.fragment.FragmentLifecycleIntegration;
import io.sentry.android.replay.DefaultReplayBreadcrumbConverter;
import io.sentry.android.replay.ReplayIntegration;
import io.sentry.android.timber.SentryTimberIntegration;
import io.sentry.cache.PersistingOptionsObserver;
import io.sentry.cache.PersistingScopeObserver;
import io.sentry.compose.gestures.ComposeGestureTargetLocator;
import io.sentry.compose.viewhierarchy.ComposeViewHierarchyExporter;
import io.sentry.internal.debugmeta.NoOpDebugMetaLoader;
import io.sentry.internal.gestures.GestureTargetLocator;
import io.sentry.internal.modules.NoOpModulesLoader;
import io.sentry.internal.viewhierarchy.ViewHierarchyExporter;
import io.sentry.protocol.SentryId;
import io.sentry.time.EpochClock;
import io.sentry.time.JavaMonotonicTicker;
import io.sentry.time.MonotonicTicker;
import io.sentry.transport.NoOpEnvelopeCache;
import io.sentry.transport.NoOpTransportGate;
import io.sentry.util.LazyEvaluator;
import io.sentry.util.LoadClass;
import io.sentry.util.Objects;
import io.sentry.util.thread.NoOpThreadChecker;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.TestOnly;

/**
 * Android Options initializer, it reads configurations from AndroidManifest and sets to the
 * SentryAndroidOptions. It also adds default values for some fields.
 */
@SuppressWarnings("Convert2MethodRef") // older AGP versions do not support method references
final class AndroidOptionsInitializer {

  static final long DEFAULT_FLUSH_TIMEOUT_MS = 4000;

  static final String SENTRY_COMPOSE_GESTURE_INTEGRATION_CLASS_NAME =
      "io.sentry.compose.gestures.ComposeGestureTargetLocator";

  static final String SENTRY_COMPOSE_VIEW_HIERARCHY_INTEGRATION_CLASS_NAME =
      "io.sentry.compose.viewhierarchy.ComposeViewHierarchyExporter";

  static final String COMPOSE_CLASS_NAME = "androidx.compose.ui.node.Owner";

  /** private ctor */
  private AndroidOptionsInitializer() {}

  /**
   * Init method of the Android Options initializer
   *
   * @param options the SentryAndroidOptions
   * @param context the Application context
   */
  @TestOnly
  static void loadDefaultAndMetadataOptions(
      final @NotNull SentryAndroidOptions options, final @NotNull Context context) {
    final ILogger logger = new AndroidLogger();
    loadDefaultAndMetadataOptions(options, context, logger, new BuildInfoProvider(logger));
  }

  /**
   * Init method of the Android Options initializer
   *
   * @param options the SentryAndroidOptions
   * @param context the Application context
   * @param logger the ILogger interface
   * @param buildInfoProvider the BuildInfoProvider interface
   */
  static void loadDefaultAndMetadataOptions(
      final @NotNull SentryAndroidOptions options,
      @NotNull Context context,
      final @NotNull ILogger logger,
      final @NotNull BuildInfoProvider buildInfoProvider) {
    Objects.requireNonNull(context, "The context is required.");

    @NotNull final Context finalContext = ContextUtils.getApplicationContext(context);

    Objects.requireNonNull(options, "The options object is required.");
    Objects.requireNonNull(logger, "The ILogger object is required.");

    // Firstly set the logger, if `debug=true` configured, logging can start asap.
    options.setLogger(logger);
    options.setFatalLogger(new AndroidFatalLogger());

    options.setDefaultScopeType(ScopeType.CURRENT);
    options.setOpenTelemetryMode(SentryOpenTelemetryMode.OFF);
    options.setDateProvider(new SentryAndroidDateProvider());
    options.getLogs().setLoggerBatchProcessorFactory(new AndroidLoggerBatchProcessorFactory());
    options.getMetrics().setMetricsBatchProcessorFactory(new AndroidMetricsBatchProcessorFactory());

    // set a lower flush timeout on Android to avoid ANRs
    options.setFlushTimeoutMillis(DEFAULT_FLUSH_TIMEOUT_MS);

    options.setFrameMetricsCollector(
        new SentryFrameMetricsCollector(finalContext, logger, buildInfoProvider));

    ManifestMetadataReader.applyMetadata(finalContext, options, buildInfoProvider);

    options.setCacheDirPath(getCacheDir(finalContext).getAbsolutePath());

    AnrProfileRotationHelper.rotate();

    readDefaultOptionValues(options, finalContext, buildInfoProvider);
    AppState.getInstance().registerLifecycleObserver(options);
    options.activate();
  }

  static void initializeIntegrationsAndProcessors(
      final @NotNull SentryAndroidOptions options,
      final @NotNull ISentryExecutorService executorService,
      final @NotNull ISentryExecutorService timerExecutorService,
      final @NotNull Context context,
      final @NotNull BuildInfoProvider buildInfoProvider,
      final @NotNull LoadClass loadClass,
      final boolean isReplayAvailable) {

    if (options.getCacheDirPath() != null
        && options.getEnvelopeDiskCache() instanceof NoOpEnvelopeCache) {
      options.setEnvelopeDiskCache(new AndroidEnvelopeCache(options, context));
    }

    if (options.getConnectionStatusProvider() instanceof NoOpConnectionStatusProvider) {
      options.setConnectionStatusProvider(
          new AndroidConnectionStatusProvider(
              context,
              options,
              buildInfoProvider,
              options.getMonotonicTicker(),
              null,
              executorService));
    }

    if (options.getCacheDirPath() != null) {
      options.addScopeObserver(new PersistingScopeObserver(options, executorService));
      options.addOptionsObserver(new PersistingOptionsObserver(options));
      final PackageInfo packageInfo = ContextUtils.getPackageInfo(context, buildInfoProvider);
      if (packageInfo != null && packageInfo.lastUpdateTime > 0) {
        options.addOptionsObserver(
            new PersistingOptionsCacheGenerationObserver(options, packageInfo.lastUpdateTime));
      }
    }

    options.addEventProcessor(new DeduplicateMultithreadedEventProcessor(options));
    options.addEventProcessor(
        new DefaultAndroidEventProcessor(context, buildInfoProvider, options));
    options.addEventProcessor(new PerformanceAndroidEventProcessor(options));
    options.addEventProcessor(
        new ScreenshotEventProcessor(options, buildInfoProvider, isReplayAvailable));
    options.addEventProcessor(new ViewHierarchyEventProcessor(options));
    options.addEventProcessor(
        new ApplicationExitInfoEventProcessor(context, options, buildInfoProvider));
    if (options.getTransportGate() instanceof NoOpTransportGate) {
      options.setTransportGate(new AndroidTransportGate(options));
    }
    // API 25 and lower may lack ISRG Root X1 (Let's Encrypt), so the SDK's own envelope uploads to
    // Sentry SaaS trust the bundled root in addition to the system ones. Self-hosted DSNs keep the
    // platform default, so Network Security Config domain-config trust anchors still apply there.
    if (buildInfoProvider.getSdkInfoVersion() <= Build.VERSION_CODES.N_MR1
        && options.getSslSocketFactory() == null
        && SentryRootCaSslSocketFactory.isSentrySaasDsn(options.getDsn())) {
      options.setSslSocketFactory(new SentryRootCaSslSocketFactory(options.getLogger()));
    }

    final @NotNull AppStartMetrics appStartMetrics = AppStartMetrics.getInstance();
    options.setAppStartExtender(appStartMetrics.getAppStartExtension());

    if (options.getModulesLoader() instanceof NoOpModulesLoader) {
      options.setModulesLoader(
          new AssetsModulesLoader(context, options.getLogger(), executorService));
    }
    if (options.getDebugMetaLoader() instanceof NoOpDebugMetaLoader) {
      options.setDebugMetaLoader(new AssetsDebugMetaLoader(context, options.getLogger()));
    }
    if (options.getVersionDetector() instanceof NoopVersionDetector) {
      options.setVersionDetector(new DefaultVersionDetector(options));
    }

    final @NotNull LazyEvaluator<Boolean> isAndroidXScrollViewAvailable =
        loadClass.isClassAvailableLazy("androidx.core.view.ScrollingView", options);
    final boolean isComposeUpstreamAvailable =
        loadClass.isClassAvailable(COMPOSE_CLASS_NAME, options);

    if (options.getGestureTargetLocators().isEmpty()) {
      final List<GestureTargetLocator> gestureTargetLocators = new ArrayList<>(2);
      gestureTargetLocators.add(new AndroidViewGestureTargetLocator(isAndroidXScrollViewAvailable));

      final boolean isComposeAvailable =
          (isComposeUpstreamAvailable
              && loadClass.isClassAvailable(
                  SENTRY_COMPOSE_GESTURE_INTEGRATION_CLASS_NAME, options));

      if (isComposeAvailable) {
        gestureTargetLocators.add(new ComposeGestureTargetLocator(options.getLogger()));
      }
      options.setGestureTargetLocators(gestureTargetLocators);
    }

    if (options.getViewHierarchyExporters().isEmpty()
        && isComposeUpstreamAvailable
        && loadClass.isClassAvailable(
            SENTRY_COMPOSE_VIEW_HIERARCHY_INTEGRATION_CLASS_NAME, options)) {

      final List<ViewHierarchyExporter> viewHierarchyExporters = new ArrayList<>(1);
      viewHierarchyExporters.add(new ComposeViewHierarchyExporter(options.getLogger()));
      options.setViewHierarchyExporters(viewHierarchyExporters);
    }

    if (options.getThreadChecker() instanceof NoOpThreadChecker) {
      options.setThreadChecker(AndroidThreadChecker.getInstance());
    }
    @Nullable IDebugManager debugManager = options.getDebugManager();
    if (debugManager == null) {
      debugManager = new AndroidDebugManager();
      options.setDebugManager(debugManager);
    }
    setupHangManager(options, executorService, debugManager);
    if (options.getSocketTagger() instanceof NoOpSocketTagger) {
      options.setSocketTagger(AndroidSocketTagger.getInstance());
    }

    if (options.getPerformanceCollectors().isEmpty()) {
      options.addPerformanceCollector(new AndroidMemoryCollector());
      options.addPerformanceCollector(new AndroidCpuCollector(options.getLogger()));
      options.addPerformanceCollector(
          new SpanFrameMetricsCollector(
              options,
              Objects.requireNonNull(
                  options.getFrameMetricsCollector(),
                  "options.getFrameMetricsCollector is required")));
    }
    if (options.getCompositePerformanceCollector() instanceof NoOpCompositePerformanceCollector) {
      options.setCompositePerformanceCollector(
          new DefaultCompositePerformanceCollector(options, timerExecutorService));
    }

    if (isReplayAvailable
        && options.getReplayController().getBreadcrumbConverter()
            instanceof NoOpReplayBreadcrumbConverter) {
      options
          .getReplayController()
          .setBreadcrumbConverter(new DefaultReplayBreadcrumbConverter(options));
    }

    // Check if the profiler was already instantiated in the app start.
    // We use the Android profiler, that uses a global start/stop api, so we need to preserve the
    // state of the profiler, and it's only possible retaining the instance.
    final @Nullable ITransactionProfiler appStartTransactionProfiler;
    final @Nullable IContinuousProfiler appStartContinuousProfiler;
    try (final @NotNull ISentryLifecycleToken ignored = AppStartMetrics.staticLock.acquire()) {
      appStartTransactionProfiler = appStartMetrics.getAppStartProfiler();
      appStartContinuousProfiler = appStartMetrics.getAppStartContinuousProfiler();
      appStartMetrics.setAppStartProfiler(null);
      appStartMetrics.setAppStartContinuousProfiler(null);
    }

    setupProfiler(
        options,
        executorService,
        context,
        buildInfoProvider,
        appStartTransactionProfiler,
        appStartContinuousProfiler,
        options.getCompositePerformanceCollector());
  }

  /** Setup the correct profiler (transaction or continuous) based on the options. */
  @SuppressLint("NewApi")
  @SuppressWarnings("deprecation")
  private static void setupProfiler(
      final @NotNull SentryAndroidOptions options,
      final @NotNull ISentryExecutorService executorService,
      final @NotNull Context context,
      final @NotNull BuildInfoProvider buildInfoProvider,
      final @Nullable ITransactionProfiler appStartTransactionProfiler,
      final @Nullable IContinuousProfiler appStartContinuousProfiler,
      final @NotNull CompositePerformanceCollector performanceCollector) {
    final boolean isPerfettoAvailable =
        buildInfoProvider.getSdkInfoVersion() >= Build.VERSION_CODES.VANILLA_ICE_CREAM;
    boolean isTransactionProfilingRequested =
        options.isProfilingEnabled() || options.getProfilesSampleRate() != null;
    final @Nullable Double profileSessionSampleRate = options.getProfileSessionSampleRate();
    if (isPerfettoAvailable
        && profileSessionSampleRate != null
        && profileSessionSampleRate > 0
        && isTransactionProfilingRequested) {
      options
          .getLogger()
          .log(
              SentryLevel.WARNING,
              "Both transaction and UI profiling are configured. UI profiling takes precedence "
                  + "on API 35 and newer. profilesSampleRate and profilesSampler will be ignored.");
      options.setProfilesSampleRate(null);
      options.setProfilesSampler(null);
      isTransactionProfilingRequested = false;
    }
    if (isTransactionProfilingRequested && options.isEnableLegacyProfiling()) {
      options
          .getLogger()
          .log(
              SentryLevel.WARNING,
              "The legacy Android profiler is enabled. It is deprecated and will be removed "
                  + "in version 10.");
      options.setContinuousProfiler(NoOpContinuousProfiler.getInstance());
      // This is a safeguard, but it should never happen, as the app start profiler should be the
      // continuous one.
      if (appStartContinuousProfiler != null) {
        appStartContinuousProfiler.close(true);
      }
      if (appStartTransactionProfiler != null) {
        options.setTransactionProfiler(appStartTransactionProfiler);
      } else {
        options.setTransactionProfiler(
            new AndroidTransactionProfiler(
                context,
                buildInfoProvider,
                Objects.requireNonNull(
                    options.getFrameMetricsCollector(),
                    "options.getFrameMetricsCollector is required"),
                options.getLogger(),
                options.getProfilingTracesDirPath(),
                options.isProfilingEnabled(),
                options.getProfilingTracesHz(),
                executorService,
                options.getEpochClock(),
                options.getMonotonicTicker()));
      }
      return;
    }

    options.setTransactionProfiler(NoOpTransactionProfiler.getInstance());
    if (appStartTransactionProfiler != null) {
      appStartTransactionProfiler.close();
    }
    if (isTransactionProfilingRequested) {
      options
          .getLogger()
          .log(
              SentryLevel.WARNING,
              "Transaction-based profiling (profilesSampleRate/profilesSampler) is disabled "
                  + "because enableLegacyProfiling is false. Transaction-based profiling always "
                  + "uses the legacy profiler and is not supported by Perfetto. To continue "
                  + "using it, explicitly set enableLegacyProfiling to true. The legacy profiler "
                  + "is deprecated and will be removed in version 10.");
    }

    if (appStartContinuousProfiler != null && options.isEnableLegacyProfiling()) {
      options.setContinuousProfiler(appStartContinuousProfiler);
      // If the profiler is running, we start the performance collector too, otherwise we'd miss
      // measurements in app launch profiles
      final @NotNull SentryId chunkId = appStartContinuousProfiler.getChunkId();
      if (appStartContinuousProfiler.isRunning() && !chunkId.equals(SentryId.EMPTY_ID)) {
        performanceCollector.start(chunkId.toString());
      }
    } else {
      if (appStartContinuousProfiler != null) {
        appStartContinuousProfiler.close(true);
      }
      final @NotNull SentryFrameMetricsCollector frameMetricsCollector =
          Objects.requireNonNull(
              options.getFrameMetricsCollector(), "options.getFrameMetricsCollector is required");
      if (isPerfettoAvailable) {
        if (options.isContinuousProfilingEnabled()) {
          final @NotNull Context appContext = ContextUtils.getApplicationContext(context);
          options.setContinuousProfiler(
              new PerfettoContinuousProfiler(
                  options.getLogger(),
                  frameMetricsCollector,
                  () -> executorService,
                  () -> new PerfettoProfiler(appContext, options.getLogger(), executorService),
                  options.getEpochClock(),
                  options.getMonotonicTicker()));
          // Report adoption of the Perfetto continuous profiling backend (API 35+).
          addIntegrationToSdkVersion("PerfettoContinuousProfiling");
        }
      } else if (options.isEnableLegacyProfiling()) {
        options
            .getLogger()
            .log(
                SentryLevel.WARNING,
                "The legacy Android profiler is enabled. It is deprecated and will be removed "
                    + "in version 10.");
        options.setContinuousProfiler(
            new AndroidContinuousProfiler(
                buildInfoProvider,
                frameMetricsCollector,
                options.getLogger(),
                options.getProfilingTracesDirPath(),
                options.getProfilingTracesHz(),
                () -> executorService,
                options.getEpochClock(),
                options.getMonotonicTicker()));
      } else if (options.isContinuousProfilingEnabled()) {
        options
            .getLogger()
            .log(
                SentryLevel.WARNING,
                "Continuous profiling is unavailable below API 35 unless the deprecated "
                    + "enableLegacyProfiling option is explicitly set to true.");
      }
    }
  }

  static void installDefaultIntegrations(
      final @NotNull Context context,
      final @NotNull SentryAndroidOptions options,
      final @NotNull BuildInfoProvider buildInfoProvider,
      final @NotNull LoadClass loadClass,
      final boolean isFragmentAvailable,
      final boolean isTimberAvailable,
      final boolean isReplayAvailable,
      final boolean isDistributionAvailable) {

    // Integration MUST NOT cache option values in ctor, as they will be configured later by the
    // user

    // Only AndroidEnvelopeCache writes startup_crash, and its envelopes live in cache/.
    LazyEvaluator<Boolean> startupCrashMarkerEvaluator =
        new LazyEvaluator<>(() -> AndroidEnvelopeCache.hasStartupCrashMarker(options));
    final CountDownLatch priorityFilesProcessed = new CountDownLatch(1);

    options.addIntegration(
        new SendCachedEnvelopeIntegration(
            new SendFireAndForgetEnvelopeSender(
                () -> options.getCacheDirPath(), () -> priorityFilesProcessed.countDown()),
            startupCrashMarkerEvaluator,
            priorityFilesProcessed));

    // Integrations are registered in the same order. NDK before adding Watch outbox,
    // because sentry-native move files around and we don't want to watch that.
    // the outproc backend builds on the inproc one, so it goes first, and quietly
    Class<?> sentryNdkClass = loadClass.loadClass(SENTRY_NDK_OUTPROC_CLASS_NAME, null);
    if (sentryNdkClass == null) {
      sentryNdkClass = loadClass.loadClass(SENTRY_NDK_CLASS_NAME, options.getLogger());
    }
    options.addIntegration(new NdkIntegration(context, sentryNdkClass));

    if (buildInfoProvider.getSdkInfoVersion() >= Build.VERSION_CODES.S) {
      options.addIntegration(new TombstoneIntegration(context));
    }

    if (buildInfoProvider.getSdkInfoVersion() >= Build.VERSION_CODES.CINNAMON_BUN) {
      options.addIntegration(new MemoryLimiterIntegration(context, buildInfoProvider));
    }

    // this integration uses android.os.FileObserver, we can't move to sentry
    // before creating a pure java impl.
    options.addIntegration(EnvelopeFileObserverIntegration.getOutboxFileObserver());

    // Send cached envelopes from outbox path
    // this should be executed after NdkIntegration because sentry-native move files on init.
    // and we'd like to send them right away.
    // Don't share startupCrashMarkerEvaluator here: the marker is only written for cache/, and
    // blocking outbox on the same single-threaded executor would stall Sentry.init behind the
    // background cache drain.
    options.addIntegration(
        new SendCachedEnvelopeIntegration(
            new SendFireAndForgetOutboxSender(() -> options.getOutboxPath()),
            new LazyEvaluator<>(() -> false)));

    // AppLifecycleIntegration has to be installed before AnrIntegration, because AnrIntegration
    // relies on AppState set by it
    options.addIntegration(new AppLifecycleIntegration());
    // AnrIntegration must be installed before ReplayIntegration, as ReplayIntegration relies on
    // it to set the replayId in case of an ANR
    options.addIntegration(AnrIntegrationFactory.create(context, buildInfoProvider));

    options.addIntegration(new AnrProfilingIntegration());
    installAnrWarningListenerIntegration(context, options, buildInfoProvider);
    // Below API 30, AnrIntegration reports the same hangs.
    if (buildInfoProvider.getSdkInfoVersion() >= Build.VERSION_CODES.R) {
      options.addIntegration(new NonFatalAnrIntegration());
    }

    // registerActivityLifecycleCallbacks is only available if Context is an AppContext
    if (context instanceof Application) {
      options.addIntegration(
          new ActivityLifecycleIntegration((Application) context, buildInfoProvider));
      options.addIntegration(new ActivityBreadcrumbsIntegration((Application) context));
      options.addIntegration(new UserInteractionIntegration((Application) context, loadClass));
      options.addIntegration(new FeedbackShakeIntegration((Application) context));
      if (isFragmentAvailable) {
        options.addIntegration(new FragmentLifecycleIntegration((Application) context, true, true));
      }
    } else {
      options
          .getLogger()
          .log(
              SentryLevel.WARNING,
              "ActivityLifecycle, FragmentLifecycle and UserInteraction Integrations need an Application class to be installed.");
    }

    if (isTimberAvailable) {
      options.addIntegration(
          new SentryTimberIntegration(() -> options.getTimberLogCaptureEnabled()));
    }
    options.addIntegration(new AppComponentsBreadcrumbsIntegration(context));
    options.addIntegration(new SystemEventsBreadcrumbsIntegration(context));
    options.addIntegration(new NetworkBreadcrumbsIntegration(context, buildInfoProvider));
    if (isReplayAvailable) {
      final ReplayIntegration replay = new ReplayIntegration(context);
      options.addIntegration(replay);
      options.setReplayController(replay);
    }
    if (isDistributionAvailable) {
      final DistributionIntegration distribution = new DistributionIntegration(context);
      options.setDistributionController(distribution);
      options.addIntegration(distribution);
    }
    options
        .getFeedbackOptions()
        .setFormHandler(new SentryAndroidOptions.AndroidUserFeedbackFormHandler());
  }

  private static void setupHangManager(
      final @NotNull SentryAndroidOptions options,
      final @NotNull ISentryExecutorService executorService,
      final @NotNull IDebugManager debugManager) {
    if (options.getCacheDirPath() == null || options.getHangManager() != null) {
      return;
    }
    final @NotNull Looper mainLooper = Looper.getMainLooper();
    final @NotNull ThreadPoster mainThreadPoster = new HandlerThreadPoster(new Handler(mainLooper));
    // options.getMonotonicTicker() counts device sleep, which would read as a hang.
    final @NotNull MonotonicTicker ticker = JavaMonotonicTicker.getInstance();
    final @NotNull EpochClock epochClock = options.getEpochClock();
    final @NotNull HangManager manager =
        new HangManager(
            options,
            executorService,
            AppState.getInstance(),
            ticker,
            epochClock,
            HangManager.DEFAULT_POLLING_INTERVAL_MS,
            HangManager.DEFAULT_MAX_RECORDING_TIME_MS,
            HangManager.DEFAULT_EXECUTOR_FACTORY,
            new ThreadHangSignal(
                ticker,
                debugManager,
                mainThreadPoster,
                HangManager.DEFAULT_SUSPICIOUS_THRESHOLD_MS),
            Collections.singletonList(
                new HangCollectorSetup<>(
                    new ThreadSampleCollector(mainLooper.getThread()),
                    (stackTrace, record) -> record.addStackTrace(stackTrace),
                    new AnrProfileStore(options))));
    options.setHangManager(manager);
  }

  // Lint does not recognize the buildInfoProvider check as an API 37 guard, and NewApi cannot be
  // suppressed on a local variable, so the guarded call gets its own method.
  @SuppressLint("NewApi")
  private static void installAnrWarningListenerIntegration(
      final @NotNull Context context,
      final @NotNull SentryAndroidOptions options,
      final @NotNull BuildInfoProvider buildInfoProvider) {
    if (buildInfoProvider.getSdkInfoVersion() >= Build.VERSION_CODES.CINNAMON_BUN) {
      options.addIntegration(new AnrWarningListenerIntegration(context, buildInfoProvider));
    }
  }

  /**
   * Reads and sets default option values that are Android specific like release and inApp
   *
   * @param options the SentryAndroidOptions
   * @param context the Android context methods
   */
  private static void readDefaultOptionValues(
      final @NotNull SentryAndroidOptions options,
      final @NotNull Context context,
      final @NotNull BuildInfoProvider buildInfoProvider) {
    final @Nullable PackageInfo packageInfo =
        ContextUtils.getPackageInfo(context, buildInfoProvider);
    if (packageInfo != null) {
      // Sets App's release if not set by Manifest
      if (options.getRelease() == null) {
        options.setRelease(
            getSentryReleaseVersion(
                packageInfo, ContextUtils.getVersionCode(packageInfo, buildInfoProvider)));
      }

      // Sets the App's package name as InApp
      final String packageName = packageInfo.packageName;
      if (packageName != null && !packageName.startsWith("android.")) {
        options.addInAppInclude(packageName);
      }
    }

    if (options.getDistinctId() == null) {
      try {
        options.setDistinctId(Installation.id(context));
      } catch (RuntimeException e) {
        options.getLogger().log(SentryLevel.ERROR, "Could not generate distinct Id.", e);
      }
    }
  }

  /**
   * Returns the sentry release version (eg io.sentry.sample@1.0.0+10000) -
   * packageName@versionName+buildVersion
   *
   * @param packageInfo the PackageInfo
   * @param versionCode the versionCode
   * @return the sentry release version as a String
   */
  private static @NotNull String getSentryReleaseVersion(
      final @NotNull PackageInfo packageInfo, final @NotNull String versionCode) {
    return packageInfo.packageName + "@" + packageInfo.versionName + "+" + versionCode;
  }

  /**
   * Retrieve the Sentry cache dir.
   *
   * @param context the Application context
   */
  @HybridSdkApi
  static @NotNull File getCacheDir(final @NotNull Context context) {
    return new File(context.getCacheDir(), "sentry");
  }
}
