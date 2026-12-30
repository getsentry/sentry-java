package io.sentry.util;

import io.sentry.DataCollectionResolver;
import io.sentry.ISpan;
import io.sentry.KeyValueCollectionBehavior;
import io.sentry.SpanDataConvention;
import io.sentry.protocol.Request;
import java.net.URI;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

@ApiStatus.Internal
public final class UrlUtils {

  public static final @NotNull String SENSITIVE_DATA_SUBSTITUTE = "[Filtered]";

  public static @Nullable UrlDetails parseNullable(final @Nullable String url) {
    return url == null ? null : parse(url);
  }

  public static @NotNull UrlDetails parse(final @NotNull String url) {
    return parse(url, null);
  }

  public static @NotNull UrlDetails parse(
      final @NotNull String url, final @Nullable DataCollectionResolver resolver) {
    try {
      URI uri = new URI(url);
      if (uri.isAbsolute() && !isValidAbsoluteUrl(uri)) {
        return new UrlDetails(null, null, null);
      }

      final @NotNull String schemeAndSeparator =
          uri.getScheme() == null ? "" : (uri.getScheme() + "://");
      final @NotNull String authority = uri.getRawAuthority() == null ? "" : uri.getRawAuthority();
      final @NotNull String path = uri.getRawPath() == null ? "" : uri.getRawPath();
      final @Nullable String rawQuery = uri.getRawQuery();
      final @Nullable String rawFragment = uri.getRawFragment();
      final @Nullable String query;
      final @Nullable String fragment;
      if (resolver == null) {
        query = rawQuery;
        fragment = rawFragment;
      } else {
        final @NotNull KeyValueCollectionBehavior behavior = resolver.getUrlQueryParams();
        query = HttpUtils.filterQueryParams(rawQuery, behavior);
        fragment = HttpUtils.filterFragment(rawFragment, behavior);
      }

      final @NotNull String filteredUrl = schemeAndSeparator + filterUserInfo(authority) + path;

      return new UrlDetails(filteredUrl, query, fragment);
    } catch (Exception e) {
      return new UrlDetails(null, null, null);
    }
  }

  public static @Nullable String filterQueryParams(
      final @Nullable String query, final @NotNull DataCollectionResolver resolver) {
    return HttpUtils.filterQueryParams(query, resolver.getUrlQueryParams());
  }

  private static boolean isValidAbsoluteUrl(final @NotNull URI uri) {
    final @Nullable String scheme = uri.getScheme();
    if ("ws".equalsIgnoreCase(scheme) || "wss".equalsIgnoreCase(scheme)) {
      return !uri.isOpaque() && uri.getRawAuthority() != null && !uri.getRawAuthority().isEmpty();
    }

    try {
      uri.toURL();
    } catch (Exception e) {
      return false;
    }
    return true;
  }

  private static @NotNull String filterUserInfo(final @NotNull String url) {
    if (!url.contains("@")) {
      return url;
    }
    if (url.startsWith("@")) {
      return SENSITIVE_DATA_SUBSTITUTE + url;
    }
    final @NotNull String userInfo = url.substring(0, url.indexOf('@'));
    final @NotNull String filteredUserInfo =
        userInfo.contains(":")
            ? (SENSITIVE_DATA_SUBSTITUTE + ":" + SENSITIVE_DATA_SUBSTITUTE)
            : SENSITIVE_DATA_SUBSTITUTE;
    return filteredUserInfo + url.substring(url.indexOf('@'));
  }

  public static final class UrlDetails {
    private final @Nullable String url;
    private final @Nullable String query;
    private final @Nullable String fragment;

    public UrlDetails(
        final @Nullable String url, final @Nullable String query, final @Nullable String fragment) {
      this.url = url;
      this.query = query;
      this.fragment = fragment;
    }

    public @Nullable String getUrl() {
      return url;
    }

    public @NotNull String getUrlOrFallback() {
      if (url == null) {
        return "unknown";
      } else {
        return url;
      }
    }

    public @Nullable String getQuery() {
      return query;
    }

    public @Nullable String getFragment() {
      return fragment;
    }

    public void applyToRequest(final @Nullable Request request) {
      if (request == null) {
        return;
      }

      request.setUrl(url);
      request.setQueryString(query);
      request.setFragment(fragment);
    }

    public void applyToSpan(final @Nullable ISpan span) {
      if (span == null) {
        return;
      }

      if (query != null) {
        span.setData(SpanDataConvention.HTTP_QUERY_KEY, query);
      }
      if (fragment != null) {
        span.setData(SpanDataConvention.HTTP_FRAGMENT_KEY, fragment);
      }
    }
  }
}
