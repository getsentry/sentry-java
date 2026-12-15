package io.sentry.android.core;

import android.annotation.SuppressLint;
import android.app.Application;
import android.content.Context;
import android.os.Build;
import android.os.Process;
import android.os.SystemClock;
import android.os.Trace;
import io.sentry.ILogger;
import io.sentry.IScopes;
import io.sentry.ISentryExecutorService;
import io.sentry.ISentryLifecycleToken;
import io.sentry.Integration;
import io.sentry.Sentry;
import io.sentry.SentryLevel;
import io.sentry.SentryOptions;
import io.sentry.Session;
import io.sentry.android.core.internal.time.AndroidMonotonicTicker;
import io.sentry.android.core.performance.AppStartMetrics;
import io.sentry.android.core.performance.TimeSpan;
import io.sentry.android.fragment.FragmentLifecycleIntegration;
import io.sentry.android.timber.SentryTimberIntegration;
import io.sentry.internal.InternalServices;
import io.sentry.internal.LegacyOptionsBridge;
import io.sentry.time.Stopwatch;
import io.sentry.util.AutoClosableReentrantLock;
import io.sentry.util.ExceptionUtils;
import io.sentry.util.FileUtils;
import io.sentry.util.LoadClass;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/** Sentry initialization class */
public final class SentryAndroid {

  // SystemClock.uptimeMillis() isn't affected by phone provider or clock changes.
  private static final long sdkInitMillis = SystemClock.uptimeMillis();

  // There are no options to take the ticker from at class load.
  private static final @NotNull Stopwatch sdkInitStopwatch =
      Stopwatch.started(AndroidMonotonicTicker.getInstance());

  static final String SENTRY_FRAGMENT_INTEGRATION_CLASS_NAME =
      "io.sentry.android.fragment.FragmentLifecycleIntegration";

  static final String SENTRY_TIMBER_INTEGRATION_CLASS_NAME =
      "io.sentry.android.timber.SentryTimberIntegration";

  static final String SENTRY_REPLAY_INTEGRATION_CLASS_NAME =
      "io.sentry.android.replay.ReplayIntegration";

  static final String SENTRY_DISTRIBUTION_INTEGRATION_CLASS_NAME =
      "io.sentry.android.distribution.DistributionIntegration";

  private static final String TIMBER_CLASS_NAME = "timber.log.Timber";
  private static final String FRAGMENT_CLASS_NAME =
      "androidx.fragment.app.FragmentManager$FragmentLifecycleCallbacks";

  // the process of SentryNdkCrashService in sentry-android-ndk-outproc
  private static final String NDK_CRASH_SERVICE_PROCESS_SUFFIX = ".sentry_ndk_crash";

  static final @NotNull AutoClosableReentrantLock staticLock = new AutoClosableReentrantLock();

  private SentryAndroid() {}

  /**
   * Sentry initialization method if auto-init is disabled
   *
   * @param context Application. context
   */
  public static void init(@NotNull final Context context) {
    init(context, new AndroidLogger());
  }

  /**
   * Sentry initialization with a custom logger
   *
   * @param context Application. context
   * @param logger your custom logger that implements ILogger
   */
  public static void init(@NotNull final Context context, @NotNull ILogger logger) {
    init(context, logger, options -> {});
  }

  /**
   * Sentry initialization with a configuration handler that may override the default options
   *
   * <p>If the configuration handler throws, init continues with the options it set before it
   * failed. Fatal errors such as {@link OutOfMemoryError} are rethrown instead. The failure is only
   * logged at ERROR level through the SDK logger, which prints only when debug is enabled, e.g.
   * through the {@code io.sentry.debug} manifest entry.
   *
   * @param context Application. context
   * @param configuration Sentry.OptionsConfiguration configuration handler
   */
  public static void init(
      @NotNull final Context context,
      @NotNull Sentry.OptionsConfiguration<SentryAndroidOptions> configuration) {
    init(context, new AndroidLogger(), configuration);
  }

  /**
   * Sentry initialization with a configuration handler and custom logger
   *
   * <p>If the configuration handler throws, init continues with the options it set before it
   * failed. Fatal errors such as {@link OutOfMemoryError} are rethrown instead. The failure is only
   * logged at ERROR level through the SDK logger, which prints only when debug is enabled, e.g.
   * through the {@code io.sentry.debug} manifest entry.
   *
   * @param context Application. context
   * @param logger your custom logger that implements ILogger
   * @param configuration Sentry.OptionsConfiguration configuration handler
   */
  public static void init(
      @NotNull final Context context,
      @NotNull ILogger logger,
      @NotNull Sentry.OptionsConfiguration<SentryAndroidOptions> configuration) {
    init(context, logger, (options, services) -> configuration.configure(options));
  }

  @SuppressLint("NewApi")
  static void init(
      @NotNull final Context context,
      @NotNull ILogger logger,
      @NotNull InternalSentrySdk.OptionsAndServicesConfiguration configuration) {
    if (isNdkCrashServiceProcess()) {
      logger.log(
          SentryLevel.DEBUG, "Skipping SentryAndroid.init in the NDK crash service process.");
      return;
    }

    // Started before acquiring the lock so it stays balanced with the endSection() in the finally
    // even if acquire() throws.
    Trace.beginSection("SentryAndroid.init");
    try (final @NotNull ISentryLifecycleToken ignored = staticLock.acquire()) {
      final @NotNull InternalServices.Builder services = InternalServices.builder();
      Sentry.init(
          new SentryAndroidOptionsContainer(),
          options -> {
            final LoadClass classLoader = new LoadClass();
            final boolean isTimberUpstreamAvailable =
                classLoader.isClassAvailable(TIMBER_CLASS_NAME, options);
            final boolean isFragmentUpstreamAvailable =
                classLoader.isClassAvailable(FRAGMENT_CLASS_NAME, options);
            final boolean isFragmentAvailable =
                (isFragmentUpstreamAvailable
                    && classLoader.isClassAvailable(
                        SENTRY_FRAGMENT_INTEGRATION_CLASS_NAME, options));
            final boolean isTimberAvailable =
                (isTimberUpstreamAvailable
                    && classLoader.isClassAvailable(SENTRY_TIMBER_INTEGRATION_CLASS_NAME, options));
            final boolean isReplayAvailable =
                classLoader.isClassAvailable(SENTRY_REPLAY_INTEGRATION_CLASS_NAME, options);
            final boolean isDistributionAvailable =
                classLoader.isClassAvailable(SENTRY_DISTRIBUTION_INTEGRATION_CLASS_NAME, options);

            final BuildInfoProvider buildInfoProvider = new BuildInfoProvider(logger);
            final LoadClass loadClass = new LoadClass();

            AndroidOptionsInitializer.loadDefaultAndMetadataOptions(
                options, context, logger, buildInfoProvider);

            // We install the default integrations before the option configuration, so that the user
            // can remove any of them. Integrations will not evaluate the options immediately, but
            // will use them later, after being configured.
            AndroidOptionsInitializer.installDefaultIntegrations(
                context,
                options,
                buildInfoProvider,
                loadClass,
                isFragmentAvailable,
                isTimberAvailable,
                isReplayAvailable,
                isDistributionAvailable);

            try {
              configuration.configure(options, services);
            } catch (LinkageError e) {
              // The callback can touch options of optional modules that are missing or have an
              // incompatible version, e.g. session replay's masking options. Init continues with
              // the options set before it failed.
              options
                  .getLogger()
                  .log(
                      SentryLevel.ERROR,
                      "Error in the 'OptionsConfiguration.configure' callback.",
                      e);
            } catch (Throwable t) {
              // The callback is the app's or a hybrid SDK's own code, so we can't know what it
              // throws. Init continues with the options set before it failed.
              ExceptionUtils.rethrowIfFatal(t);
              options
                  .getLogger()
                  .log(
                      SentryLevel.ERROR,
                      "Error in the 'OptionsConfiguration.configure' callback.",
                      t);
            }

            // if SentryPerformanceProvider was disabled or removed,
            // we set the app start / sdk init time here instead
            final @NotNull AppStartMetrics appStartMetrics = AppStartMetrics.getInstance();
            final @NotNull TimeSpan appStartTimeSpan = appStartMetrics.getAppStartTimeSpan();
            if (appStartTimeSpan.hasNotStarted()) {
              appStartTimeSpan.setStartedAt(Process.getStartUptimeMillis());
            }
            if (context.getApplicationContext() instanceof Application) {
              appStartMetrics.registerLifecycleCallbacks(
                  (Application) context.getApplicationContext());
            }
            final @NotNull TimeSpan sdkInitTimeSpan = appStartMetrics.getSdkInitTimeSpan();
            if (sdkInitTimeSpan.hasNotStarted()) {
              sdkInitTimeSpan.setStartedAt(sdkInitMillis);
              appStartMetrics.setSdkInitStopwatch(sdkInitStopwatch);
            }

            // Created before the integrations and processors, which start using it right away.
            final @NotNull ISentryExecutorService executorService =
                LegacyOptionsBridge.executorOrNew(options);
            services.executorService(executorService);

            AndroidOptionsInitializer.initializeIntegrationsAndProcessors(
                options,
                executorService,
                services,
                context,
                buildInfoProvider,
                loadClass,
                isReplayAvailable);

            deduplicateIntegrations(options, isFragmentAvailable, isTimberAvailable);
          },
          services,
          true);

      final @NotNull IScopes scopes = Sentry.getCurrentScopes();
      if (ContextUtils.isForegroundImportance()) {
        if (scopes.getOptions().isEnableAutoSessionTracking()) {
          // The LifecycleWatcher of AppLifecycleIntegration may already started a session
          // so only start a session if it's not already started
          // This e.g. happens on React Native, or e.g. on deferred SDK init
          final AtomicBoolean sessionStarted = new AtomicBoolean(false);
          scopes.configureScope(scope -> {
            final @Nullable Session currentSession = scope.getSession();
            if (currentSession != null && currentSession.getStarted() != null) {
              sessionStarted.set(true);
            }
          });
          if (!sessionStarted.get()) {
            scopes.startSession();
          }
        }
        scopes.getOptions().getReplayController().onAppForegrounded(true);
      }
    } catch (IllegalAccessException e) {
      logger.log(SentryLevel.FATAL, "Fatal error during SentryAndroid.init(...)", e);

      // This is awful. Should we have this all on the interface and let the caller deal with these?
      // They mean bug in the SDK.
      throw new RuntimeException("Failed to initialize Sentry's SDK", e);
    } catch (InstantiationException e) {
      logger.log(SentryLevel.FATAL, "Fatal error during SentryAndroid.init(...)", e);

      throw new RuntimeException("Failed to initialize Sentry's SDK", e);
    } catch (NoSuchMethodException e) {
      logger.log(SentryLevel.FATAL, "Fatal error during SentryAndroid.init(...)", e);

      throw new RuntimeException("Failed to initialize Sentry's SDK", e);
    } catch (InvocationTargetException e) {
      logger.log(SentryLevel.FATAL, "Fatal error during SentryAndroid.init(...)", e);

      throw new RuntimeException("Failed to initialize Sentry's SDK", e);
    } finally {
      Trace.endSection();
    }
  }

  /**
   * Deduplicate potentially duplicated Fragment and Timber integrations, which can be added
   * automatically by our SDK as well as by the user. The user's ones (provided last in the
   * options.integrations list) win over ours.
   *
   * @param options SentryOptions to retrieve integrations from
   */
  private static void deduplicateIntegrations(
      final @NotNull SentryOptions options,
      final boolean isFragmentAvailable,
      final boolean isTimberAvailable) {

    final List<Integration> timberIntegrations = new ArrayList<>();
    final List<Integration> fragmentIntegrations = new ArrayList<>();
    final List<Integration> systemEventsIntegrations = new ArrayList<>();

    for (final Integration integration : options.getIntegrations()) {
      if (isFragmentAvailable) {
        if (integration instanceof FragmentLifecycleIntegration) {
          fragmentIntegrations.add(integration);
        }
      }
      if (isTimberAvailable) {
        if (integration instanceof SentryTimberIntegration) {
          timberIntegrations.add(integration);
        }
      }
      if (integration instanceof SystemEventsBreadcrumbsIntegration) {
        systemEventsIntegrations.add(integration);
      }
    }

    if (fragmentIntegrations.size() > 1) {
      for (int i = 0; i < fragmentIntegrations.size() - 1; i++) {
        final Integration integration = fragmentIntegrations.get(i);
        options.getIntegrations().remove(integration);
      }
    }

    if (timberIntegrations.size() > 1) {
      for (int i = 0; i < timberIntegrations.size() - 1; i++) {
        final Integration integration = timberIntegrations.get(i);
        options.getIntegrations().remove(integration);
      }
    }

    if (systemEventsIntegrations.size() > 1) {
      for (int i = 0; i < systemEventsIntegrations.size() - 1; i++) {
        final Integration integration = systemEventsIntegrations.get(i);
        options.getIntegrations().remove(integration);
      }
    }
  }

  @SuppressLint("NewApi")
  private static boolean isNdkCrashServiceProcess() {
    if (!new LoadClass()
        .isClassAvailable(NdkIntegration.SENTRY_NDK_OUTPROC_CLASS_NAME, (ILogger) null)) {
      return false;
    }
    final @Nullable String processName =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
            ? Application.getProcessName()
            : readProcessName();
    return processName != null && processName.endsWith(NDK_CRASH_SERVICE_PROCESS_SUFFIX);
  }

  // argv[0] of an app process is its process name
  private static @Nullable String readProcessName() {
    try {
      final @Nullable String cmdline = FileUtils.readText(new File("/proc/self/cmdline"));
      if (cmdline == null) {
        return null;
      }
      final int end = cmdline.indexOf('\0');
      return end >= 0 ? cmdline.substring(0, end) : cmdline;
    } catch (IOException e) {
      return null;
    }
  }
}
