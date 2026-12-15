package io.sentry.util.network;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.VisibleForTesting;

/**
 * Utility class for network capture operations shared across HTTP client integrations. Provides
 * common logic for determining what network data to capture and filtering headers.
 */
@ApiStatus.Internal
public final class NetworkDetailCaptureUtils {

  private NetworkDetailCaptureUtils() {}

  /** Functional interface for extracting network body content from HTTP objects. */
  public interface NetworkBodyExtractor<T> {
    @Nullable
    NetworkBody extract(@NotNull final T httpObject);
  }

  /** Functional interface for extracting headers from HTTP objects. */
  public interface NetworkHeaderExtractor<T> {
    @NotNull
    Map<String, String> extract(@NotNull final T httpObject);
  }

  public static @Nullable NetworkRequestData initializeForUrl(
      @NotNull final String url,
      @Nullable final String method,
      @Nullable final List<String> networkDetailAllowUrls,
      @Nullable final List<String> networkDetailDenyUrls) {

    if (!shouldCaptureUrl(url, networkDetailAllowUrls, networkDetailDenyUrls)) {
      return null;
    }

    return new NetworkRequestData(method);
  }

  /**
   * Creates a ReplayNetworkRequestOrResponse for a request, extracting body and headers based on
   * configuration.
   */
  public static <T> @NotNull ReplayNetworkRequestOrResponse createRequest(
      @NotNull final T httpObject,
      @Nullable final Long bodySize,
      final boolean networkCaptureBodies,
      @NotNull final NetworkBodyExtractor<T> bodyExtractor,
      @NotNull final List<String> networkRequestHeaders,
      @NotNull final NetworkHeaderExtractor<T> headerExtractor) {

    return createRequestOrResponseInternal(
        httpObject,
        null,
        bodySize,
        networkCaptureBodies,
        bodyExtractor,
        networkRequestHeaders,
        headerExtractor);
  }

  public static <T> @NotNull ReplayNetworkRequestOrResponse createResponse(
      @NotNull final T httpObject,
      @Nullable final Integer statusCode,
      @Nullable final Long bodySize,
      final boolean networkCaptureBodies,
      @NotNull final NetworkBodyExtractor<T> bodyExtractor,
      @NotNull final List<String> networkResponseHeaders,
      @NotNull final NetworkHeaderExtractor<T> headerExtractor) {

    return createRequestOrResponseInternal(
        httpObject,
        statusCode,
        bodySize,
        networkCaptureBodies,
        bodyExtractor,
        networkResponseHeaders,
        headerExtractor);
  }

  /**
   * Determines if detailed network data should be captured for the given URL. See <a
   * href="https://docs.sentry.io/platforms/javascript/session-replay/configuration/">docs.sentry.io</a>
   *
   * @param url The URL to check
   * @param networkDetailAllowUrls List of regex patterns that allow capture
   * @param networkDetailDenyUrls List of regex patterns to explicitly deny capture. Takes
   *     precedence over networkDetailAllowUrls.
   * @return true if the URL should be captured, false otherwise
   */
  private static boolean shouldCaptureUrl(
      @NotNull final String url,
      @Nullable final List<String> networkDetailAllowUrls,
      @Nullable final List<String> networkDetailDenyUrls) {

    // If there are deny patterns and URL matches any, don't capture.
    if (networkDetailDenyUrls != null) {
      for (String pattern : networkDetailDenyUrls) {
        if (pattern != null && matchesPattern(url, pattern)) {
          return false;
        }
      }
    }

    // Only capture developer-provided urls.
    if (networkDetailAllowUrls == null) {
      return false;
    }

    // If there are allow patterns, URL must match at least one
    for (String pattern : networkDetailAllowUrls) {
      if (pattern != null && matchesPattern(url, pattern)) {
        return true;
      }
    }

    return false;
  }

  private static final int MAX_CACHED_PATTERNS = 256;
  private static final ConcurrentHashMap<String, Pattern> PATTERN_CACHE = new ConcurrentHashMap<>();

  private static boolean matchesPattern(final @NotNull String url, final @NotNull String regex) {
    if (".*".equals(regex) && url.indexOf('\n') < 0 && url.indexOf('\r') < 0) {
      return true;
    }
    Pattern compiled = PATTERN_CACHE.get(regex);
    if (compiled == null) {
      compiled = Pattern.compile(regex);
      if (PATTERN_CACHE.size() < MAX_CACHED_PATTERNS) {
        PATTERN_CACHE.putIfAbsent(regex, compiled);
      }
    }
    return compiled.matcher(url).matches();
  }

  @VisibleForTesting
  static @NotNull Map<String, String> getCaptureHeaders(
      @Nullable final Map<String, String> allHeaders, @NotNull final List<String> allowedHeaders) {

    final Map<String, String> capturedHeaders = new LinkedHashMap<>();
    if (allHeaders == null) {
      return capturedHeaders;
    }

    // Convert to lowercase for case-insensitive matching
    Set<String> normalizedAllowed = new HashSet<>();
    for (String header : allowedHeaders) {
      if (header != null) {
        normalizedAllowed.add(header.toLowerCase(Locale.ROOT));
      }
    }

    for (Map.Entry<String, String> entry : allHeaders.entrySet()) {
      if (normalizedAllowed.contains(entry.getKey().toLowerCase(Locale.ROOT))) {
        capturedHeaders.put(entry.getKey(), entry.getValue());
      }
    }

    return capturedHeaders;
  }

  private static <T> @NotNull ReplayNetworkRequestOrResponse createRequestOrResponseInternal(
      @NotNull final T httpObject,
      @Nullable final Integer statusCode,
      @Nullable final Long bodySize,
      final boolean networkCaptureBodies,
      @NotNull final NetworkBodyExtractor<T> bodyExtractor,
      @NotNull final List<String> allowedHeaders,
      @NotNull final NetworkHeaderExtractor<T> headerExtractor) {

    NetworkBody body = null;

    if (networkCaptureBodies) {
      body = bodyExtractor.extract(httpObject);
    }

    // When contentLength is unknown (-1), use the actual byte count from body extraction
    Long effectiveBodySize = bodySize;
    if ((bodySize == null || bodySize == -1L) && body != null && body.getOriginalByteCount() >= 0) {
      effectiveBodySize = body.getOriginalByteCount();
    }

    Map<String, String> headers =
        getCaptureHeaders(headerExtractor.extract(httpObject), allowedHeaders);

    return new ReplayNetworkRequestOrResponse(statusCode, effectiveBodySize, body, headers);
  }
}
