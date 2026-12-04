package io.sentry.compose.navigation3.internal.backstack.kotlinx

import com.google.common.truth.Truth.assertThat
import io.sentry.compose.navigation3.internal.common.ArgumentBudget
import io.sentry.compose.navigation3.internal.common.ArgumentProtocolException
import io.sentry.compose.navigation3.internal.common.DropArgumentsException
import io.sentry.compose.navigation3.internal.common.TreeArgumentSink
import io.sentry.compose.navigation3.internal.common.budgetWithCharactersRemaining
import io.sentry.compose.navigation3.internal.common.budgetWithValuesRemaining
import io.sentry.compose.navigation3.internal.contract.ArgumentConstraints.MAX_ARGUMENT_CHARACTERS
import io.sentry.compose.navigation3.internal.contract.ArgumentDropReason
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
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

  @Serializable data class MutableDetail(var id: String)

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

  /**
   * Encodes a [Detail] whose id is the number of this serializer's call, so that each encoding of
   * an entry differs. Runs [beforeEncoding] with that number first.
   */
  private class NumberingDetailSerializer(private val beforeEncoding: (call: Int) -> Unit) :
    KSerializer<Detail> {
    private val calls = AtomicInteger()

    override val descriptor: SerialDescriptor = Detail.serializer().descriptor

    override fun serialize(encoder: Encoder, value: Detail) {
      val call = calls.incrementAndGet()
      beforeEncoding(call)
      Detail.serializer().serialize(encoder, Detail("encoding-$call"))
    }

    override fun deserialize(decoder: Decoder): Detail = throw UnsupportedOperationException()
  }

  /** Delegates to [delegate], then throws [error], as a serializer that fails late might. */
  private class ThrowsAfterEncodingSerializer<T>(private val delegate: KSerializer<T>) :
    KSerializer<T> by delegate {
    val error = IllegalStateException("thrown after encoding")

    override fun serialize(encoder: Encoder, value: T) {
      delegate.serialize(encoder, value)
      throw error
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

  /**
   * Writes a [Detail] as a class whose first property has no value, followed by a second property
   * if [writesSecond] is `true`.
   */
  private class ValuelessKeySerializer(private val writesSecond: Boolean) : KSerializer<Detail> {
    override val descriptor: SerialDescriptor =
      buildClassSerialDescriptor("test.ValuelessKey") {
        element<String>("first")
        element<String>("second")
      }

    override fun serialize(encoder: Encoder, value: Detail) {
      encoder.encodeStructure(descriptor) {
        encodeSerializableElement(descriptor, 0, WritesNothingSerializer, value.id)
        if (writesSecond) {
          encodeStringElement(descriptor, 1, value.id)
        }
      }
    }

    override fun deserialize(decoder: Decoder): Detail = throw UnsupportedOperationException()
  }

  private val failures = mutableListOf<Throwable>()

  private val detailSerializer = RecordingSerializer(Detail.serializer())
  private val mutableDetailSerializer = RecordingSerializer(MutableDetail.serializer())

  /** A value over the argument character limit. */
  private val overLimitId = "x".repeat(MAX_ARGUMENT_CHARACTERS + 1)

  private val encodingFailed = droppedBy(ArgumentDropReason.ENCODING_FAILED)

  // Reading as a map

  @Test
  fun `reads as the entry's encoded properties`() {
    val source = argumentSourceOf(detailSerializer, Detail("1"))

    assertThat(source.entries.associate { it.key to it.value }).isEqualTo(mapOf("id" to "1"))
  }

  @Test
  fun `doesn't encode the entry until its arguments are read`() {
    argumentSourceOf(detailSerializer, Detail("1"))

    assertThat(detailSerializer.serialized).isEmpty()
  }

  @Test
  fun `encodes the entry when its arguments are first read through hashCode()`() {
    val source = argumentSourceOf(detailSerializer, Detail("1"))

    val hashCode = source.hashCode()

    assertThat(hashCode).isEqualTo(mapOf("id" to "1").hashCode())
    assertThat(detailSerializer.serialized).containsExactly(Detail("1"))
  }

  @Test
  fun `encodes the entry once across repeated reads`() {
    val source = argumentSourceOf(detailSerializer, Detail("1"))

    source.entries
    source.size
    source["id"]
    source.containsKey("id")
    source.equals(mapOf("id" to "1"))

    assertThat(detailSerializer.serialized).containsExactly(Detail("1"))
  }

  @Test
  fun `equals a plain map with the same entries`() {
    val source = argumentSourceOf(detailSerializer, Detail("1"))

    assertThat(source).isEqualTo(mapOf("id" to "1"))
    assertThat(mapOf("id" to "1")).isEqualTo(source)
    assertThat(source.hashCode()).isEqualTo(mapOf("id" to "1").hashCode())
  }

  @Test
  fun `doesn't equal a plain map with other entries`() {
    val source = argumentSourceOf(detailSerializer, Detail("1"))

    assertThat(source).isNotEqualTo(mapOf("id" to "2"))
    assertThat(mapOf("id" to "2")).isNotEqualTo(source)
  }

  @Test
  fun `reads each instance's arguments with a budget of its own`() {
    // Each entry has 151 values, so two entries wouldn't fit in one budget.
    val first = argumentSourceOf(Values.serializer(), Values(List(150) { it }))
    val second = argumentSourceOf(Values.serializer(), Values(List(150) { it }))

    assertThat(first).isEqualTo(mapOf("values" to List(150) { it }))
    assertThat(second).isEqualTo(mapOf("values" to List(150) { it }))
  }

  // Reading from several threads

  @Test
  fun `doesn't block a read on another thread's encoding that waits for a lock the reader holds`() {
    // Models a deadlock: the reader holds a lock of the app's, and the serializer encoding on
    // another thread needs it.
    val appLock = ReentrantLock()
    val encodingStarted = CountDownLatch(1)
    var otherThreadGotLock = false
    val serializer = NumberingDetailSerializer { call ->
      if (call == 1) {
        encodingStarted.countDown()
        otherThreadGotLock = appLock.tryLock(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        if (otherThreadGotLock) appLock.unlock()
      }
    }
    val source = argumentSourceOf(serializer, Detail("1"))
    appLock.lock()
    val otherRead = readOnAnotherThread(source)
    assertThat(encodingStarted.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue()

    val read =
      try {
        source.toMap()
      } finally {
        appLock.unlock()
      }

    assertThat(otherRead.await()).isEqualTo(read)
    assertThat(otherThreadGotLock).isTrue()
  }

  @Test
  fun `reads the copy published first on every thread when reads race on the first read`() {
    val encodingStarted = CountDownLatch(1)
    val firstReadDone = CountDownLatch(1)
    var otherThreadSawFirstRead = false
    val serializer = NumberingDetailSerializer { call ->
      // The other thread's encoding, the first call, waits until this thread's read returns.
      if (call == 1) {
        encodingStarted.countDown()
        otherThreadSawFirstRead = firstReadDone.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
      }
    }
    val source = argumentSourceOf(serializer, Detail("1"))
    val otherRead = readOnAnotherThread(source)
    assertThat(encodingStarted.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue()

    val read = source.toMap()
    firstReadDone.countDown()

    assertThat(read).isEqualTo(mapOf("id" to "encoding-2"))
    assertThat(otherRead.await()).isEqualTo(read)
    assertThat(source.toMap()).isEqualTo(read)
    assertThat(otherThreadSawFirstRead).isTrue()
  }

  // Reading failures

  @Test
  fun `reads as only the broken limit when the entry breaks an argument limit`() {
    val source = argumentSourceOf(detailSerializer, Detail(overLimitId))

    assertThat(source).isEqualTo(droppedBy(ArgumentDropReason.CHARACTER_LIMIT))
  }

  @Test
  fun `reports the broken limit to onFailure when read`() {
    val source = argumentSourceOf(detailSerializer, Detail(overLimitId))

    source.size

    assertThat(failures).hasSize(1)
    assertThat((failures.single() as DropArgumentsException).reason)
      .isEqualTo(ArgumentDropReason.CHARACTER_LIMIT)
  }

  @Test
  fun `reads as only the encoding failure and reports a serializer's exception once across reads`() {
    val error = IllegalStateException("boom")
    detailSerializer.error = error
    val source = argumentSourceOf(detailSerializer, Detail("1"))

    val reads = List(3) { source.toMap() }

    assertThat(reads).containsExactly(encodingFailed, encodingFailed, encodingFailed)
    assertThat(failures).containsExactly(error)
  }

  @Test
  fun `reads as only the encoding failure and reports a serializer's LinkageError once across reads`() {
    val error = NoClassDefFoundError("missing")
    detailSerializer.error = error
    val source = argumentSourceOf(detailSerializer, Detail("1"))

    val reads = List(3) { source.toMap() }

    assertThat(reads).containsExactly(encodingFailed, encodingFailed, encodingFailed)
    assertThat(failures).containsExactly(error)
  }

  @Test
  fun `reads as only the broken limit and reports it when a serializer replaced it with its own exception`() {
    val serializer = ReplacingSerializer(Detail.serializer()) { SerializationException("replaced") }
    val source = argumentSourceOf(serializer, Detail(overLimitId))

    val read = source.toMap()

    assertThat(read).isEqualTo(droppedBy(ArgumentDropReason.CHARACTER_LIMIT))
    assertThat(failures).hasSize(1)
    assertThat((failures.single() as DropArgumentsException).reason)
      .isEqualTo(ArgumentDropReason.CHARACTER_LIMIT)
  }

  @Test
  fun `propagates fatal errors when read, without reporting them`() {
    val error = OutOfMemoryError()
    detailSerializer.error = error
    val source = argumentSourceOf(detailSerializer, Detail("1"))

    val thrown = assertFailsWith<OutOfMemoryError> { source.size }

    assertThat(thrown).isSameInstanceAs(error)
    assertThat(failures).isEmpty()
  }

  // writeTo()

  @Test
  fun `writeTo() - writes the entry's properties to the sink`() {
    val sink = TreeArgumentSink(ArgumentBudget())

    argumentSourceOf(detailSerializer, Detail("1")).writeTo(sink)

    assertThat(sink.argumentsOrThrow()).isEqualTo(mapOf("id" to "1"))
  }

  @Test
  fun `writeTo() - encodes the entry each time it's written`() {
    val source = argumentSourceOf(detailSerializer, Detail("1"))

    source.writeTo(TreeArgumentSink(ArgumentBudget()))
    source.writeTo(TreeArgumentSink(ArgumentBudget()))

    assertThat(detailSerializer.serialized).containsExactly(Detail("1"), Detail("1"))
  }

  @Test
  fun `writeTo() - spends the sink's budget`() {
    // Each entry has 151 values, so two entries don't fit in one budget.
    val budget = ArgumentBudget()
    argumentSourceOf(Values.serializer(), Values(List(150) { it }))
      .writeTo(TreeArgumentSink(budget))
    val second = argumentSourceOf(Values.serializer(), Values(List(150) { it }))

    val thrown =
      assertFailsWith<DropArgumentsException> { second.writeTo(TreeArgumentSink(budget)) }

    assertThat(thrown.reason).isEqualTo(ArgumentDropReason.MAX_COUNT)
  }

  @Test
  fun `writeTo() - propagates a broken limit unchanged, without reporting it`() {
    val sink = TreeArgumentSink(budgetWithValuesRemaining(0))

    val thrown =
      assertFailsWith<DropArgumentsException> {
        argumentSourceOf(detailSerializer, Detail("1")).writeTo(sink)
      }

    assertThat(thrown)
      .isSameInstanceAs(assertFailsWith<DropArgumentsException> { sink.argumentsOrThrow() })
    assertThat(thrown.reason).isEqualTo(ArgumentDropReason.MAX_COUNT)
    assertThat(failures).isEmpty()
  }

  @Test
  fun `writeTo() - reports a serializer's exception and drops the arguments as an unlogged encoding failure`() {
    val error = IllegalStateException("boom")
    detailSerializer.error = error

    val thrown =
      assertFailsWith<DropArgumentsException> {
        argumentSourceOf(detailSerializer, Detail("1")).writeTo(TreeArgumentSink(ArgumentBudget()))
      }

    assertThat(thrown.reason).isEqualTo(ArgumentDropReason.ENCODING_FAILED)
    assertThat(thrown.warning).isNull()
    assertThat(failures).containsExactly(error)
  }

  @Test
  fun `writeTo() - reports a serializer's LinkageError and drops the arguments as an unlogged encoding failure`() {
    val error = AbstractMethodError()
    detailSerializer.error = error

    val thrown =
      assertFailsWith<DropArgumentsException> {
        argumentSourceOf(detailSerializer, Detail("1")).writeTo(TreeArgumentSink(ArgumentBudget()))
      }

    assertThat(thrown.reason).isEqualTo(ArgumentDropReason.ENCODING_FAILED)
    assertThat(thrown.warning).isNull()
    assertThat(failures).containsExactly(error)
  }

  @Test
  fun `writeTo() - propagates fatal errors without reporting them`() {
    val error = OutOfMemoryError()
    detailSerializer.error = error

    val thrown =
      assertFailsWith<OutOfMemoryError> {
        argumentSourceOf(detailSerializer, Detail("1")).writeTo(TreeArgumentSink(ArgumentBudget()))
      }

    assertThat(thrown).isSameInstanceAs(error)
    assertThat(failures).isEmpty()
  }

  @Test
  fun `writeTo() - rethrows the sink's limit that a serializer replaced with its own exception, unreported`() {
    val serializer = ReplacingSerializer(Detail.serializer()) { SerializationException("replaced") }
    val sink = TreeArgumentSink(ArgumentBudget())

    val thrown =
      assertFailsWith<DropArgumentsException> {
        argumentSourceOf(serializer, Detail(overLimitId)).writeTo(sink)
      }

    assertThat(thrown)
      .isSameInstanceAs(assertFailsWith<DropArgumentsException> { sink.checkNotDropped() })
    assertThat(thrown.reason).isEqualTo(ArgumentDropReason.CHARACTER_LIMIT)
    assertThat(failures).isEmpty()
  }

  @Test
  fun `writeTo() - rethrows the sink's limit that a serializer replaced with a LinkageError, unreported`() {
    val serializer = ReplacingSerializer(Detail.serializer()) { NoClassDefFoundError("replaced") }
    val sink = TreeArgumentSink(ArgumentBudget())

    val thrown =
      assertFailsWith<DropArgumentsException> {
        argumentSourceOf(serializer, Detail(overLimitId)).writeTo(sink)
      }

    assertThat(thrown)
      .isSameInstanceAs(assertFailsWith<DropArgumentsException> { sink.checkNotDropped() })
    assertThat(thrown.reason).isEqualTo(ArgumentDropReason.CHARACTER_LIMIT)
    assertThat(failures).isEmpty()
  }

  // writeTo() after the arguments are read

  @Test
  fun `writeTo() - writes the copy read as a map rather than the entry's current properties`() {
    val entry = MutableDetail("1")
    val source = argumentSourceOf(mutableDetailSerializer, entry)
    source.size
    entry.id = "2"
    val sink = TreeArgumentSink(ArgumentBudget())

    source.writeTo(sink)

    assertThat(sink.argumentsOrThrow()).isEqualTo(mapOf("id" to "1"))
  }

  @Test
  fun `writeTo() - doesn't encode the entry again after its arguments are read`() {
    val source = argumentSourceOf(mutableDetailSerializer, MutableDetail("1"))
    source.size

    source.writeTo(TreeArgumentSink(ArgumentBudget()))
    source.writeTo(TreeArgumentSink(ArgumentBudget()))

    assertThat(mutableDetailSerializer.serialized).hasSize(1)
  }

  @Test
  fun `writeTo() - encodes the entry's current properties when its arguments weren't read`() {
    val entry = MutableDetail("1")
    val source = argumentSourceOf(mutableDetailSerializer, entry)
    entry.id = "2"
    val sink = TreeArgumentSink(ArgumentBudget())

    source.writeTo(sink)

    assertThat(sink.argumentsOrThrow()).isEqualTo(mapOf("id" to "2"))
  }

  @Test
  fun `reads a copy encoded separately from what writeTo() wrote`() {
    val entry = MutableDetail("1")
    val source = argumentSourceOf(mutableDetailSerializer, entry)
    source.writeTo(TreeArgumentSink(ArgumentBudget()))
    entry.id = "2"

    val read = source.toMap()

    assertThat(read).isEqualTo(mapOf("id" to "2"))
    assertThat(mutableDetailSerializer.serialized).hasSize(2)
  }

  @Test
  fun `writeTo() - spends the sink's value budget when writing the copy read`() {
    // The entry has 151 values, which fit in its own budget but not in the 100 the sink has left.
    val source = argumentSourceOf(Values.serializer(), Values(List(150) { it }))
    source.size
    val sink = TreeArgumentSink(budgetWithValuesRemaining(100))

    val thrown = assertFailsWith<DropArgumentsException> { source.writeTo(sink) }

    assertThat(thrown.reason).isEqualTo(ArgumentDropReason.MAX_COUNT)
    assertThat(thrown.warning).isEqualTo(DropArgumentsException.MAX_COUNT_WARNING)
    assertThat(failures).isEmpty()
  }

  @Test
  fun `writeTo() - spends the sink's character budget when writing the copy read`() {
    val source = argumentSourceOf(detailSerializer, Detail("123"))
    source.size
    val sink = TreeArgumentSink(budgetWithCharactersRemaining(4))

    val thrown = assertFailsWith<DropArgumentsException> { source.writeTo(sink) }

    assertThat(thrown.reason).isEqualTo(ArgumentDropReason.CHARACTER_LIMIT)
    assertThat(thrown.warning).isEqualTo(DropArgumentsException.MAX_CHARACTER_WARNING)
    assertThat(failures).isEmpty()
  }

  @Test
  fun `writeTo() - drops the arguments for the limit the copy read broke without encoding again`() {
    val source = argumentSourceOf(detailSerializer, Detail(overLimitId))
    source.size
    val sink = TreeArgumentSink(ArgumentBudget())

    val thrown = assertFailsWith<DropArgumentsException> { source.writeTo(sink) }

    assertThat(thrown)
      .isSameInstanceAs(assertFailsWith<DropArgumentsException> { sink.checkNotDropped() })
    assertThat(thrown.reason).isEqualTo(ArgumentDropReason.CHARACTER_LIMIT)
    assertThat(thrown.warning).isEqualTo(DropArgumentsException.MAX_CHARACTER_WARNING)
    assertThat(detailSerializer.serialized).hasSize(1)
    // Only the read reports the limit; the sink's owner reports it again for writeTo().
    assertThat(failures).hasSize(1)
  }

  @Test
  fun `writeTo() - drops the arguments without encoding or reporting again when the copy read failed`() {
    val error = IllegalStateException("boom")
    detailSerializer.error = error
    val source = argumentSourceOf(detailSerializer, Detail("1"))
    source.size
    val sink = TreeArgumentSink(ArgumentBudget())

    val thrown = assertFailsWith<DropArgumentsException> { source.writeTo(sink) }

    assertThat(thrown.reason).isEqualTo(ArgumentDropReason.ENCODING_FAILED)
    assertThat(thrown.warning).isNull()
    sink.checkNotDropped()
    assertThat(detailSerializer.serialized).hasSize(1)
    assertThat(failures).containsExactly(error)
  }

  @Test
  fun `writeTo() - drops the arguments as the encoding failure the copy read even if encoding again would succeed`() {
    detailSerializer.error = IllegalStateException("boom")
    detailSerializer.failsFor = { detailSerializer.serialized.size == 1 }
    val source = argumentSourceOf(detailSerializer, Detail("1"))
    source.size

    val thrown =
      assertFailsWith<DropArgumentsException> {
        source.writeTo(TreeArgumentSink(ArgumentBudget()))
      }

    assertThat(thrown.reason).isEqualTo(ArgumentDropReason.ENCODING_FAILED)
    assertThat(source.toMap()).isEqualTo(encodingFailed)
  }

  @Test
  fun `writeTo() - spends none of the sink's budget when the copy read failed to encode`() {
    // The copy's 11 values (the list and its elements) were written before its serializer threw.
    val source =
      argumentSourceOf(ThrowsAfterEncodingSerializer(Values.serializer()), Values(List(10) { it }))
    source.size
    val budget = budgetWithValuesRemaining(12)
    assertFailsWith<DropArgumentsException> { source.writeTo(TreeArgumentSink(budget)) }
    val nextSink = TreeArgumentSink(budget)

    repeat(12) {
      nextSink.key("value$it")
      nextSink.scalar(it)
    }

    assertThat(nextSink.argumentsOrThrow()).hasSize(12)
  }

  @Test
  fun `writeTo() - drops a failed copy's arguments as an encoding failure, not a sink limit`() {
    // The entry's 151 values fit in the copy's own budget, so the copy failed only once its
    // serializer threw. Encoding the entry into the sink would have overflowed its 100 values.
    val serializer = ThrowsAfterEncodingSerializer(Values.serializer())
    val source = argumentSourceOf(serializer, Values(List(150) { it }))
    source.size
    val sink = TreeArgumentSink(budgetWithValuesRemaining(100))

    val thrown = assertFailsWith<DropArgumentsException> { source.writeTo(sink) }

    assertThat(thrown.reason).isEqualTo(ArgumentDropReason.ENCODING_FAILED)
    sink.checkNotDropped()
    assertThat(failures).containsExactly(serializer.error)
  }

  /**
   * Reads [source] as a map on a new thread. The returned read's [OtherThreadRead.await] fails
   * rather than hangs if the thread doesn't finish in time.
   */
  private fun readOnAnotherThread(source: Map<String, Any?>): OtherThreadRead {
    val read = OtherThreadRead()
    read.thread =
      thread(name = "other-reader") {
        try {
          read.result = source.toMap()
        } catch (@Suppress("TooGenericExceptionCaught") t: Throwable) {
          read.error = t
        }
      }
    return read
  }

  /** A read of the arguments on another thread, whose result [await] returns. */
  private class OtherThreadRead {
    lateinit var thread: Thread
    @Volatile var result: Map<String, Any?>? = null
    @Volatile var error: Throwable? = null

    fun await(): Map<String, Any?>? {
      thread.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS * 2))
      assertThat(thread.isAlive).isFalse()
      error?.let { throw it }
      return result
    }
  }

  // Serializers that stop part-way

  @Test
  fun `reads as only the encoding failure when a serializer leaves a list open`() {
    val source = argumentSourceOf(UnclosedListSerializer, Detail("1"))

    assertThat(source.toMap()).isEqualTo(encodingFailed)
    assertThat(failures.single()).isInstanceOf(ArgumentProtocolException::class.java)
  }

  @Test
  fun `writeTo() - drops the arguments as an encoding failure when a list is left open`() {
    val thrown =
      assertFailsWith<DropArgumentsException> {
        argumentSourceOf(UnclosedListSerializer, Detail("1"))
          .writeTo(TreeArgumentSink(ArgumentBudget()))
      }

    assertThat(thrown.reason).isEqualTo(ArgumentDropReason.ENCODING_FAILED)
    assertThat(failures.single()).isInstanceOf(ArgumentProtocolException::class.java)
  }

  @Test
  fun `reads as only the encoding failure when a serializer's last key has no value`() {
    val source = argumentSourceOf(ValuelessKeySerializer(writesSecond = false), Detail("1"))

    assertThat(source.toMap()).isEqualTo(encodingFailed)
    assertThat(failures.single()).isInstanceOf(ArgumentProtocolException::class.java)
  }

  @Test
  fun `writeTo() - drops the arguments as an encoding failure when a key has no value`() {
    val thrown =
      assertFailsWith<DropArgumentsException> {
        argumentSourceOf(ValuelessKeySerializer(writesSecond = true), Detail("1"))
          .writeTo(TreeArgumentSink(ArgumentBudget()))
      }

    assertThat(thrown.reason).isEqualTo(ArgumentDropReason.ENCODING_FAILED)
    assertThat(failures.single()).isInstanceOf(ArgumentProtocolException::class.java)
  }

  @Suppress("UNCHECKED_CAST")
  private fun <T : Any> argumentSourceOf(
    serializer: KSerializer<T>,
    entry: T,
  ): KotlinxArgumentSource =
    KotlinxArgumentSource(entry, serializer as KSerializer<Any>) { failures += it }

  private companion object {
    /** Bounds every wait, so that a deadlock fails the test rather than hanging it. */
    const val TIMEOUT_SECONDS = 5L
  }
}
