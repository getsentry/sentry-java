package io.sentry.android.ndk;

import io.sentry.Attachment;
import io.sentry.Breadcrumb;
import io.sentry.DateUtils;
import io.sentry.IScope;
import io.sentry.ISentryExecutorService;
import io.sentry.ScopeObserverAdapter;
import io.sentry.SentryLevel;
import io.sentry.SentryOptions;
import io.sentry.SpanContext;
import io.sentry.internal.LegacyOptionsBridge;
import io.sentry.ndk.INativeScope;
import io.sentry.ndk.NativeScope;
import io.sentry.protocol.User;
import io.sentry.util.ExceptionUtils;
import io.sentry.util.Objects;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

@ApiStatus.Internal
public final class NdkScopeObserver extends ScopeObserverAdapter {

  private final @NotNull SentryOptions options;
  private final @NotNull ISentryExecutorService executorService;
  private final @NotNull INativeScope nativeScope;

  /**
   * @deprecated reads the executor from the deprecated {@link SentryOptions#getExecutorService()};
   *     it will be removed in 9.0.
   */
  @Deprecated
  public NdkScopeObserver(final @NotNull SentryOptions options) {
    this(options, LegacyOptionsBridge.executorOf(options));
  }

  public NdkScopeObserver(
      final @NotNull SentryOptions options, final @NotNull ISentryExecutorService executorService) {
    this(options, executorService, new NativeScope());
  }

  NdkScopeObserver(
      final @NotNull SentryOptions options,
      final @NotNull ISentryExecutorService executorService,
      final @NotNull INativeScope nativeScope) {
    this.options = Objects.requireNonNull(options, "The SentryOptions object is required.");
    this.executorService =
        Objects.requireNonNull(executorService, "The executor service is required.");
    this.nativeScope = Objects.requireNonNull(nativeScope, "The NativeScope object is required.");
  }

  @Override
  public void setUser(final @Nullable User user) {
    try {
      executorService.submit(() -> {
        if (user == null) {
          // remove user if its null
          nativeScope.removeUser();
        } else {
          nativeScope.setUser(
              user.getId(), user.getEmail(), user.getIpAddress(), user.getUsername());
        }
      });
    } catch (Throwable e) {
      options.getLogger().log(SentryLevel.ERROR, e, "Scope sync setUser has an error.");
    }
  }

  @Override
  public void setEnvironment(@Nullable String environment) {
    try {
      executorService.submit(() -> nativeScope.setEnvironment(environment));
    } catch (RejectedExecutionException e) {
      options.getLogger().log(SentryLevel.ERROR, e, "Scope sync setEnvironment has an error.");
    }
  }

  @Override
  public void addBreadcrumb(final @NotNull Breadcrumb crumb) {
    try {
      executorService.submit(() -> {
        String level = null;
        if (crumb.getLevel() != null) {
          level = crumb.getLevel().name().toLowerCase(Locale.ROOT);
        }
        final String timestamp = DateUtils.getTimestamp(crumb.getTimestamp());

        String data = null;
        try {
          final Map<String, Object> dataRef = crumb.getData();
          if (!dataRef.isEmpty()) {
            data = LegacyOptionsBridge.serializerOf(options).serialize(dataRef);
          }
        } catch (Throwable e) {
          // The data can hold any object the app put there, and the serializer reads it
          // reflectively, so we can't know what it throws. The breadcrumb is synced to the
          // native scope without its data.
          ExceptionUtils.rethrowIfFatal(e);
          options.getLogger().log(SentryLevel.ERROR, e, "Breadcrumb data is not serializable.");
        }

        nativeScope.addBreadcrumb(
            level, crumb.getMessage(), crumb.getCategory(), crumb.getType(), timestamp, data);
      });
    } catch (Throwable e) {
      options.getLogger().log(SentryLevel.ERROR, e, "Scope sync addBreadcrumb has an error.");
    }
  }

  @Override
  public void setTag(final @NotNull String key, final @NotNull String value) {
    try {
      executorService.submit(() -> nativeScope.setTag(key, value));
    } catch (Throwable e) {
      options.getLogger().log(SentryLevel.ERROR, e, "Scope sync setTag(%s) has an error.", key);
    }
  }

  @Override
  public void removeTag(final @NotNull String key) {
    try {
      executorService.submit(() -> nativeScope.removeTag(key));
    } catch (Throwable e) {
      options.getLogger().log(SentryLevel.ERROR, e, "Scope sync removeTag(%s) has an error.", key);
    }
  }

  @Override
  public void setExtra(final @NotNull String key, final @NotNull String value) {
    try {
      executorService.submit(() -> nativeScope.setExtra(key, value));
    } catch (Throwable e) {
      options.getLogger().log(SentryLevel.ERROR, e, "Scope sync setExtra(%s) has an error.", key);
    }
  }

  @Override
  public void removeExtra(final @NotNull String key) {
    try {
      executorService.submit(() -> nativeScope.removeExtra(key));
    } catch (Throwable e) {
      options
          .getLogger()
          .log(SentryLevel.ERROR, e, "Scope sync removeExtra(%s) has an error.", key);
    }
  }

  @Override
  public void setTrace(@Nullable SpanContext spanContext, @NotNull IScope scope) {
    if (spanContext == null) {
      return;
    }

    try {
      executorService.submit(() ->
          nativeScope.setTrace(
              spanContext.getTraceId().toString(), spanContext.getSpanId().toString()));
    } catch (Throwable e) {
      options.getLogger().log(SentryLevel.ERROR, e, "Scope sync setTrace failed.");
    }
  }

  @Override
  public void addAttachment(final @NotNull Attachment attachment) {
    final String pathname = attachment.getPathname();
    if (pathname != null) {
      try {
        executorService.submit(() -> nativeScope.addAttachment(pathname));
      } catch (Throwable e) {
        options.getLogger().log(SentryLevel.ERROR, e, "Scope sync addAttachment has an error.");
      }
      return;
    }

    final byte[] bytes = attachment.getBytes();
    if (bytes != null) {
      final String filename = attachment.getFilename();
      try {
        executorService.submit(() -> nativeScope.addAttachmentBytes(bytes, filename));
      } catch (Throwable e) {
        options.getLogger().log(SentryLevel.ERROR, e, "Scope sync addAttachment has an error.");
      }
      return;
    }

    options
        .getLogger()
        .log(SentryLevel.DEBUG, "Scope sync addAttachment skips attachment without path or bytes.");
  }

  @Override
  public void clearAttachments() {
    try {
      executorService.submit(() -> nativeScope.clearAttachments());
    } catch (Throwable e) {
      options.getLogger().log(SentryLevel.ERROR, e, "Scope sync clearAttachments has an error.");
    }
  }
}
