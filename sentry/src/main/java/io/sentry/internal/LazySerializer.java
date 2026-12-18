package io.sentry.internal;

import io.sentry.ISerializer;
import io.sentry.JsonDeserializer;
import io.sentry.SentryEnvelope;
import io.sentry.util.LazyEvaluator;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Reader;
import java.io.Writer;
import java.util.Map;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Creates the real serializer, which is expensive, on first use, so components can take an {@link
 * ISerializer} in their constructor without creating it during init.
 */
final class LazySerializer implements ISerializer {

  private final @NotNull LazyEvaluator<ISerializer> serializer;

  LazySerializer(final @NotNull LazyEvaluator.Evaluator<ISerializer> serializer) {
    this.serializer = new LazyEvaluator<>(serializer);
  }

  @Override
  public <T, R> @Nullable T deserializeCollection(
      final @NotNull Reader reader,
      final @NotNull Class<T> clazz,
      final @Nullable JsonDeserializer<R> elementDeserializer) {
    return serializer.getValue().deserializeCollection(reader, clazz, elementDeserializer);
  }

  @Override
  public <T> @Nullable T deserialize(final @NotNull Reader reader, final @NotNull Class<T> clazz) {
    return serializer.getValue().deserialize(reader, clazz);
  }

  @Override
  public @Nullable SentryEnvelope deserializeEnvelope(final @NotNull InputStream inputStream) {
    return serializer.getValue().deserializeEnvelope(inputStream);
  }

  @Override
  public <T> void serialize(final @NotNull T entity, final @NotNull Writer writer)
      throws IOException {
    serializer.getValue().serialize(entity, writer);
  }

  @Override
  public void serialize(
      final @NotNull SentryEnvelope envelope, final @NotNull OutputStream outputStream)
      throws Exception {
    serializer.getValue().serialize(envelope, outputStream);
  }

  @Override
  public @NotNull String serialize(final @NotNull Map<String, Object> data) throws Exception {
    return serializer.getValue().serialize(data);
  }
}
