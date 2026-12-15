package io.sentry.compose.navigation3.internal.backstack.kotlinx

import com.google.common.truth.Truth.assertThat
import io.sentry.compose.navigation3.internal.common.ArgumentProtocolException
import io.sentry.compose.navigation3.internal.common.DropArgumentsException
import io.sentry.compose.navigation3.internal.contract.ArgumentConstraints.MAX_ARGUMENT_CHARACTERS
import io.sentry.compose.navigation3.internal.contract.ArgumentDropReason
import kotlin.test.assertFailsWith
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.descriptors.element
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.encoding.encodeStructure
import org.junit.Test

class KotlinxArgumentSourceTest {

  @Serializable data class Values(val values: List<Int>)

  /**
   * Delegates to [delegate], but replaces a [DropArgumentsException] it throws with an exception of
   * its own, as a serializer that catches and rethrows everything might.
   */
  private class ReplacingSerializer<T>(
    private val delegate: KSerializer<T>,
    private val replace: () -> Throwable,
  ) : KSerializer<T> by delegate {
    override fun serialize(encoder: Encoder, value: T) {
      try {
        delegate.serialize(encoder, value)
      } catch (_: DropArgumentsException) {
        throw replace()
      }
    }
  }

  /** Writes a [Detail]'s id into a list it begins but never ends. */
  private object UnclosedListSerializer : KSerializer<Detail> {
    override val descriptor: SerialDescriptor = ListSerializer(String.serializer()).descriptor

    override fun serialize(encoder: Encoder, value: Detail) {
      encoder.beginStructure(descriptor).encodeStringElement(descriptor, 0, value.id)
    }

    override fun deserialize(decoder: Decoder): Detail = throw UnsupportedOperationException()
  }

  /** Writes nothing, leaving the key written for its value without one. */
  private object WritesNothingSerializer : KSerializer<String> {
    override val descriptor: SerialDescriptor =
      PrimitiveSerialDescriptor("test.WritesNothing", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: String) = Unit

    override fun deserialize(decoder: Decoder): String = throw UnsupportedOperationException()
  }

  /** Writes a [Detail] as a class whose only property has no value. */
  private object ValuelessKeySerializer : KSerializer<Detail> {
    override val descriptor: SerialDescriptor =
      buildClassSerialDescriptor("test.ValuelessKey") { element<String>("first") }

    override fun serialize(encoder: Encoder, value: Detail) {
      encoder.encodeStructure(descriptor) {
        encodeSerializableElement(descriptor, 0, WritesNothingSerializer, value.id)
      }
    }

    override fun deserialize(decoder: Decoder): Detail = throw UnsupportedOperationException()
  }

  private val failures = mutableListOf<Throwable>()

  private val detailSerializer = RecordingSerializer(Detail.serializer())

  /** A value over the argument character limit. */
  private val overLimitId = "x".repeat(MAX_ARGUMENT_CHARACTERS + 1)

  private val encodingFailed = droppedBy(ArgumentDropReason.ENCODING_FAILED)

  // Encoding

  @Test
  fun `encode() - returns the entry's encoded properties`() {
    val arguments = encode(detailSerializer, Detail("1"))

    assertThat(arguments).isEqualTo(mapOf("id" to "1"))
  }

  @Test
  fun `encode() - encodes each entry with a budget of its own`() {
    // Each entry has 151 values, so two entries wouldn't fit in one budget.
    val first = encode(Values.serializer(), Values(List(150) { it }))
    val second = encode(Values.serializer(), Values(List(150) { it }))

    assertThat(first).isEqualTo(mapOf("values" to List(150) { it }))
    assertThat(second).isEqualTo(mapOf("values" to List(150) { it }))
  }

  @Test
  fun `encode() - runs the entry's serializer once, and no more when the arguments are read or compared`() {
    val arguments = encode(detailSerializer, Detail("1"))

    arguments.hashCode()
    arguments == mapOf("id" to "1")
    arguments.entries.toList()

    assertThat(detailSerializer.serialized).containsExactly(Detail("1"))
  }

  // Failures

  @Test
  fun `encode() - returns only the broken limit and reports it when the entry breaks an argument limit`() {
    val arguments = encode(detailSerializer, Detail(overLimitId))

    assertThat(arguments).isEqualTo(droppedBy(ArgumentDropReason.CHARACTER_LIMIT))
    assertThat((failures.single() as DropArgumentsException).reason)
      .isEqualTo(ArgumentDropReason.CHARACTER_LIMIT)
  }

  @Test
  fun `encode() - returns only the broken limit and reports it when a serializer replaced it with its own exception`() {
    val serializer = ReplacingSerializer(Detail.serializer()) { SerializationException("replaced") }

    val arguments = encode(serializer, Detail(overLimitId))

    assertThat(arguments).isEqualTo(droppedBy(ArgumentDropReason.CHARACTER_LIMIT))
    assertThat((failures.single() as DropArgumentsException).reason)
      .isEqualTo(ArgumentDropReason.CHARACTER_LIMIT)
  }

  @Test
  fun `encode() - returns only the encoding failure and reports a serializer's exception`() {
    val error = IllegalStateException("boom")
    detailSerializer.error = error

    val arguments = encode(detailSerializer, Detail("1"))

    assertThat(arguments).isEqualTo(encodingFailed)
    assertThat(failures).containsExactly(error)
  }

  @Test
  fun `encode() - returns only the encoding failure and reports a serializer's LinkageError`() {
    val error = NoClassDefFoundError("missing")
    detailSerializer.error = error

    val arguments = encode(detailSerializer, Detail("1"))

    assertThat(arguments).isEqualTo(encodingFailed)
    assertThat(failures).containsExactly(error)
  }

  @Test
  fun `encode() - propagates fatal errors without reporting them`() {
    val error = OutOfMemoryError()
    detailSerializer.error = error

    val thrown = assertFailsWith<OutOfMemoryError> { encode(detailSerializer, Detail("1")) }

    assertThat(thrown).isSameInstanceAs(error)
    assertThat(failures).isEmpty()
  }

  @Test
  fun `encode() - returns only the encoding failure when a serializer leaves a list open`() {
    val arguments = encode(UnclosedListSerializer, Detail("1"))

    assertThat(arguments).isEqualTo(encodingFailed)
    assertThat(failures.single()).isInstanceOf(ArgumentProtocolException::class.java)
  }

  @Test
  fun `encode() - returns only the encoding failure when a serializer's last key has no value`() {
    val arguments = encode(ValuelessKeySerializer, Detail("1"))

    assertThat(arguments).isEqualTo(encodingFailed)
    assertThat(failures.single()).isInstanceOf(ArgumentProtocolException::class.java)
  }

  // Unencodable entries

  @Test
  fun `UNENCODABLE - is only the encoding failure`() {
    assertThat(KotlinxArgumentSource.UNENCODABLE).isEqualTo(encodingFailed)
  }

  @Suppress("UNCHECKED_CAST")
  private fun <T : Any> encode(serializer: KSerializer<T>, entry: T): Map<String, Any?> =
    KotlinxArgumentSource.encode(entry, serializer as KSerializer<Any>) { failures += it }
}
