package io.sentry.compose.navigation3.internal.backstack.kotlinx

import com.google.common.truth.Truth.assertThat
import io.sentry.ILogger
import io.sentry.SentryLevel
import io.sentry.compose.navigation3.SentryBackStackEntry
import io.sentry.compose.navigation3.internal.backstack.kotlinx.KotlinxMapperDiagnostics.Companion.LOOK_UP_FAILED
import io.sentry.compose.navigation3.internal.backstack.kotlinx.KotlinxMapperDiagnostics.Companion.SERIALIZER_NOT_FOUND
import io.sentry.compose.navigation3.internal.contract.UnknownEntryReason
import java.lang.annotation.AnnotationFormatError
import java.lang.reflect.InvocationTargetException
import kotlin.test.assertFailsWith
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.MetaSerializable
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argThat
import org.mockito.kotlin.eq
import org.mockito.kotlin.isNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.verifyNoMoreInteractions

@OptIn(ExperimentalSerializationApi::class)
@MetaSerializable
@Target(AnnotationTarget.CLASS)
private annotation class MetaSerializableRoute

@MetaSerializableRoute private data class MetaSerializableEntry(val id: String)

class KotlinxBackStackEntryMapperTest {

  @Serializable
  @SerialName("TabWithBodies")
  enum class TabWithBodies {
    FEED {
      override val icon = "feed"
    },
    SEARCH {
      override val icon = "search"
    };

    abstract val icon: String
  }

  data class NotSerializable(val id: String)

  enum class UnannotatedTab {
    FEED,
  }

  @Serializable data class Generic<T>(val value: T)

  // Construction

  @Test
  fun `logs nothing when created and the compatibility check passes`() {
    val logger = mock<ILogger>()

    KotlinxBackStackEntryMapper(logger = { logger })

    verifyNoInteractions(logger)
  }

  @Test
  fun `fails creation with the LinkageError the compatibility check throws`() {
    val error = NoSuchMethodError("serializerOrNull")

    val thrown =
      assertFailsWith<NoSuchMethodError> {
        KotlinxBackStackEntryMapper(checkCompatibility = { throw error }, logger = { mock() })
      }

    assertThat(thrown).isSameInstanceAs(error)
  }

  @Test
  fun `logs nothing when the compatibility check throws a LinkageError`() {
    // BuiltInBackStackEntryMappers logs the error it catches, so the mapper doesn't log it too.
    val logger = mock<ILogger>()

    assertFailsWith<NoSuchMethodError> {
      KotlinxBackStackEntryMapper(
        checkCompatibility = { throw NoSuchMethodError() },
        logger = { logger },
      )
    }

    verifyNoInteractions(logger)
  }

  @Test
  fun `logs an IllegalArgumentException the compatibility check throws at debug level`() {
    val error = IllegalArgumentException("lookup failed")
    val logger = mock<ILogger>()

    KotlinxBackStackEntryMapper(checkCompatibility = { throw error }, logger = { logger })

    verify(logger).log(eq(SentryLevel.DEBUG), eq(error), any<String>())
  }

  @Test
  fun `logs an IllegalStateException the compatibility check throws at debug level`() {
    val error = IllegalStateException("lookup failed")
    val logger = mock<ILogger>()

    KotlinxBackStackEntryMapper(checkCompatibility = { throw error }, logger = { logger })

    verify(logger).log(eq(SentryLevel.DEBUG), eq(error), any<String>())
  }

  @Test
  fun `names entries when the compatibility check throws an IllegalStateException`() {
    val fixture = Fixture.create(checkLinkage = { throw IllegalStateException() })
    val mapper = fixture.mapper

    val mapped = mapper.map(Detail("1"))

    assertThat(mapped).isEqualTo(SentryBackStackEntry("Detail"))
  }

  @Test
  fun `fails creation with another exception the compatibility check throws`() {
    val error = UnsupportedOperationException()

    val thrown =
      assertFailsWith<UnsupportedOperationException> {
        KotlinxBackStackEntryMapper(checkCompatibility = { throw error }, logger = { mock() })
      }

    assertThat(thrown).isSameInstanceAs(error)
  }

  // Naming

  @Test
  fun `names entries after their serializer's serial name`() {
    val fixture = Fixture.create()
    val mapper = fixture.mapper

    val mapped = listOf(mapper.map(Detail("1")), mapper.map(Search("shoes")))

    assertThat(mapped)
      .containsExactly(SentryBackStackEntry("Detail"), SentryBackStackEntry("Search"))
      .inOrder()
  }

  @Test
  fun `names constants of an enum with constant bodies after the enum's serializer`() {
    val fixture = Fixture.create()
    val mapper = fixture.mapper

    val mapped = mapper.map(TabWithBodies.SEARCH)

    assertThat(mapped).isEqualTo(SentryBackStackEntry("TabWithBodies"))
  }

  @Test
  fun `names entries without arguments`() {
    val fixture = Fixture.create()
    val mapper = fixture.mapper

    val mapped = mapper.map(Detail("1"))

    assertThat(checkNotNull(mapped).arguments).isNull()
  }

  // Annotation check

  @Test
  fun `returns null for unannotated entries, even if a serializer exists`() {
    // kotlinx.serialization has serializers for built-in types and enums that aren't @Serializable.
    val fixture = Fixture.create(lookUpSerializer = { String.serializer() })
    val mapper = fixture.mapper
    val entries = listOf("home", 42, UnannotatedTab.FEED, NotSerializable("1"))

    val mapped = entries.map(mapper::map)

    assertThat(mapped).containsExactly(null, null, null, null)
  }

  @Test
  fun `returns null for entries of a class annotated with a @MetaSerializable annotation`() {
    val fixture = Fixture.create()
    val mapper = fixture.mapper

    val mapped = mapper.map(MetaSerializableEntry("1"))

    assertThat(mapped).isNull()
  }

  @Test
  fun `doesn't look up serializers for entries that aren't annotated @Serializable`() {
    val fixture = Fixture.create()
    val mapper = fixture.mapper

    mapper.map(NotSerializable("1"))
    mapper.map("home")
    mapper.map(42)
    mapper.map(UnannotatedTab.FEED)

    assertThat(fixture.lookedUpTypes).isEmpty()
  }

  @Test
  fun `returns null and logs the error when the annotation check throws an exception`() {
    val error = AnnotationFormatError("malformed annotation")
    val fixture = Fixture.create(isAnnotatedSerializable = { throw error })
    val mapper = fixture.mapper

    val mapped = mapper.map(Detail("1"))

    assertThat(mapped).isNull()
    verifyLookUpFailureLogged(fixture.logger, error)
  }

  @Test
  fun `returns null and logs the error when the annotation check throws a LinkageError`() {
    val error = NoClassDefFoundError("com/example/MissingAnnotation")
    val fixture = Fixture.create(isAnnotatedSerializable = { throw error })
    val mapper = fixture.mapper

    val mapped = mapper.map(Detail("1"))

    assertThat(mapped).isNull()
    verifyLookUpFailureLogged(fixture.logger, error)
  }

  @Test
  fun `restores the interrupt flag when the annotation check throws InterruptedException`() {
    val fixture = Fixture.create(isAnnotatedSerializable = { throw InterruptedException() })
    val mapper = fixture.mapper

    try {
      mapper.map(Detail("1"))

      assertThat(Thread.currentThread().isInterrupted).isTrue()
    } finally {
      Thread.interrupted()
    }
  }

  @Test
  fun `keeps naming other types after the annotation check throws for one type`() {
    val fixture =
      Fixture.create(
        isAnnotatedSerializable = {
          if (it == Detail::class.java) throw AnnotationFormatError("malformed annotation")
          true
        },
      )
    val mapper = fixture.mapper
    mapper.map(Detail("1"))

    val mapped = mapper.map(Home)

    assertThat(mapped).isEqualTo(SentryBackStackEntry("Home"))
  }

  @Test
  fun `propagates a fatal error the annotation check throws`() {
    val error = OutOfMemoryError()
    val fixture = Fixture.create(isAnnotatedSerializable = { throw error })
    val mapper = fixture.mapper

    val thrown = assertFailsWith<OutOfMemoryError> { mapper.map(Detail("1")) }

    assertThat(thrown).isSameInstanceAs(error)
  }

  // Generic types

  @Test
  fun `returns null for entries of a generic @Serializable type`() {
    val fixture = Fixture.create()
    val mapper = fixture.mapper

    val mapped = mapper.map(Generic("1"))

    assertThat(mapped).isNull()
  }

  @Test
  fun `doesn't look up serializers for generic @Serializable types`() {
    val fixture = Fixture.create()
    val mapper = fixture.mapper

    mapper.map(Generic("1"))

    assertThat(fixture.lookedUpTypes).isEmpty()
  }

  // Serializer lookup failures

  @Test
  fun `returns null and logs that no serializer was found when the serializer lookup finds none`() {
    val fixture = Fixture.create(lookUpSerializer = { null })
    val mapper = fixture.mapper

    val mapped = mapper.map(Detail("1"))

    assertThat(mapped).isNull()
    verifySerializerNotFoundLogged(fixture.logger)
  }

  @Test
  fun `returns null and logs the error when the serializer lookup throws a LinkageError`() {
    val error = NoSuchMethodError("kotlinx.serialization.KSerializer.getDescriptor()")
    val fixture = Fixture.create(lookUpSerializer = { throw error })
    val mapper = fixture.mapper

    val mapped = mapper.map(Detail("1"))

    assertThat(mapped).isNull()
    verifyLookUpFailureLogged(fixture.logger, error)
  }

  @Test
  fun `returns null and logs a ReflectiveOperationException the serializer lookup throws`() {
    val error = NoSuchMethodException("serializer")
    val fixture = Fixture.create(lookUpSerializer = { throw error })
    val mapper = fixture.mapper

    val mapped = mapper.map(Detail("1"))

    assertThat(mapped).isNull()
    verifyLookUpFailureLogged(fixture.logger, error)
  }

  @Test
  fun `returns null and logs the error when the serializer lookup throws an unchecked exception`() {
    val error = TypeNotPresentException("com.example.RemovedSerializer", null)
    val fixture = Fixture.create(lookUpSerializer = { throw error })
    val mapper = fixture.mapper

    val mapped = mapper.map(Detail("1"))

    assertThat(mapped).isNull()
    verifyLookUpFailureLogged(fixture.logger, error)
  }

  @Test
  fun `returns null and logs the cause when the serializer lookup throws a wrapped exception`() {
    val cause = IllegalStateException("serializer() failed")
    val fixture = Fixture.create(lookUpSerializer = { throw InvocationTargetException(cause) })
    val mapper = fixture.mapper

    val mapped = mapper.map(Detail("1"))

    assertThat(mapped).isNull()
    verifyLookUpFailureLogged(fixture.logger, cause)
  }

  @Test
  fun `returns null and logs the cause when the serializer lookup throws a wrapped LinkageError`() {
    val cause = NoSuchMethodError("serializer() failed to link")
    val fixture = Fixture.create(lookUpSerializer = { throw InvocationTargetException(cause) })
    val mapper = fixture.mapper

    val mapped = mapper.map(Detail("1"))

    assertThat(mapped).isNull()
    verifyLookUpFailureLogged(fixture.logger, cause)
  }

  @Test
  fun `propagates a wrapped fatal error the serializer lookup throws, unwrapped`() {
    val cause = OutOfMemoryError("serializer() failed fatally")
    val fixture = Fixture.create(lookUpSerializer = { throw InvocationTargetException(cause) })
    val mapper = fixture.mapper

    val thrown = assertFailsWith<OutOfMemoryError> { mapper.map(Detail("1")) }

    assertThat(thrown).isSameInstanceAs(cause)
  }

  @Test
  fun `propagates a wrapped fatal error the serializer's descriptor throws, unwrapped`() {
    val cause = OutOfMemoryError("descriptor failed fatally")
    val serializer =
      object : NamingOnlySerializer<Detail>() {
        override val descriptor: SerialDescriptor
          get() = throw InvocationTargetException(cause)
      }
    val fixture = Fixture.create(lookUpSerializer = { serializer })
    val mapper = fixture.mapper

    val thrown = assertFailsWith<OutOfMemoryError> { mapper.map(Detail("1")) }

    assertThat(thrown).isSameInstanceAs(cause)
  }

  @Test
  fun `restores the interrupt flag when the serializer lookup throws a wrapped InterruptedException`() {
    val fixture =
      Fixture.create(lookUpSerializer = { throw InvocationTargetException(InterruptedException()) })
    val mapper = fixture.mapper

    try {
      mapper.map(Detail("1"))

      assertThat(Thread.currentThread().isInterrupted).isTrue()
    } finally {
      Thread.interrupted()
    }
  }

  @Test
  fun `returns null and logs the serializer lookup's InvocationTargetException without a cause`() {
    val error = InvocationTargetException(null)
    val fixture = Fixture.create(lookUpSerializer = { throw error })
    val mapper = fixture.mapper

    val mapped = mapper.map(Detail("1"))

    assertThat(mapped).isNull()
    verifyLookUpFailureLogged(fixture.logger, error)
  }

  @Test
  fun `returns null and logs the error when the serializer's descriptor throws`() {
    val error = IllegalStateException("descriptor failed")
    val serializer =
      object : NamingOnlySerializer<Detail>() {
        override val descriptor: SerialDescriptor
          get() = throw error
      }
    val fixture = Fixture.create(lookUpSerializer = { serializer })
    val mapper = fixture.mapper

    val mapped = mapper.map(Detail("1"))

    assertThat(mapped).isNull()
    verifyLookUpFailureLogged(fixture.logger, error)
  }

  @Test
  fun `restores the interrupt flag when the serializer lookup throws InterruptedException`() {
    val fixture = Fixture.create(lookUpSerializer = { throw InterruptedException() })
    val mapper = fixture.mapper

    try {
      mapper.map(Detail("1"))

      assertThat(Thread.currentThread().isInterrupted).isTrue()
    } finally {
      Thread.interrupted()
    }
  }

  @Test
  fun `keeps naming other types after the serializer lookup throws for one type`() {
    val fixture =
      Fixture.create(
        lookUpSerializer = {
          if (it == Detail::class.java) throw NoSuchMethodError() else SERIALIZERS[it]
        },
      )
    val mapper = fixture.mapper
    mapper.map(Detail("1"))

    val mapped = listOf(mapper.map(Home), mapper.map(Search("shoes")))

    assertThat(mapped)
      .containsExactly(SentryBackStackEntry("Home"), SentryBackStackEntry("Search"))
      .inOrder()
  }

  @Test
  fun `propagates a fatal error the serializer lookup throws`() {
    val error = OutOfMemoryError()
    val fixture = Fixture.create(lookUpSerializer = { throw error })
    val mapper = fixture.mapper

    val thrown = assertFailsWith<OutOfMemoryError> { mapper.map(Detail("1")) }

    assertThat(thrown).isSameInstanceAs(error)
  }

  // Caching

  @Test
  fun `looks up each @Serializable type's serializer once, including failed lookups`() {
    val fixture =
      Fixture.create(lookUpSerializer = { if (it == Search::class.java) null else SERIALIZERS[it] })
    val mapper = fixture.mapper

    repeat(3) {
      mapper.map(Home)
      mapper.map(Detail("$it"))
      mapper.map(Search("$it"))
    }

    assertThat(fixture.lookedUpTypes)
      .containsExactly(Home::class.java, Detail::class.java, Search::class.java)
  }

  @Test
  fun `looks up an enum with constant bodies once for all its constants`() {
    val fixture = Fixture.create()
    val mapper = fixture.mapper

    mapper.map(TabWithBodies.FEED)
    mapper.map(TabWithBodies.SEARCH)

    assertThat(fixture.lookedUpTypes).containsExactly(TabWithBodies::class.java)
  }

  @Test
  fun `doesn't look up a type's serializer again after the serializer lookup throws`() {
    val fixture = Fixture.create(lookUpSerializer = { throw NoSuchMethodError() })
    val mapper = fixture.mapper

    repeat(3) { mapper.map(Detail("$it")) }

    assertThat(fixture.lookedUpTypes).containsExactly(Detail::class.java)
  }

  @Test
  fun `doesn't check a type's annotation or look up its serializer again after the annotation check throws`() {
    val checkedTypes = mutableListOf<Class<*>>()
    val fixture =
      Fixture.create(
        isAnnotatedSerializable = {
          checkedTypes += it
          throw NoClassDefFoundError()
        },
      )
    val mapper = fixture.mapper

    repeat(3) { mapper.map(Detail("$it")) }

    assertThat(checkedTypes).containsExactly(Detail::class.java)
    assertThat(fixture.lookedUpTypes).isEmpty()
  }

  @Test
  fun `looks up a type's serializer again after the serializer lookup throws a fatal error`() {
    var hasThrown = false
    val fixture =
      Fixture.create(
        lookUpSerializer = {
          if (!hasThrown) {
            hasThrown = true
            throw OutOfMemoryError()
          }
          Detail.serializer()
        },
      )
    val mapper = fixture.mapper
    assertFailsWith<OutOfMemoryError> { mapper.map(Detail("1")) }

    val mapped = mapper.map(Detail("2"))

    assertThat(mapped).isEqualTo(SentryBackStackEntry("Detail"))
  }

  @Test
  fun `logs each type that isn't annotated @Serializable once`() {
    val fixture = Fixture.create()
    val mapper = fixture.mapper

    repeat(3) {
      mapper.map(NotSerializable("$it"))
      mapper.map("home")
      mapper.map(Home)
    }

    verifyNotSerializableLogged(fixture.logger, NotSerializable::class.java)
    verifyNotSerializableLogged(fixture.logger, String::class.java)
    verifyNoMoreInteractions(fixture.logger)
  }

  @Test
  fun `logs each generic @Serializable type once`() {
    val fixture = Fixture.create()
    val mapper = fixture.mapper

    repeat(3) {
      mapper.map(Generic("$it"))
      mapper.map(Home)
    }

    verify(fixture.logger)
      .log(
        eq(SentryLevel.WARNING),
        argThat<String> { contains("because the type has type parameters") },
        eq(Generic::class.java.name),
      )
    verifyNoMoreInteractions(fixture.logger)
  }

  @Test
  fun `logs each type whose serializer lookup fails once`() {
    val error = NoSuchMethodError()
    val fixture =
      Fixture.create(
        lookUpSerializer = {
          when (it) {
            Detail::class.java -> null
            Search::class.java -> throw error
            else -> SERIALIZERS[it]
          }
        },
      )
    val mapper = fixture.mapper

    repeat(3) {
      mapper.map(Detail("$it"))
      mapper.map(Search("$it"))
      mapper.map(Home)
    }

    verifySerializerNotFoundLogged(fixture.logger, Detail::class.java)
    verifyLookUpFailureLogged(fixture.logger, error, Search::class.java)
    verifyNoMoreInteractions(fixture.logger)
  }

  // unknownEntryReason()

  @Test
  fun `unknownEntryReason() - returns the entry not annotated reason for an entry whose type isn't @Serializable`() {
    val fixture = Fixture.create()
    val mapper = fixture.mapper
    mapper.map(NotSerializable("1"))

    val reason = mapper.unknownEntryReason(NotSerializable("1"))

    assertThat(reason).isEqualTo(UnknownEntryReason.ENTRY_NOT_ANNOTATED)
  }

  @Test
  fun `unknownEntryReason() - returns the serializer access threw reason if annotation checks throw an exception`() {
    val fixture =
      Fixture.create(
        isAnnotatedSerializable = { throw AnnotationFormatError("malformed annotation") },
      )
    val mapper = fixture.mapper
    mapper.map(Detail("1"))

    val reason = mapper.unknownEntryReason(Detail("1"))

    assertThat(reason).isEqualTo(UnknownEntryReason.SERIALIZER_ACCESS_THREW)
  }

  @Test
  fun `unknownEntryReason() - returns the serializer access threw reason if annotation checks throw a LinkageError`() {
    val fixture =
      Fixture.create(
        isAnnotatedSerializable = { throw NoClassDefFoundError("com/example/MissingAnnotation") },
      )
    val mapper = fixture.mapper
    mapper.map(Detail("1"))

    val reason = mapper.unknownEntryReason(Detail("1"))

    assertThat(reason).isEqualTo(UnknownEntryReason.SERIALIZER_ACCESS_THREW)
  }

  @Test
  fun `unknownEntryReason() - returns the generic entry type reason for an entry of a generic @Serializable type`() {
    val fixture = Fixture.create()
    val mapper = fixture.mapper
    mapper.map(Generic("1"))

    val reason = mapper.unknownEntryReason(Generic("1"))

    assertThat(reason).isEqualTo(UnknownEntryReason.GENERIC_ENTRY_TYPE)
  }

  @Test
  fun `unknownEntryReason() - returns the serializer not found reason if serializer lookups find none`() {
    val fixture = Fixture.create(lookUpSerializer = { null })
    val mapper = fixture.mapper
    mapper.map(Detail("1"))

    val reason = mapper.unknownEntryReason(Detail("1"))

    assertThat(reason).isEqualTo(UnknownEntryReason.SERIALIZER_NOT_FOUND)
  }

  @Test
  fun `unknownEntryReason() - returns the serializer access threw reason if serializer lookups throw an exception`() {
    val fixture =
      Fixture.create(lookUpSerializer = { throw IllegalStateException("lookup failed") })
    val mapper = fixture.mapper
    mapper.map(Detail("1"))

    val reason = mapper.unknownEntryReason(Detail("1"))

    assertThat(reason).isEqualTo(UnknownEntryReason.SERIALIZER_ACCESS_THREW)
  }

  @Test
  fun `unknownEntryReason() - returns the serializer access threw reason if serializer lookups throw a LinkageError`() {
    val fixture = Fixture.create(lookUpSerializer = { throw NoSuchMethodError() })
    val mapper = fixture.mapper
    mapper.map(Detail("1"))

    val reason = mapper.unknownEntryReason(Detail("1"))

    assertThat(reason).isEqualTo(UnknownEntryReason.SERIALIZER_ACCESS_THREW)
  }

  @Test
  fun `unknownEntryReason() - returns a type's reason for another entry of that type`() {
    val fixture = Fixture.create()
    val mapper = fixture.mapper
    mapper.map(NotSerializable("1"))

    val reason = mapper.unknownEntryReason(NotSerializable("2"))

    assertThat(reason).isEqualTo(UnknownEntryReason.ENTRY_NOT_ANNOTATED)
  }

  @Test
  fun `unknownEntryReason() - returns each type's own reason after entries of several types couldn't be named`() {
    val fixture =
      Fixture.create(lookUpSerializer = { if (it == Detail::class.java) null else SERIALIZERS[it] })
    val mapper = fixture.mapper
    val entries = listOf(Detail("1"), NotSerializable("1"), Generic("1"))
    repeat(2) { entries.forEach(mapper::map) }

    val reasons = entries.map(mapper::unknownEntryReason)

    assertThat(reasons)
      .containsExactly(
        UnknownEntryReason.SERIALIZER_NOT_FOUND,
        UnknownEntryReason.ENTRY_NOT_ANNOTATED,
        UnknownEntryReason.GENERIC_ENTRY_TYPE,
      )
      .inOrder()
  }

  @Test
  fun `unknownEntryReason() - returns the enum's reason for every constant of an enum with constant bodies`() {
    val fixture = Fixture.create(lookUpSerializer = { null })
    val mapper = fixture.mapper
    mapper.map(TabWithBodies.FEED)

    val reasons = listOf(TabWithBodies.FEED, TabWithBodies.SEARCH).map(mapper::unknownEntryReason)

    assertThat(reasons)
      .containsExactly(
        UnknownEntryReason.SERIALIZER_NOT_FOUND,
        UnknownEntryReason.SERIALIZER_NOT_FOUND,
      )
  }

  @Test
  fun `unknownEntryReason() - returns null for an entry whose type the mapper named`() {
    val fixture = Fixture.create()
    val mapper = fixture.mapper
    mapper.map(Detail("1"))
    mapper.map(TabWithBodies.FEED)

    val reasons = listOf(Detail("1"), TabWithBodies.FEED).map(mapper::unknownEntryReason)

    assertThat(reasons).containsExactly(null, null)
  }

  @Test
  fun `unknownEntryReason() - returns null for an entry whose type the mapper hasn't been asked to map`() {
    val fixture = Fixture.create()
    val mapper = fixture.mapper
    mapper.map(Generic("1"))

    val reason = mapper.unknownEntryReason(NotSerializable("1"))

    assertThat(reason).isNull()
  }

  @Test
  fun `unknownEntryReason() - returns null for an entry whose serializer lookup threw a fatal error`() {
    val fixture = Fixture.create(lookUpSerializer = { throw OutOfMemoryError() })
    val mapper = fixture.mapper
    assertFailsWith<OutOfMemoryError> { mapper.map(Detail("1")) }

    val reason = mapper.unknownEntryReason(Detail("1"))

    assertThat(reason).isNull()
  }

  @Test
  fun `unknownEntryReason() - doesn't check annotations, look up serializers, or log`() {
    val checkedTypes = mutableListOf<Class<*>>()
    val fixture =
      Fixture.create(
        isAnnotatedSerializable = {
          checkedTypes += it
          false
        },
      )
    val mapper = fixture.mapper

    mapper.unknownEntryReason(Detail("1"))
    mapper.unknownEntryReason(NotSerializable("1"))

    assertThat(checkedTypes).isEmpty()
    assertThat(fixture.lookedUpTypes).isEmpty()
    verifyNoInteractions(fixture.logger)
  }

  @Test
  fun `unknownEntryReason() - doesn't count as a request to map the entry's type`() {
    val fixture = Fixture.create()
    val mapper = fixture.mapper
    mapper.unknownEntryReason(NotSerializable("1"))

    val reason = mapper.unknownEntryReason(NotSerializable("1"))

    assertThat(reason).isNull()
  }

  private fun verifyNotSerializableLogged(logger: ILogger, type: Class<*>) {
    verify(logger)
      .log(
        eq(SentryLevel.WARNING),
        argThat<String> { contains("because the type is not @Serializable") },
        eq(type.name),
      )
  }

  private fun verifySerializerNotFoundLogged(logger: ILogger, type: Class<*> = Detail::class.java) {
    verify(logger)
      .log(
        eq(SentryLevel.WARNING),
        isNull<Throwable>(),
        any<String>(),
        eq(type.name),
        eq(SERIALIZER_NOT_FOUND),
      )
  }

  private fun verifyLookUpFailureLogged(
    logger: ILogger,
    error: Throwable,
    type: Class<*> = Detail::class.java,
  ) {
    verify(logger)
      .log(eq(SentryLevel.WARNING), eq(error), any<String>(), eq(type.name), eq(LOOK_UP_FAILED))
  }

  private companion object {
    val SERIALIZERS: Map<Class<*>, KSerializer<*>> =
      mapOf(
        Home::class.java to Home.serializer(),
        Detail::class.java to Detail.serializer(),
        Search::class.java to Search.serializer(),
        TabWithBodies::class.java to TabWithBodies.serializer(),
      )
  }

  /**
   * A [KotlinxBackStackEntryMapper] whose serializer lookups are recorded in [lookedUpTypes].
   * Without an `isAnnotatedSerializable` check, the mapper reads each type's real `@Serializable`
   * annotation.
   */
  private class Fixture
  private constructor(
    lookUpSerializer: (Class<*>) -> KSerializer<*>?,
    isAnnotatedSerializable: ((Class<*>) -> Boolean)?,
    checkLinkage: () -> Unit,
  ) {
    val logger = mock<ILogger>()
    val lookedUpTypes = mutableListOf<Class<*>>()
    val mapper: KotlinxBackStackEntryMapper

    init {
      val recordingLookUp: (Class<*>) -> KSerializer<*>? = { type ->
        lookedUpTypes += type
        lookUpSerializer(type)
      }
      mapper =
        if (isAnnotatedSerializable == null) {
          KotlinxBackStackEntryMapper(
            lookUpSerializer = recordingLookUp,
            checkCompatibility = checkLinkage,
            logger = { logger },
          )
        } else {
          KotlinxBackStackEntryMapper(
            lookUpSerializer = recordingLookUp,
            isAnnotatedSerializable = isAnnotatedSerializable,
            checkCompatibility = checkLinkage,
            logger = { logger },
          )
        }
    }

    companion object {
      fun create(
        lookUpSerializer: (Class<*>) -> KSerializer<*>? = { SERIALIZERS[it] },
        isAnnotatedSerializable: ((Class<*>) -> Boolean)? = null,
        checkLinkage: () -> Unit = {},
      ) = Fixture(lookUpSerializer, isAnnotatedSerializable, checkLinkage)
    }
  }
}
