package io.sentry.compose.navigation3.internal.backstack

import com.google.common.truth.Truth.assertThat
import io.sentry.ILogger
import io.sentry.Sentry
import io.sentry.SentryLevel
import io.sentry.compose.navigation3.BackStackEntryMapper
import io.sentry.compose.navigation3.SentryBackStackEntry
import io.sentry.compose.navigation3.internal.backstack.kotlinx.KotlinxBackStackEntryMapper
import io.sentry.compose.navigation3.internal.common.INCOMPATIBLE_KOTLINX_ADVICE
import io.sentry.compose.navigation3.internal.common.UnknownEntryReasonSource
import io.sentry.compose.navigation3.internal.contract.UnknownEntryReason
import io.sentry.test.initForTest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.test.assertFailsWith
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.junit.Test
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions

/**
 * The built-in mappers are singletons whose caches and warning history persist across tests. Tests
 * that assert logs must use `create()` or a fresh class loader to isolate that state.
 */
class BuiltInBackStackEntryMappersTest {

  @Serializable @SerialName("Home") data object Home

  @Serializable @SerialName("Detail") data class Detail(val id: String)

  data class NotSerializable(val id: String)

  @Serializable @SerialName("NamedBySerialName") private data object NamedBySerialName

  private data object UnnamedBySerialName

  private data object NeverMappedBySerialName

  @Serializable
  @SerialName("NamedBySerialNameAndProperties")
  private data object NamedBySerialNameAndProperties

  private data object UnnamedBySerialNameAndProperties

  private val kotlinxMapper = BackStackEntryMapper<Any> { SentryBackStackEntry("Kotlinx") }
  private val logger = mock<ILogger>()

  // serialName

  @Test
  fun `serialName - returns the same mapper on every access`() {
    assertThat(BuiltInBackStackEntryMappers.serialName)
      .isSameInstanceAs(BuiltInBackStackEntryMappers.serialName)
  }

  @Test
  fun `serialName - doesn't create the kotlinx mapper when read`() {
    val classLoader = KotlinxMapperHidingClassLoader()

    classLoader.companionMapper("getSerialName")

    assertThat(classLoader.wasKotlinxMapperRequested).isFalse()
  }

  @Test
  fun `serialName - returns null with the kotlinx serialization version reason if the kotlinx mapper is missing`() {
    val classLoader = KotlinxMapperHidingClassLoader()
    val mapper = classLoader.companionMapper("getSerialName")

    val mapped = mapper.map(Home)

    assertThat(mapped).isNull()
    assertThat(mapper.unknownEntryReason(Home)).isEqualTo(SERIALIZED_VERSION_REASON)
    assertThat(classLoader.wasKotlinxMapperRequested).isTrue()
  }

  @Test
  fun `serialName - returns null with the kotlinx serialization version reason if kotlinx serialization is missing`() {
    val classLoader = KotlinxMapperHidingClassLoader(hidesKotlinx = true)
    val entry = classLoader.notSerializableEntry("1")
    val mapper = classLoader.companionMapper("getSerialName")

    val mapped = listOf("home", entry).map(mapper::map)

    assertThat(mapped).containsExactly(null, null)
    assertThat(mapper.unknownEntryReason("home")).isEqualTo(SERIALIZED_VERSION_REASON)
    assertThat(mapper.unknownEntryReason(entry)).isEqualTo(SERIALIZED_VERSION_REASON)
    assertThat(classLoader.wasKotlinxRequested).isTrue()
  }

  @Test
  fun `serialName - holds no lock while logging a mapper creation failure on the first mapping`() {
    val race = raceOnFirstMapping("getSerialName")

    assertThat(race.otherThreadLoggerGotAppLock).isTrue()
  }

  @Test
  fun `serialName - uses the mapper created first for racing and later mappings`() {
    val race = raceOnFirstMapping("getSerialName")

    assertThat(race.unavailableTypeWarnings).isEqualTo(1)
  }

  // serialNameAndProperties

  @Test
  fun `serialNameAndProperties - records properties as arguments`() {
    val mapper = BuiltInBackStackEntryMappers.serialNameAndProperties

    val mapped = listOf(Home, Detail("1")).map(mapper::map)

    assertThat(mapped)
      .containsExactly(
        SentryBackStackEntry("Home"),
        SentryBackStackEntry("Detail", mapOf("id" to "1")),
      )
      .inOrder()
  }

  @Test
  fun `serialNameAndProperties - returns the same mapper on every access`() {
    assertThat(BuiltInBackStackEntryMappers.serialNameAndProperties)
      .isSameInstanceAs(BuiltInBackStackEntryMappers.serialNameAndProperties)
  }

  @Test
  fun `serialNameAndProperties - is a different mapper from serialName`() {
    assertThat(BuiltInBackStackEntryMappers.serialNameAndProperties)
      .isNotSameInstanceAs(BuiltInBackStackEntryMappers.serialName)
  }

  @Test
  fun `serialNameAndProperties - doesn't create the kotlinx mapper when read`() {
    val classLoader = KotlinxMapperHidingClassLoader()

    classLoader.companionMapper("getSerialNameAndProperties")

    assertThat(classLoader.wasKotlinxMapperRequested).isFalse()
  }

  @Test
  fun `serialNameAndProperties - maps entries to null when the kotlinx mapper can't be loaded`() {
    val classLoader = KotlinxMapperHidingClassLoader()

    val mapper = classLoader.companionMapper("getSerialNameAndProperties")

    assertThat(mapper.map(Home)).isNull()
    assertThat(classLoader.wasKotlinxMapperRequested).isTrue()
  }

  @Test
  fun `serialNameAndProperties - maps entries to null when kotlinx serialization is missing`() {
    val classLoader = KotlinxMapperHidingClassLoader(hidesKotlinx = true)
    val entry = classLoader.notSerializableEntry("1")

    val mapper = classLoader.companionMapper("getSerialNameAndProperties")

    assertThat(mapper.map("home")).isNull()
    assertThat(mapper.map(entry)).isNull()
    assertThat(classLoader.wasKotlinxRequested).isTrue()
  }

  // unknownEntryReason()

  @Test
  fun `unknownEntryReason() - returns the reason serialName couldn't name entries of the entry's type`() {
    BuiltInBackStackEntryMappers.serialName.map(UnnamedBySerialName)

    val reason = BuiltInBackStackEntryMappers.unknownEntryReason(UnnamedBySerialName)

    assertThat(reason).isEqualTo(UnknownEntryReason.ENTRY_NOT_ANNOTATED)
  }

  @Test
  fun `unknownEntryReason() - returns the reason serialNameAndProperties couldn't name entries of the type`() {
    BuiltInBackStackEntryMappers.serialNameAndProperties.map(UnnamedBySerialNameAndProperties)

    val reason = BuiltInBackStackEntryMappers.unknownEntryReason(UnnamedBySerialNameAndProperties)

    assertThat(reason).isEqualTo(UnknownEntryReason.ENTRY_NOT_ANNOTATED)
  }

  @Test
  fun `unknownEntryReason() - returns null for an entry type serialName named`() {
    BuiltInBackStackEntryMappers.serialName.map(NamedBySerialName)

    val reason = BuiltInBackStackEntryMappers.unknownEntryReason(NamedBySerialName)

    assertThat(reason).isNull()
  }

  @Test
  fun `unknownEntryReason() - returns null for an entry type serialNameAndProperties named`() {
    BuiltInBackStackEntryMappers.serialNameAndProperties.map(NamedBySerialNameAndProperties)

    val reason = BuiltInBackStackEntryMappers.unknownEntryReason(NamedBySerialNameAndProperties)

    assertThat(reason).isNull()
  }

  @Test
  fun `unknownEntryReason() - returns null for an entry type no built-in mapper has been asked to map`() {
    val reason = BuiltInBackStackEntryMappers.unknownEntryReason(NeverMappedBySerialName)

    assertThat(reason).isNull()
  }

  @Test
  fun `unknownEntryReason() - doesn't create a kotlinx mapper before a built-in mapper maps an entry`() {
    val classLoader = KotlinxMapperHidingClassLoader()

    val reason = classLoader.builtInUnknownEntryReason(Home)

    assertThat(reason).isNull()
    assertThat(classLoader.wasKotlinxMapperRequested).isFalse()
  }

  // create()

  @Test
  fun `create() - returns the kotlinx mapper without logging when it can be created`() {
    val mapper =
      BuiltInBackStackEntryMappers.create(logger = { logger }) {
        kotlinxMapper
      }

    assertThat(mapper).isSameInstanceAs(kotlinxMapper)
    verifyNoInteractions(logger)
  }

  @Test
  fun `create() - returns a mapper with the kotlinx serialization version reason for a NoClassDefFoundError`() {
    val mapper =
      BuiltInBackStackEntryMappers.create(logger = { logger }) {
        throw NoClassDefFoundError("kotlinx/serialization/KSerializer")
      }

    val mapped = mapper.map(Home)

    assertThat(mapped).isNull()
    assertThat((mapper as UnknownEntryReasonSource).unknownEntryReason(Home))
      .isEqualTo(UnknownEntryReason.KOTLINX_SERIALIZATION_VERSION)
  }

  @Test
  fun `create() - returns a mapper with the kotlinx serialization version reason for an ExceptionInInitializerError`() {
    val mapper =
      BuiltInBackStackEntryMappers.create(logger = { logger }) {
        throw ExceptionInInitializerError("static initializer failed")
      }

    val mapped = mapper.map(Home)

    assertThat(mapped).isNull()
    assertThat((mapper as UnknownEntryReasonSource).unknownEntryReason(Home))
      .isEqualTo(UnknownEntryReason.KOTLINX_SERIALIZATION_VERSION)
  }

  @Test
  fun `create() - logs the LinkageError and compatibility advice when creating the kotlinx mapper fails`() {
    val error = NoClassDefFoundError("kotlinx/serialization/KSerializer")

    BuiltInBackStackEntryMappers.create(logger = { logger }) { throw error }

    val message = argumentCaptor<String>()
    verify(logger, times(1)).log(eq(SentryLevel.WARNING), message.capture(), eq(error))
    assertThat(message.firstValue).contains(INCOMPATIBLE_KOTLINX_ADVICE)
  }

  @Test
  fun `create() - propagates an exception that isn't a LinkageError from creating the kotlinx mapper`() {
    val exception = IllegalStateException("mapper bug")

    val thrown =
      assertFailsWith<IllegalStateException> {
        BuiltInBackStackEntryMappers.create(logger = { logger }) {
          throw exception
        }
      }

    assertThat(thrown).isSameInstanceAs(exception)
  }

  /**
   * Races the first mappings of [Home] by the mapper of [getterName] to detect lock inversion: this
   * thread holds an app lock while mapping, and the other thread's mapper creation logs through a
   * logger that needs the same lock. Holding a lazy-initialization lock while logging would
   * deadlock. Then maps [Home] once more.
   *
   * Both threads create an [UnavailableBackStackEntryMapper], which warns once per entry type, so a
   * single warning shows that every mapping used the one mapper published first.
   *
   * Bounded waits prevent a hang. Assertions inside the helper verify the race's preconditions.
   */
  private fun raceOnFirstMapping(getterName: String): FirstMappingRace {
    val appLock = ReentrantLock()
    val logger = LockingLogger(appLock, thisThread = Thread.currentThread())
    initForTest(
      {
        it.dsn = "https://key@sentry.io/proj"
        it.isDebug = true
        it.setLogger(logger)
      },
      true,
    )
    try {
      val mapper = KotlinxMapperHidingClassLoader().companionMapper(getterName)
      appLock.lock()
      val otherThread = thread(name = "other-mapper-user") { mapper.map(Home) }
      assertThat(logger.otherThreadLogging.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue()

      try {
        mapper.map(Home)
      } finally {
        appLock.unlock()
      }
      otherThread.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS * 2))
      assertThat(otherThread.isAlive).isFalse()
      mapper.map(Home)

      return FirstMappingRace(
        otherThreadLoggerGotAppLock = logger.otherThreadGotLock,
        unavailableTypeWarnings = logger.unavailableTypeWarnings.get(),
      )
    } finally {
      Sentry.close()
    }
  }

  private class FirstMappingRace(
    val otherThreadLoggerGotAppLock: Boolean,
    /** How many times the racing and later mappings warned that [Home]'s mapper is unavailable. */
    val unavailableTypeWarnings: Int,
  )

  /**
   * An app's logger that takes [appLock] to log that the built-in mappers couldn't be created, as
   * an app's logger might, giving up after a timeout. Records whether a thread other than
   * [thisThread] got the lock, and counts warnings that an entry type's mapper is unavailable.
   */
  private class LockingLogger(private val appLock: ReentrantLock, private val thisThread: Thread) :
    ILogger {
    val otherThreadLogging = CountDownLatch(1)

    val unavailableTypeWarnings = AtomicInteger()

    @Volatile var otherThreadGotLock = false

    override fun log(level: SentryLevel, message: String, vararg args: Any?) {
      if (message.startsWith(MAPPER_UNAVAILABLE)) unavailableTypeWarnings.incrementAndGet()
    }

    override fun log(level: SentryLevel, message: String, throwable: Throwable?) {
      if (!message.startsWith(CREATION_FAILED)) return
      val isOtherThread = Thread.currentThread() != thisThread
      if (isOtherThread) otherThreadLogging.countDown()
      val gotLock = appLock.tryLock(TIMEOUT_SECONDS, TimeUnit.SECONDS)
      if (isOtherThread) otherThreadGotLock = gotLock
      if (gotLock) appLock.unlock()
    }

    override fun log(
      level: SentryLevel,
      throwable: Throwable?,
      message: String,
      vararg args: Any?,
    ) = Unit

    override fun isEnabled(level: SentryLevel?): Boolean = true
  }

  /**
   * Loads its own copy of this module's classes, so their singletons are created anew, but can't
   * find [KotlinxBackStackEntryMapper], as when it can't be linked against the app's
   * kotlinx.serialization. Other classes come from the test's class loader.
   *
   * With `hidesKotlinx = true`, it finds [KotlinxBackStackEntryMapper] but not
   * kotlinx.serialization itself, as when the app doesn't depend on it.
   */
  private class KotlinxMapperHidingClassLoader(private val hidesKotlinx: Boolean = false) :
    ClassLoader(BuiltInBackStackEntryMappersTest::class.java.classLoader) {

    @Volatile
    var wasKotlinxMapperRequested = false
      private set

    @Volatile
    var wasKotlinxRequested = false
      private set

    /** Returns a [NotSerializable] loaded by this class loader, which doesn't need kotlinx. */
    fun notSerializableEntry(id: String): Any =
      loadClass(NotSerializable::class.java.name).getConstructor(String::class.java).newInstance(id)

    /**
     * Returns the serialized value of what this class loader's
     * `BuiltInBackStackEntryMappers.unknownEntryReason()` returns for [backStackEntry].
     */
    fun builtInUnknownEntryReason(backStackEntry: Any): String? {
      val type = loadClass(BuiltInBackStackEntryMappers::class.java.name)
      val mappers = type.getField("INSTANCE").get(null)
      return type
        .getMethod("unknownEntryReason", Any::class.java)
        .invoke(mappers, backStackEntry)
        ?.serializedValue()
    }

    /** Returns the mapper of this class loader's `BackStackEntryMapper.Companion.<getterName>`. */
    fun companionMapper(getterName: String): Mapper {
      val companion =
        loadClass(BackStackEntryMapper::class.java.name).getField("Companion").get(null)
      return Mapper(companion.javaClass.getMethod(getterName).invoke(companion))
    }

    override fun loadClass(name: String, resolve: Boolean): Class<*> =
      synchronized(this) {
        when {
          name == HIDDEN_CLASS && !hidesKotlinx -> {
            wasKotlinxMapperRequested = true
            throw ClassNotFoundException(name)
          }
          name.startsWith(KOTLINX_PACKAGE) && hidesKotlinx -> {
            wasKotlinxRequested = true
            throw ClassNotFoundException(name)
          }
          !name.startsWith(ISOLATED_PACKAGE) -> super.loadClass(name, resolve)
          else -> findLoadedClass(name) ?: define(name)
        }
      }

    private fun define(name: String): Class<*> {
      val bytes =
        parent.getResourceAsStream(name.replace('.', '/') + ".class")?.use { it.readBytes() }
          ?: throw ClassNotFoundException(name)
      return defineClass(name, bytes, 0, bytes.size)
    }

    /** A mapper loaded by this class loader, whose types differ from the test's. */
    class Mapper(val delegate: Any) {
      val type: Class<*> = delegate.javaClass

      fun map(backStackEntry: Any): Any? =
        type.getMethod("map", Any::class.java).invoke(delegate, backStackEntry)

      /** Returns the serialized value of the mapper's unknown entry reason for [backStackEntry]. */
      fun unknownEntryReason(backStackEntry: Any): String? =
        type
          .getMethod("unknownEntryReason", Any::class.java)
          .invoke(delegate, backStackEntry)
          ?.serializedValue()
    }

    private companion object {
      const val ISOLATED_PACKAGE = "io.sentry.compose.navigation3."
      const val KOTLINX_PACKAGE = "kotlinx.serialization."
      val HIDDEN_CLASS: String = KotlinxBackStackEntryMapper::class.java.name

      /** Reads an `UnknownEntryReason` loaded by another class loader, whose type differs. */
      fun Any.serializedValue(): String =
        javaClass.getMethod("getSerializedValue").invoke(this) as String
    }
  }

  private companion object {
    /** Bounds every wait, so that a deadlock fails the test rather than hanging it. */
    const val TIMEOUT_SECONDS = 5L

    const val CREATION_FAILED = "Nav3 built-in mapper creation failed."

    const val MAPPER_UNAVAILABLE = "Nav3 mapper unavailable for type"

    val SERIALIZED_VERSION_REASON = UnknownEntryReason.KOTLINX_SERIALIZATION_VERSION.serializedValue
  }
}
