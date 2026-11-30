package io.sentry.compose.navigation3.internal.backstack.kotlinx

import com.google.common.truth.Truth.assertThat
import io.sentry.SentryLevel
import io.sentry.compose.navigation3.SentryBackStackEntry
import io.sentry.compose.navigation3.internal.common.ArgumentBudget
import io.sentry.compose.navigation3.internal.common.ArgumentProtocolException
import io.sentry.compose.navigation3.internal.common.ArgumentSource
import io.sentry.compose.navigation3.internal.common.DropArgumentsException
import io.sentry.compose.navigation3.internal.common.TreeArgumentSink
import io.sentry.compose.navigation3.internal.contract.ArgumentConstraints.MAX_ARGUMENT_CHARACTERS
import io.sentry.compose.navigation3.internal.contract.ArgumentDropReason
import kotlin.test.assertFailsWith
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.encoding.encodeStructure
import org.junit.Test
import org.mockito.AdditionalAnswers.delegatesTo
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.argThat
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.verifyNoMoreInteractions
import org.mockito.kotlin.whenever

class KotlinxBackStackEntryMapperPropertiesTest {

  @Serializable @SerialName("PropertyLess") class PropertyLess

  /** Encodes to its code alone, a string rather than a structure. */
  @Serializable(with = CodeSerializer::class) class Code(val code: String)

  object CodeSerializer : KSerializer<Code> {
    override val descriptor: SerialDescriptor =
      PrimitiveSerialDescriptor("Code", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: Code) {
      encoder.encodeString(value.code)
    }

    override fun deserialize(decoder: Decoder): Code = Code(decoder.decodeString())
  }

  /** Serializes [PropertyLess] with its own descriptor, except that reading its `kind` throws. */
  @OptIn(ExperimentalSerializationApi::class)
  object KindThrowingPropertyLessSerializer : KSerializer<PropertyLess> {
    private val delegate = PropertyLess.serializer().descriptor

    override val descriptor: SerialDescriptor =
      Mockito.mock(SerialDescriptor::class.java, delegatesTo<Any>(delegate)).apply {
        doThrow(IllegalStateException("no kind")).whenever(this).kind
      }

    override fun serialize(encoder: Encoder, value: PropertyLess) {
      encoder.encodeStructure(descriptor) {}
    }

    override fun deserialize(decoder: Decoder): PropertyLess = throw UnsupportedOperationException()
  }

  /** Writes [Detail]'s id inside its structure without naming the element it belongs to. */
  private object KeylessDetailSerializer : KSerializer<Detail> {
    override val descriptor: SerialDescriptor = Detail.serializer().descriptor

    override fun serialize(encoder: Encoder, value: Detail) {
      encoder.encodeStructure(descriptor) { (this as Encoder).encodeString(value.id) }
    }

    override fun deserialize(decoder: Decoder): Detail = throw UnsupportedOperationException()
  }

  /** An id over the argument character limit. */
  private val overLimitId = "x".repeat(MAX_ARGUMENT_CHARACTERS + 1)

  // Properties

  @Test
  fun `records encoded properties as arguments when properties are included`() {
    val fixture = KotlinxMapperFixture.create(includeProperties = true)
    val mapper = fixture.mapper

    val mapped = listOf(mapper.map(Detail("1")), mapper.map(Detail("2")))

    assertThat(mapped)
      .containsExactly(
        SentryBackStackEntry("Detail", mapOf("id" to "1")),
        SentryBackStackEntry("Detail", mapOf("id" to "2")),
      )
      .inOrder()
  }

  @Test
  fun `doesn't encode properties when properties are excluded`() {
    val fixture = KotlinxMapperFixture.create(includeProperties = false)
    val mapper = fixture.mapper

    val mapped = mapper.map(Detail("1"))

    assertThat(mapped).isEqualTo(SentryBackStackEntry("Detail"))
    assertThat(fixture.detailSerializer.serialized).isEmpty()
  }

  @Test
  fun `records no arguments for objects`() {
    val fixture = KotlinxMapperFixture.create(includeProperties = true)
    val mapper = fixture.mapper

    val mapped = mapper.map(Home)

    assertThat(mapped).isEqualTo(SentryBackStackEntry("Home", arguments = null))
  }

  @Test
  fun `records no arguments for classes without properties`() {
    val fixture = KotlinxMapperFixture.create(includeProperties = true)
    fixture.lookUp = { PropertyLess.serializer() }
    val mapper = fixture.mapper

    val mapped = mapper.map(PropertyLess())

    assertThat(mapped).isEqualTo(SentryBackStackEntry("PropertyLess", arguments = null))
  }

  @Test
  fun `records the value of entries whose serializer doesn't encode a class`() {
    val fixture = KotlinxMapperFixture.create(includeProperties = true)
    fixture.lookUp = { CodeSerializer }
    val mapper = fixture.mapper

    val mapped = mapper.map(Code("abc"))

    assertThat(mapped).isEqualTo(SentryBackStackEntry("Code", mapOf("value" to "abc")))
  }

  @Test
  fun `doesn't encode properties of entries that can't be named`() {
    val fixture = KotlinxMapperFixture.create(includeProperties = true)
    fixture.lookUp = { null }
    val mapper = fixture.mapper

    val mapped = mapper.mapAndReadArguments(Detail("1"))

    assertThat(mapped).isNull()
    assertThat(fixture.detailSerializer.serialized).isEmpty()
  }

  @Test
  fun `keeps recording arguments for other types after a type's name lookup throws a LinkageError`() {
    val fixture = KotlinxMapperFixture.create(includeProperties = true)
    fixture.lookUp = {
      if (it == Detail::class.java) throw NoSuchMethodError() else fixture.serializers[it]
    }
    val mapper = fixture.mapper
    mapper.map(Detail("1"))

    val mapped = mapper.map(Search("shoes"))

    assertThat(mapped).isEqualTo(SentryBackStackEntry("Search", mapOf("query" to "shoes")))
  }

  // Properties that can't be encoded

  @Test
  fun `keeps the name and records only the encoding failure when a type's properties can't be encoded`() {
    val fixture = KotlinxMapperFixture.create(includeProperties = true)
    val mapper = fixture.mapper

    val mapped = mapper.map(WithContextual("1", Unregistered("2")))

    assertThat(mapped)
      .isEqualTo(
        SentryBackStackEntry("WithContextual", droppedBy(ArgumentDropReason.ENCODING_FAILED)),
      )
  }

  @Test
  fun `keeps encoding a type's properties after they couldn't be encoded once`() {
    val fixture = KotlinxMapperFixture.create(includeProperties = true)
    fixture.detailSerializer.error = SerializationException("unencodable")
    val mapper = fixture.mapper
    mapper.mapAndReadArguments(Detail("1"))
    fixture.detailSerializer.error = null

    val mapped = mapper.map(Detail("2"))

    assertThat(mapped).isEqualTo(SentryBackStackEntry("Detail", mapOf("id" to "2")))
  }

  @Test
  fun `logs an unsupported-properties warning once per type whose properties can't be encoded`() {
    val fixture = KotlinxMapperFixture.create(includeProperties = true)
    fixture.detailSerializer.error = SerializationException("detail unencodable")
    fixture.searchSerializer.error = SerializationException("search unencodable")
    val mapper = fixture.mapper

    repeat(3) {
      mapper.mapAndReadArguments(Detail("$it"))
      mapper.mapAndReadArguments(Search("$it"))
    }

    verify(fixture.logger, times(1))
      .log(
        eq(SentryLevel.WARNING),
        any<Throwable>(),
        argThat<String> { contains(UNSUPPORTED_PROPERTIES) },
        eq(Detail::class.java.name),
      )
    verify(fixture.logger, times(1))
      .log(
        eq(SentryLevel.WARNING),
        any<Throwable>(),
        argThat<String> { contains(UNSUPPORTED_PROPERTIES) },
        eq(Search::class.java.name),
      )
    verifyNoMoreInteractions(fixture.logger)
  }

  @Test
  fun `doesn't log that a type's properties can't be encoded until its arguments are read`() {
    val fixture = KotlinxMapperFixture.create(includeProperties = true)
    fixture.detailSerializer.error = SerializationException("unencodable")
    val mapper = fixture.mapper

    mapper.map(Detail("1"))

    verifyNoInteractions(fixture.logger)
  }

  // Properties over the argument limits

  @Test
  fun `logs a warning with the drop reason once per type whose properties exceed the argument limits`() {
    val fixture = KotlinxMapperFixture.create(includeProperties = true)
    val mapper = fixture.mapper

    repeat(3) {
      mapper.mapAndReadArguments(Detail(overLimitId))
      mapper.mapAndReadArguments(Search(overLimitId))
    }

    verify(fixture.logger, times(1))
      .log(
        eq(SentryLevel.WARNING),
        any<String>(),
        eq(Detail::class.java.name),
        eq(ArgumentDropReason.CHARACTER_LIMIT.serializedValue),
      )
    verify(fixture.logger, times(1))
      .log(
        eq(SentryLevel.WARNING),
        any<String>(),
        eq(Search::class.java.name),
        eq(ArgumentDropReason.CHARACTER_LIMIT.serializedValue),
      )
  }

  // Property encoding that throws a LinkageError

  @Test
  fun `keeps encoding a type's properties after one entry's encoding throws a LinkageError`() {
    // A serializer may only reach a class that fails to link for some values (e.g., one subtype of
    // a sealed property), so a LinkageError only drops the arguments of the entry whose encoding
    // threw it, and leaves other types alone.
    val fixture = KotlinxMapperFixture.create(includeProperties = true)
    fixture.detailSerializer.error = NoClassDefFoundError()
    fixture.detailSerializer.failsFor = { it.id == "unlinkable" }
    val mapper = fixture.mapper

    val mapped =
      listOf(
        mapper.mapAndReadArguments(Detail("unlinkable")),
        mapper.mapAndReadArguments(Search("shoes")),
        mapper.mapAndReadArguments(Detail("2")),
      )

    assertThat(mapped)
      .containsExactly(
        SentryBackStackEntry("Detail", droppedBy(ArgumentDropReason.ENCODING_FAILED)),
        SentryBackStackEntry("Search", mapOf("query" to "shoes")),
        SentryBackStackEntry("Detail", mapOf("id" to "2")),
      )
      .inOrder()
  }

  @Test
  fun `logs a warning once per type whose property encoding throws a LinkageError`() {
    val error = AbstractMethodError()
    val fixture = KotlinxMapperFixture.create(includeProperties = true)
    fixture.detailSerializer.error = error
    fixture.searchSerializer.error = error
    val mapper = fixture.mapper

    repeat(3) {
      mapper.mapAndReadArguments(Detail("$it"))
      mapper.mapAndReadArguments(Search("$it"))
    }

    // Each entry's encoding threw, yet each type's warning was logged once.
    assertThat(fixture.detailSerializer.serialized)
      .containsExactly(Detail("0"), Detail("1"), Detail("2"))
    assertThat(fixture.searchSerializer.serialized)
      .containsExactly(Search("0"), Search("1"), Search("2"))
    verify(fixture.logger, times(1))
      .log(eq(SentryLevel.WARNING), eq(error), any<String>(), eq(Detail::class.java.name))
    verify(fixture.logger, times(1))
      .log(eq(SentryLevel.WARNING), eq(error), any<String>(), eq(Search::class.java.name))
    verifyNoMoreInteractions(fixture.logger)
  }

  // Property encoding that throws other exceptions

  @Test
  fun `logs a serializer-threw warning once per type whose property encoding throws an exception`() {
    val fixture = KotlinxMapperFixture.create(includeProperties = true)
    fixture.detailSerializer.error = IllegalArgumentException("invalid id")
    fixture.searchSerializer.error = IllegalArgumentException("invalid query")
    val mapper = fixture.mapper

    repeat(3) {
      mapper.mapAndReadArguments(Detail("$it"))
      mapper.mapAndReadArguments(Search("$it"))
    }

    verify(fixture.logger, times(1))
      .log(
        eq(SentryLevel.WARNING),
        any<Throwable>(),
        argThat<String> { contains(SERIALIZER_THREW) },
        eq(Detail::class.java.name),
      )
    verify(fixture.logger, times(1))
      .log(
        eq(SentryLevel.WARNING),
        any<Throwable>(),
        argThat<String> { contains(SERIALIZER_THREW) },
        eq(Search::class.java.name),
      )
    verifyNoMoreInteractions(fixture.logger)
  }

  @Test
  fun `logs a serializer-threw warning once for an entry whose arguments are read and then written`() {
    val fixture = KotlinxMapperFixture.create(includeProperties = true)
    fixture.detailSerializer.error = IllegalArgumentException("invalid id")
    val arguments = fixture.mapper.map(Detail("1"))?.arguments!!
    arguments.size

    assertFailsWith<DropArgumentsException> {
      (arguments as ArgumentSource).writeTo(TreeArgumentSink(ArgumentBudget()))
    }

    assertThat(fixture.detailSerializer.serialized).containsExactly(Detail("1"))
    verify(fixture.logger, times(1))
      .log(
        eq(SentryLevel.WARNING),
        any<Throwable>(),
        argThat<String> { contains(SERIALIZER_THREW) },
        eq(Detail::class.java.name),
      )
    verifyNoMoreInteractions(fixture.logger)
  }

  // Serializers that write outside the encoder's protocol

  @Test
  fun `drops the arguments of an entry whose serializer writes a value outside its elements`() {
    val fixture = KotlinxMapperFixture.create(includeProperties = true)
    fixture.lookUp = { KeylessDetailSerializer }

    val mapped = fixture.mapper.mapAndReadArguments(Detail("1"))

    assertThat(mapped)
      .isEqualTo(SentryBackStackEntry("Detail", droppedBy(ArgumentDropReason.ENCODING_FAILED)))
  }

  @Test
  fun `logs a protocol-violation warning for a serializer that writes outside its elements`() {
    val fixture = KotlinxMapperFixture.create(includeProperties = true)
    fixture.lookUp = { KeylessDetailSerializer }

    fixture.mapper.mapAndReadArguments(Detail("1"))

    verify(fixture.logger)
      .log(
        eq(SentryLevel.WARNING),
        any<ArgumentProtocolException>(),
        argThat<String> { contains(PROTOCOL_VIOLATION) },
        eq(Detail::class.java.name),
      )
    verifyNoMoreInteractions(fixture.logger)
  }

  // Serializer descriptors whose shape throws

  @Test
  fun `keeps the name and records the properties when an entry's descriptor's elementsCount throws`() {
    val fixture = KotlinxMapperFixture.create(includeProperties = true)
    fixture.lookUp = {
      ShapeThrowingDetailSerializer(elementsCountError = IllegalStateException("no count"))
    }
    val mapper = fixture.mapper

    val mapped = mapper.map(Detail("1"))

    assertThat(mapped).isEqualTo(SentryBackStackEntry("Detail", mapOf("id" to "1")))
  }

  @Test
  fun `keeps the name and records only the encoding failure when an entry's descriptor's kind throws`() {
    val fixture = KotlinxMapperFixture.create(includeProperties = true)
    fixture.lookUp = { ShapeThrowingDetailSerializer(kindError = IllegalStateException("no kind")) }
    val mapper = fixture.mapper

    val mapped = mapper.map(Detail("1"))

    assertThat(mapped)
      .isEqualTo(SentryBackStackEntry("Detail", droppedBy(ArgumentDropReason.ENCODING_FAILED)))
  }

  @Test
  fun `keeps the name and records only the encoding failure when a property-less entry's descriptor's kind throws`() {
    // Without properties, whether the entry may still have arguments depends on its kind.
    val fixture = KotlinxMapperFixture.create(includeProperties = true)
    fixture.lookUp = { KindThrowingPropertyLessSerializer }
    val mapper = fixture.mapper

    val mapped = mapper.map(PropertyLess())

    assertThat(mapped)
      .isEqualTo(
        SentryBackStackEntry("PropertyLess", droppedBy(ArgumentDropReason.ENCODING_FAILED)),
      )
  }

  @Test
  fun `logs a warning once for a type whose descriptor's kind throws`() {
    val error = IllegalStateException("no kind")
    val fixture = KotlinxMapperFixture.create(includeProperties = true)
    fixture.lookUp = { ShapeThrowingDetailSerializer(kindError = error) }
    val mapper = fixture.mapper

    repeat(3) { mapper.mapAndReadArguments(Detail("$it")) }

    verify(fixture.logger, times(1))
      .log(eq(SentryLevel.WARNING), eq(error), any<String>(), eq(Detail::class.java.name))
  }

  @Test
  fun `keeps the name and records the properties when an entry's descriptor's elementsCount throws a LinkageError`() {
    val fixture = KotlinxMapperFixture.create(includeProperties = true)
    fixture.lookUp = { ShapeThrowingDetailSerializer(elementsCountError = NoClassDefFoundError()) }
    val mapper = fixture.mapper

    val mapped = mapper.map(Detail("1"))

    assertThat(mapped).isEqualTo(SentryBackStackEntry("Detail", mapOf("id" to "1")))
  }

  @Test
  fun `keeps the name and records only the encoding failure when an entry's descriptor's kind throws a LinkageError`() {
    val fixture = KotlinxMapperFixture.create(includeProperties = true)
    fixture.lookUp = { ShapeThrowingDetailSerializer(kindError = NoClassDefFoundError()) }
    val mapper = fixture.mapper

    val mapped = mapper.map(Detail("1"))

    assertThat(mapped)
      .isEqualTo(SentryBackStackEntry("Detail", droppedBy(ArgumentDropReason.ENCODING_FAILED)))
  }

  @Test
  fun `propagates fatal errors thrown by an entry's descriptor's elementsCount`() {
    val error = OutOfMemoryError()
    val fixture = KotlinxMapperFixture.create(includeProperties = true)
    fixture.lookUp = { ShapeThrowingDetailSerializer(elementsCountError = error) }
    val mapper = fixture.mapper

    val thrown = assertFailsWith<OutOfMemoryError> { mapper.map(Detail("1")) }

    assertThat(thrown).isSameInstanceAs(error)
  }

  private companion object {
    const val UNSUPPORTED_PROPERTIES =
      "Contextual and open polymorphic properties and structured map keys aren't supported"

    const val SERIALIZER_THREW = "because a serializer threw"

    const val PROTOCOL_VIOLATION = "because a value was written outside the encoder's protocol"
  }
}
