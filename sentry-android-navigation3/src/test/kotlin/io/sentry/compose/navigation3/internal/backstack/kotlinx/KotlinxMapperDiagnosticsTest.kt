package io.sentry.compose.navigation3.internal.backstack.kotlinx

import com.google.common.truth.Truth.assertThat
import io.sentry.ILogger
import io.sentry.SentryLevel
import io.sentry.compose.navigation3.internal.backstack.kotlinx.KotlinxMapperDiagnostics.Companion.LOOK_UP_FAILED
import io.sentry.compose.navigation3.internal.backstack.kotlinx.KotlinxMapperDiagnostics.Companion.SERIALIZER_NOT_FOUND
import io.sentry.compose.navigation3.internal.common.ArgumentProtocolException
import io.sentry.compose.navigation3.internal.common.DropArgumentsException
import io.sentry.compose.navigation3.internal.common.INCOMPATIBLE_KOTLINX_ADVICE
import io.sentry.compose.navigation3.internal.common.MIN_KOTLINX_SERIALIZATION_VERSION
import io.sentry.compose.navigation3.internal.contract.ArgumentDropReason
import kotlinx.serialization.SerializationException
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argThat
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoMoreInteractions

class KotlinxMapperDiagnosticsTest {

  private val logger = mock<ILogger>()
  private val diagnostics = KotlinxMapperDiagnostics { logger }

  private val type = Detail::class.java
  private val otherType = Search::class.java

  // notSerializable()

  @Test
  fun `notSerializable() - logs a warning for the type that advises adding @Serializable`() {
    diagnostics.notSerializable(type)

    val message = argumentCaptor<String>()
    verify(logger).log(eq(SentryLevel.WARNING), message.capture(), eq(type.name))
    assertThat(message.firstValue).contains("because the type is not @Serializable")
    assertThat(message.firstValue).contains("Add @Serializable")
  }

  // genericType()

  @Test
  fun `genericType() - logs a warning for the type that advises a custom BackStackEntryMapper`() {
    diagnostics.genericType(type)

    val message = argumentCaptor<String>()
    verify(logger).log(eq(SentryLevel.WARNING), message.capture(), eq(type.name))
    assertThat(message.firstValue).contains("because the type has type parameters")
    assertThat(message.firstValue).contains("Use a custom BackStackEntryMapper")
  }

  // compatibilityCheckFailed()

  @Test
  fun `compatibilityCheckFailed() - logs the error at debug level`() {
    val error = IllegalStateException("lookup failed")

    diagnostics.compatibilityCheckFailed(error)

    val message = argumentCaptor<String>()
    verify(logger).log(eq(SentryLevel.DEBUG), eq(error), message.capture())
    assertThat(message.firstValue)
      .startsWith("Nav3 couldn't verify kotlinx.serialization compatibility")
  }

  // incompatibleEncoder()

  @Test
  fun `incompatibleEncoder() - logs a warning with the error and compatibility advice`() {
    val error = NoSuchMethodError("encodeStructure")

    diagnostics.incompatibleEncoder(error)

    val message = argumentCaptor<String>()
    verify(logger).log(eq(SentryLevel.WARNING), message.capture(), eq(error))
    assertThat(message.firstValue)
      .startsWith(
        "Nav3 SerialNameAndProperties is incompatible with this app's kotlinx.serialization " +
          "version.",
      )
    assertThat(message.firstValue).contains(INCOMPATIBLE_KOTLINX_ADVICE)
  }

  // propertyFailure()

  @Test
  fun `propertyFailure() - logs an over-limits warning with the type and drop reason for a DropArgumentsException`() {
    val error =
      DropArgumentsException(
        ArgumentDropReason.CHARACTER_LIMIT,
        DropArgumentsException.MAX_CHARACTER_WARNING,
      )

    diagnostics.propertyFailure(type, error)

    val message = argumentCaptor<String>()
    verify(logger)
      .log(
        eq(SentryLevel.WARNING),
        message.capture(),
        eq(type.name),
        eq(ArgumentDropReason.CHARACTER_LIMIT.serializedValue),
      )
    assertThat(message.firstValue).startsWith("Nav3 dropped arguments for type")
  }

  @Test
  fun `propertyFailure() - logs a SerializationException attached to an unsupported-properties warning`() {
    val error = SerializationException("unencodable")

    diagnostics.propertyFailure(type, error)

    val message = argumentCaptor<String>()
    verify(logger).log(eq(SentryLevel.WARNING), eq(error), message.capture(), eq(type.name))
    assertThat(message.firstValue).contains(UNSUPPORTED_PROPERTIES)
  }

  @Test
  fun `propertyFailure() - logs a LinkageError attached to a warning with compatibility advice`() {
    val error = NoClassDefFoundError("kotlinx/serialization/internal/Missing")

    diagnostics.propertyFailure(type, error)

    val message = argumentCaptor<String>()
    verify(logger).log(eq(SentryLevel.WARNING), eq(error), message.capture(), eq(type.name))
    assertThat(message.firstValue).contains(INCOMPATIBLE_KOTLINX_ADVICE)
    verifyNoMoreInteractions(logger)
  }

  @Test
  fun `propertyFailure() - logs an ArgumentProtocolException attached to a protocol-violation warning`() {
    val error = ArgumentProtocolException("A map value was written without a key.")

    diagnostics.propertyFailure(type, error)

    val message = argumentCaptor<String>()
    verify(logger).log(eq(SentryLevel.WARNING), eq(error), message.capture(), eq(type.name))
    assertThat(message.firstValue).contains(PROTOCOL_VIOLATION)
    assertThat(message.firstValue).doesNotContain(SERIALIZER_THREW)
    verifyNoMoreInteractions(logger)
  }

  @Test
  fun `propertyFailure() - logs a serializer's exception attached to a serializer-threw warning`() {
    val error = IllegalArgumentException("invalid id")

    diagnostics.propertyFailure(type, error)

    val message = argumentCaptor<String>()
    verify(logger).log(eq(SentryLevel.WARNING), eq(error), message.capture(), eq(type.name))
    assertThat(message.firstValue).contains(SERIALIZER_THREW)
    verifyNoMoreInteractions(logger)
  }

  @Test
  fun `propertyFailure() - logs each kind of failure once per type`() {
    val failures =
      listOf(
        DropArgumentsException(
          ArgumentDropReason.MAX_COUNT,
          DropArgumentsException.MAX_COUNT_WARNING,
        ),
        SerializationException("unencodable"),
        AbstractMethodError(),
        IllegalStateException("thrown"),
        ArgumentProtocolException("A map value was written without a key."),
      )

    repeat(2) { failures.forEach { diagnostics.propertyFailure(type, it) } }

    verify(logger, times(1))
      .log(
        eq(SentryLevel.WARNING),
        any<String>(),
        eq(type.name),
        eq(ArgumentDropReason.MAX_COUNT.serializedValue),
      )
    verify(logger, times(1))
      .log(eq(SentryLevel.WARNING), eq(failures[1]), any<String>(), eq(type.name))
    verify(logger, times(1))
      .log(eq(SentryLevel.WARNING), eq(failures[2]), any<String>(), eq(type.name))
    verify(logger, times(1))
      .log(eq(SentryLevel.WARNING), eq(failures[3]), any<String>(), eq(type.name))
    verify(logger, times(1))
      .log(eq(SentryLevel.WARNING), eq(failures[4]), any<String>(), eq(type.name))
    verifyNoMoreInteractions(logger)
  }

  @Test
  fun `propertyFailure() - logs the same kind of failure again for another type`() {
    val error = SerializationException("unencodable")

    diagnostics.propertyFailure(type, error)
    diagnostics.propertyFailure(otherType, error)

    verify(logger)
      .log(
        eq(SentryLevel.WARNING),
        any<Throwable>(),
        argThat<String> { contains(UNSUPPORTED_PROPERTIES) },
        eq(type.name),
      )
    verify(logger)
      .log(
        eq(SentryLevel.WARNING),
        any<Throwable>(),
        argThat<String> { contains(UNSUPPORTED_PROPERTIES) },
        eq(otherType.name),
      )
  }

  // unresolved()

  @Test
  fun `unresolved() - logs the error with advice to see it, without compatibility advice, for an exception`() {
    val error = IllegalStateException("lookup failed")

    diagnostics.unresolved(type, error)

    val message = loggedUnresolvedMessage(error, LOOK_UP_FAILED)
    assertThat(message).contains("See the attached error")
    assertThat(message).doesNotContain(INCOMPATIBLE_KOTLINX_ADVICE)
  }

  @Test
  fun `unresolved() - logs the error with compatibility advice for a LinkageError`() {
    val error = NoSuchMethodError("kotlinx.serialization.KSerializer.getDescriptor()")

    diagnostics.unresolved(type, error)

    val message = loggedUnresolvedMessage(error, LOOK_UP_FAILED)
    assertThat(message).contains("See the attached error")
    assertThat(message).contains(INCOMPATIBLE_KOTLINX_ADVICE)
  }

  @Test
  fun `unresolved() - logs the error without compatibility advice for an ExceptionInInitializerError`() {
    val error = ExceptionInInitializerError(IllegalStateException("serializer init failed"))

    diagnostics.unresolved(type, error)

    val message = loggedUnresolvedMessage(error, LOOK_UP_FAILED)
    assertThat(message).contains("See the attached error")
    assertThat(message).doesNotContain(INCOMPATIBLE_KOTLINX_ADVICE)
  }

  @Test
  fun `unresolved() - logs that no serializer was found with advice to see the docs when there's no error`() {
    diagnostics.unresolved(type, null)

    val message = loggedUnresolvedMessage(null, SERIALIZER_NOT_FOUND)
    assertThat(message).contains("See BackStackEntryMapper.SerialName's documentation")
    assertThat(message).doesNotContain(INCOMPATIBLE_KOTLINX_ADVICE)
  }

  // MIN_KOTLINX_SERIALIZATION_VERSION

  @Test
  fun `MIN_KOTLINX_SERIALIZATION_VERSION matches kotlinxSerialization-floor in the dependency matrix catalog`() {
    val floor =
      checkNotNull(System.getProperty(KOTLINX_SERIALIZATION_FLOOR_PROPERTY)) {
        "System property $KOTLINX_SERIALIZATION_FLOOR_PROPERTY is missing. Run this test through " +
          "Gradle, which sets it from kotlinxSerialization-floor in " +
          "gradle/dependency-matrix.versions.toml."
      }

    assertThat(MIN_KOTLINX_SERIALIZATION_VERSION).isEqualTo(floor)
  }

  /**
   * Returns the message of the warning [diagnostics] logged for [type] with [error] and [reason].
   */
  private fun loggedUnresolvedMessage(error: Throwable?, reason: String): String {
    val message = argumentCaptor<String>()
    verify(logger)
      .log(eq(SentryLevel.WARNING), eq(error), message.capture(), eq(type.name), eq(reason))
    return message.firstValue
  }

  private companion object {
    const val KOTLINX_SERIALIZATION_FLOOR_PROPERTY = "nav3.kotlinxSerializationFloor"

    const val UNSUPPORTED_PROPERTIES =
      "Contextual and open polymorphic properties and structured map keys aren't supported"

    const val SERIALIZER_THREW = "because a serializer threw"

    const val PROTOCOL_VIOLATION = "because a value was written outside the encoder's protocol"
  }
}
