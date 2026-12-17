package io.sentry;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/** Configures data that the SDK collects automatically. */
public final class DataCollection {

  private @Nullable Boolean userInfo;
  private @Nullable KeyValueCollectionBehavior cookies;
  private @Nullable KeyValueCollectionBehavior urlQueryParams;
  private @Nullable Set<HttpBodyType> httpBodies;
  private @Nullable Boolean databaseQueryData;
  private @Nullable Boolean filePaths;
  private @Nullable Boolean hostName;
  private final @NotNull HttpHeaders httpHeaders = new HttpHeaders();
  private final @NotNull Graphql graphql = new Graphql();

  public DataCollection() {}

  public @Nullable Boolean getUserInfo() {
    return userInfo;
  }

  public void setUserInfo(final @Nullable Boolean userInfo) {
    this.userInfo = userInfo;
  }

  public @Nullable KeyValueCollectionBehavior getCookies() {
    return cookies;
  }

  public void setCookies(final @Nullable KeyValueCollectionBehavior cookies) {
    this.cookies = cookies;
  }

  public @Nullable KeyValueCollectionBehavior getUrlQueryParams() {
    return urlQueryParams;
  }

  public void setUrlQueryParams(final @Nullable KeyValueCollectionBehavior urlQueryParams) {
    this.urlQueryParams = urlQueryParams;
  }

  public @Nullable Set<HttpBodyType> getHttpBodies() {
    return httpBodies;
  }

  public void setHttpBodies(final @Nullable Set<HttpBodyType> httpBodies) {
    this.httpBodies =
        httpBodies == null
            ? null
            : httpBodies.isEmpty()
                ? Collections.<HttpBodyType>emptySet()
                : Collections.unmodifiableSet(EnumSet.copyOf(httpBodies));
  }

  public @Nullable Boolean getDatabaseQueryData() {
    return databaseQueryData;
  }

  public void setDatabaseQueryData(final @Nullable Boolean databaseQueryData) {
    this.databaseQueryData = databaseQueryData;
  }

  public @Nullable Boolean getFilePaths() {
    return filePaths;
  }

  public void setFilePaths(final @Nullable Boolean filePaths) {
    this.filePaths = filePaths;
  }

  /**
   * Returns the explicit hostname collection setting, or {@code null} if unset. When unset, the SDK
   * uses the deprecated {@code attachServerName} option if configured, otherwise the platform
   * default (enabled on JVM, disabled on Android).
   */
  public @Nullable Boolean getHostName() {
    return hostName;
  }

  /**
   * Sets whether to collect the local hostname automatically. Pass {@code null} to clear the
   * override. This does not affect explicitly set server names.
   */
  public void setHostName(final @Nullable Boolean hostName) {
    this.hostName = hostName;
  }

  public @NotNull HttpHeaders getHttpHeaders() {
    return httpHeaders;
  }

  public @NotNull Graphql getGraphql() {
    return graphql;
  }

  @ApiStatus.Internal
  public boolean isExplicitlyConfigured() {
    return userInfo != null
        || cookies != null
        || urlQueryParams != null
        || httpBodies != null
        || databaseQueryData != null
        || filePaths != null
        || hostName != null
        || httpHeaders.hasOverrides()
        || graphql.hasOverrides();
  }

  /** Configures collection of request and response HTTP headers. */
  public static final class HttpHeaders {
    private @Nullable KeyValueCollectionBehavior request;
    private @Nullable KeyValueCollectionBehavior response;

    public @Nullable KeyValueCollectionBehavior getRequest() {
      return request;
    }

    public void setRequest(final @Nullable KeyValueCollectionBehavior request) {
      this.request = request;
    }

    public @Nullable KeyValueCollectionBehavior getResponse() {
      return response;
    }

    public void setResponse(final @Nullable KeyValueCollectionBehavior response) {
      this.response = response;
    }

    private boolean hasOverrides() {
      return request != null || response != null;
    }
  }

  /** Configures collection of GraphQL document and variable content. */
  public static final class Graphql {
    private @Nullable Boolean document;
    private @Nullable Boolean variables;

    public @Nullable Boolean getDocument() {
      return document;
    }

    public void setDocument(final @Nullable Boolean document) {
      this.document = document;
    }

    public @Nullable Boolean getVariables() {
      return variables;
    }

    public void setVariables(final @Nullable Boolean variables) {
      this.variables = variables;
    }

    private boolean hasOverrides() {
      return document != null || variables != null;
    }
  }
}
