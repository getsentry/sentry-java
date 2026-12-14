package io.sentry.android.core.internal.modules;

import android.content.Context;
import io.sentry.ILogger;
import io.sentry.ISentryExecutorService;
import io.sentry.SentryLevel;
import io.sentry.SentryOptions;
import io.sentry.android.core.ContextUtils;
import io.sentry.internal.LegacyOptionsBridge;
import io.sentry.internal.modules.ModulesLoader;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import java.util.TreeMap;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;

@ApiStatus.Internal
public final class AssetsModulesLoader extends ModulesLoader {

  private final @NotNull Context context;

  /**
   * @deprecated reads the executor from the deprecated {@link SentryOptions#getExecutorService()};
   *     it will be removed in 9.0.
   */
  @Deprecated
  public AssetsModulesLoader(final @NotNull Context context, final @NotNull SentryOptions options) {
    this(context, options.getLogger(), LegacyOptionsBridge.executorOf(options));
  }

  @SuppressWarnings("FutureReturnValueIgnored")
  public AssetsModulesLoader(
      final @NotNull Context context,
      final @NotNull ILogger logger,
      final @NotNull ISentryExecutorService executorService) {
    super(logger);
    this.context = ContextUtils.getApplicationContext(context);

    // pre-load modules on a bg thread to avoid doing so on the main thread in case of a crash/error
    try {
      executorService.submit(() -> {
        getOrLoadModules();
      });
    } catch (Throwable e) {
      logger.log(SentryLevel.ERROR, "AssetsModulesLoader submit failed", e);
    }
  }

  @Override
  protected Map<String, String> loadModules() {
    final Map<String, String> modules = new TreeMap<>();

    try (final InputStream stream = context.getAssets().open(EXTERNAL_MODULES_FILENAME)) {
      return parseStream(stream);
    } catch (FileNotFoundException e) {
      logger.log(SentryLevel.INFO, "%s file was not found.", EXTERNAL_MODULES_FILENAME);
    } catch (IOException e) {
      logger.log(SentryLevel.ERROR, "Error extracting modules.", e);
    }
    return modules;
  }
}
