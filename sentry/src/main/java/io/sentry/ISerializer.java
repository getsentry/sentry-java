package io.sentry;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Reader;
import java.io.Writer;
import java.util.Map;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

@HybridSdkApi
public interface ISerializer {

  <T, R> @Nullable T deserializeCollection(
      @NotNull Reader reader,
      @NotNull Class<T> clazz,
      @Nullable JsonDeserializer<R> elementDeserializer);

  <T> @Nullable T deserialize(@NotNull Reader reader, @NotNull Class<T> clazz);

  @Nullable
  SentryEnvelope deserializeEnvelope(@NotNull InputStream inputStream);

  <T> void serialize(@NotNull T entity, @NotNull Writer writer) throws IOException;

  /**
   * Serializes an entity to a writer with optional logging control.
   *
   * @param entity the entity to serialize
   * @param writer the writer to serialize to
   * @param enableLogging whether serializer logging is enabled, if supported
   * @param <T> the type of entity
   * @throws IOException if serialization fails
   */
  default <T> void serialize(@NotNull T entity, @NotNull Writer writer, boolean enableLogging)
      throws IOException {
    serialize(entity, writer);
  }

  /**
   * Serializes an envelope
   *
   * @param envelope an envelope
   * @param outputStream which will not be closed automatically
   * @throws Exception an exception
   */
  void serialize(@NotNull SentryEnvelope envelope, @NotNull OutputStream outputStream)
      throws Exception;

  @NotNull
  String serialize(@NotNull Map<String, Object> data) throws Exception;
}
