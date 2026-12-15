package io.sentry.compose.navigation3.internal.backstack.kotlinx

import io.sentry.ILogger
import io.sentry.SentryLevel.DEBUG
import io.sentry.SentryLevel.WARNING
import io.sentry.compose.navigation3.BackStackEntryMapper
import io.sentry.compose.navigation3.SentryBackStackEntry
import io.sentry.compose.navigation3.internal.backstack.kotlinx.KotlinxPropertiesEncoder.MAX_SERIALIZER_NESTING
import io.sentry.compose.navigation3.internal.common.ArgumentProtocolException
import io.sentry.compose.navigation3.internal.common.DropArgumentsException
import io.sentry.compose.navigation3.internal.common.INCOMPATIBLE_KOTLINX_ADVICE
import io.sentry.compose.navigation3.internal.common.UnknownEntryReasonSource
import io.sentry.compose.navigation3.internal.contract.ArgumentConstraints.MAX_ARGUMENT_CHARACTERS
import io.sentry.compose.navigation3.internal.contract.ArgumentConstraints.MAX_ARGUMENT_DEPTH
import io.sentry.compose.navigation3.internal.contract.ArgumentConstraints.MAX_ARGUMENT_VALUES
import io.sentry.compose.navigation3.internal.contract.ArgumentDropReason
import io.sentry.compose.navigation3.internal.contract.UNKNOWN_ENTRY_NAME
import io.sentry.compose.navigation3.internal.contract.UnknownEntryReason
import io.sentry.util.ExceptionUtils
import java.lang.reflect.GenericSignatureFormatError
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.MalformedParameterizedTypeException
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.StructureKind

/**
 * Implementation of [BackStackEntryMapper.SerialName] and
 * [BackStackEntryMapper.SerialNameAndProperties], each of which relies on kotlinx serializers.
 */
@Suppress("TooManyFunctions")
internal class KotlinxBackStackEntryMapper(
  /**
   * Whether this mapper returns each back stack entry's properties as arguments, as well as its
   * name.
   */
  private val includeProperties: Boolean = false,
  /**
   * Returns the serializer of a back stack entry's `@Serializable` class, or `null` if there's none
   * (e.g. for a generic class). Only called for classes marked `@Serializable`.
   *
   * May throw, as the lookup can run the app's serializer code for the first time.
   */
  private val lookUpSerializer: (Class<*>) -> KSerializer<*>? = ::reflectiveSerializerOrNull,
  /**
   * Whether a back stack entry's class is annotated with `@Serializable`.
   *
   * May throw, as reading the class's annotations can fail.
   */
  private val isAnnotatedSerializable: (Class<*>) -> Boolean = serializableAnnotationCheck(),
  /** Throws a [LinkageError] if the app's kotlinx.serialization version is incompatible. */
  checkCompatibility: () -> Unit = { checkKotlinxCompatibility() },
  /**
   * Returns why the properties encoder can't be used with the app's kotlinx.serialization version,
   * or `null` if it can. Only called if [includeProperties] is `true`.
   */
  checkEncoderCompatibility: () -> Throwable? = { kotlinxEncoderIncompatibility() },
  logger: () -> ILogger,
) : BackStackEntryMapper<Any>, UnknownEntryReasonSource {

  // Serializer lookups use reflection and mapping runs on every navigation, so we cache each
  // class's serializer and name. Cache size is bounded by the number of back stack entry types.
  private val types = ConcurrentHashMap<Class<*>, CachedType>()

  private val diagnostics = KotlinxMapperDiagnostics(logger)

  init {
    // Note: We deliberately don't catch LinkageErrors. Instead, they propagate to
    // BuiltInBackStackEntryMappers.create(), which falls back to UnavailableBackStackEntryMapper.
    try {
      checkCompatibility()
    } catch (e: IllegalArgumentException) {
      // kotlinx.serialization reports lookup failures as SerializationException, an
      // IllegalArgumentException. Neither it nor an IllegalStateException means the version is
      // incompatible, so we name entries and handle any failure per type.
      diagnostics.compatibilityCheckFailed(e)
    } catch (e: IllegalStateException) {
      diagnostics.compatibilityCheckFailed(e)
    }
  }

  /**
   * `true` if the app's kotlinx.serialization version can't be used to encode properties. Entries
   * with properties then record [ArgumentDropReason.ENCODING_FAILED] without being encoded. Names
   * are unaffected.
   */
  private val isEncodingIncompatible: Boolean =
    includeProperties &&
      run {
        val error = checkEncoderCompatibility() ?: return@run false
        diagnostics.incompatibleEncoder(error)
        true
      }

  override fun map(backStackEntry: Any): SentryBackStackEntry? {
    val type = entryType(backStackEntry)
    val cached =
      when (val cachedType = cachedType(type)) {
        is CachedType.Resolved -> cachedType
        is CachedType.Unresolved -> return null
      }

    val arguments = if (includeProperties) argumentsOf(type, cached, backStackEntry) else null

    return SentryBackStackEntry(cached.name, arguments)
  }

  override fun unknownEntryReason(backStackEntry: Any): UnknownEntryReason? =
    (types[entryType(backStackEntry)] as? CachedType.Unresolved)?.reason

  /** Returns the class whose serializer names [backStackEntry]. */
  private fun entryType(backStackEntry: Any): Class<*> =
    // An enum constant with a body is an instance of an anonymous subclass, which isn't
    // @Serializable itself, so we look up the enum class instead.
    (backStackEntry as? Enum<*>)?.declaringJavaClass ?: backStackEntry.javaClass

  private fun cachedType(type: Class<*>): CachedType {
    types[type]?.let {
      return it
    }

    // Threads that race on a type's first entry may each look it up and log a failure, but only
    // one result is ever cached.
    val result = lookUp(type)
    return types.putIfAbsent(type, result) ?: result
  }

  /**
   * Looks up [type]'s serializer and serial name. Logs if the serializer isn't available or the
   * name can't be resolved.
   *
   * The lookup can run the app's serializer code and fail for the provided `type`. Rather than
   * throw, this method returns [CachedType.Unresolved] with the reason. That allows the caller to
   * cache the returned value, so that failing lookups are queried and logged only once per type.
   */
  @OptIn(ExperimentalSerializationApi::class)
  private fun lookUp(type: Class<*>): CachedType {
    checkEligibleForLookup(type)?.let {
      return CachedType.Unresolved(reason = it)
    }

    return try {
      val serializer = lookUpSerializer(type)
      if (serializer == null) {
        unresolved(type, error = null)
      } else {
        val descriptor = serializer.descriptor
        // Read before the shape, so a failure reading the shape doesn't cost the type its name.
        val name = descriptor.serialName
        CachedType.Resolved(name, serializer, includeProperties && hasProperties(descriptor))
      }
    } catch (e: InvocationTargetException) {
      // The type's serializer() or descriptor threw through reflection, e.g., a custom serializer's
      // ExceptionInInitializerError. A wrapped LinkageError fails only this type, so it isn't
      // rethrown as fatal.
      val cause = e.cause
      if (cause != null && cause !is LinkageError) {
        ExceptionUtils.rethrowIfFatal(cause)
      }
      unresolved(type, cause ?: e)
    } catch (e: LinkageError) {
      // Construction checks the library itself, so this likely comes from the type's serializer,
      // e.g., one compiled against another kotlinx.serialization version. It fails only this type.
      unresolved(type, e)
    } catch (@Suppress("TooGenericExceptionCaught") t: Throwable) {
      // Broad b/c reflection throws its own unchecked exceptions (e.g., TypeNotPresentException
      // when R8 removed a custom serializer), and custom descriptors may throw anything. The type
      // is cached as unresolved to prevent re-failing on every navigation.
      ExceptionUtils.rethrowIfFatal(t)
      unresolved(type, t)
    }
  }

  /**
   * Checks whether [type] is eligible for serializer retrieval.
   *
   * Returns `null` if eligible; otherwise returns the reason for ineligibility and logs.
   */
  private fun checkEligibleForLookup(type: Class<*>): UnknownEntryReason? =
    checkSerializableAnnotation(type)
      ?: if (isGeneric(type)) {
        diagnostics.genericType(type)
        UnknownEntryReason.GENERIC_ENTRY_TYPE
      } else {
        null
      }

  /**
   * Checks that [type] is annotated with `@Serializable` so that built-in types and unannotated
   * enums aren't named using unhelpful or potentially obfuscated serial names.
   *
   * Returns `null` if the annotation is present; otherwise returns the failure reason and logs.
   */
  private fun checkSerializableAnnotation(type: Class<*>): UnknownEntryReason? =
    try {
      if (isAnnotatedSerializable(type)) {
        null
      } else {
        diagnostics.notSerializable(type)
        UnknownEntryReason.ENTRY_NOT_ANNOTATED
      }
    } catch (e: LinkageError) {
      // Fails only this type.
      unresolved(type, e).reason
    } catch (@Suppress("TooGenericExceptionCaught") t: Throwable) {
      // Broad b/c annotation parsing has undocumented failure modes.
      ExceptionUtils.rethrowIfFatal(t)
      unresolved(type, t).reason
    }

  /**
   * Whether [type] is generic (i.e., has type parameters). If so, serialization requires type
   * arguments that can't be recovered from an entry at runtime.
   *
   * Returns `false` if `type`'s generic signature can't be read (e.g., because it's malformed, the
   * type was removed by R8, etc.).
   */
  private fun isGeneric(type: Class<*>): Boolean =
    try {
      type.typeParameters.isNotEmpty()
    } catch (_: GenericSignatureFormatError) {
      false
    } catch (_: MalformedParameterizedTypeException) {
      false
    } catch (_: TypeNotPresentException) {
      false
    }

  /**
   * Returns an unresolved cached type based on the provided [type], and logs.
   *
   * [error] is the exception thrown when trying to read the `type`'s annotations, serializer, or
   * descriptor.
   */
  private fun unresolved(type: Class<*>, error: Throwable?): CachedType.Unresolved {
    diagnostics.unresolved(type, error)
    return CachedType.Unresolved(
      reason =
        if (error == null) {
          UnknownEntryReason.SERIALIZER_NOT_FOUND
        } else {
          UnknownEntryReason.SERIALIZER_ACCESS_THREW
        },
    )
  }

  /**
   * Whether entries described by [descriptor] may have properties. A class or object without
   * properties records no arguments, so its entries aren't encoded.
   */
  @OptIn(ExperimentalSerializationApi::class)
  private fun hasProperties(descriptor: SerialDescriptor): Boolean =
    try {
      descriptor.elementsCount > 0 ||
        (descriptor.kind != StructureKind.CLASS && descriptor.kind != StructureKind.OBJECT)
    } catch (_: LinkageError) {
      // As for the name, a LinkageError from the type's own descriptor only fails this type.
      true
    } catch (@Suppress("TooGenericExceptionCaught") t: Throwable) {
      // Broad b/c a custom serializer's descriptor is host app code, which may throw anything. The
      // entry keeps its name, and encoding, which reads the same descriptor, records why its
      // arguments are dropped.
      ExceptionUtils.rethrowIfFatal(t)
      true
    }

  /**
   * Returns the encoded arguments derived from [backStackEntry]'s properties, or `null` if its
   * [type] has no properties.
   */
  private fun argumentsOf(
    type: Class<*>,
    cached: CachedType.Resolved,
    backStackEntry: Any,
  ): Map<String, Any?>? {
    if (!cached.hasProperties) {
      return null
    }
    if (isEncodingIncompatible) {
      return KotlinxArgumentSource.UNENCODABLE
    }
    @Suppress("UNCHECKED_CAST")
    return KotlinxArgumentSource.encode(backStackEntry, cached.serializer as KSerializer<Any>) {
      error ->
      diagnostics.propertyFailure(type, error)
    }
  }

  /** What [lookUp] found for a back stack entry type, cached so each type is looked up once. */
  private sealed interface CachedType {

    /**
     * A type that can be named: its [name], its [serializer], and whether it [hasProperties] to
     * encode. `hasProperties` is always `false` if the mapper doesn't include properties.
     */
    class Resolved(
      val name: String,
      val serializer: KSerializer<*>,
      val hasProperties: Boolean,
    ) : CachedType

    /**
     * A type that can't be named, e.g., because it isn't `@Serializable` or reading its serializer
     * failed. Its entries are recorded as [UNKNOWN_ENTRY_NAME], with [reason].
     */
    class Unresolved(val reason: UnknownEntryReason) : CachedType
  }

  private companion object {

    /** Returns whether a class is annotated with `@Serializable`. */
    private fun serializableAnnotationCheck(): (Class<*>) -> Boolean {
      // Resolved here, when the mapper is created, rather than on the first map() call, so that if
      // the annotation class can't be linked, creating this mapper fails and
      // BuiltInBackStackEntryMappers falls back to UnavailableBackStackEntryMapper.
      val serializableAnnotation: Class<Serializable> = Serializable::class.java
      return { type -> type.isAnnotationPresent(serializableAnnotation) }
    }
  }
}

/**
 * The warnings [KotlinxBackStackEntryMapper] logs if it can't find the serializer for a back stack
 * entry, resolve the entry's name, or encode its properties.
 *
 * Only decides what's logged, and how often. Whether a type is looked up or encoded again is up to
 * the mapper.
 *
 * The R8 check matches the start of [compatibilityCheckFailed]'s and [incompatibleEncoder]'s
 * messages, so rewording them requires updating `CompatibilityLogChecks.kt`
 * (`sentry-android-integration-tests/nav3-built-in-back-stack-mappers-r8-check`).
 */
internal class KotlinxMapperDiagnostics(private val logger: () -> ILogger) {

  /**
   * The kinds of property encoding failure already logged for each type. Failing types are still
   * encoded again, as whether encoding fails can depend on the value, so this only keeps each
   * warning from being logged more than once per type.
   */
  private val loggedPropertyFailures =
    Collections.newSetFromMap(ConcurrentHashMap<Pair<Class<*>, PropertyFailure>, Boolean>())

  /** Logs that entries of [type] can't be named because the type isn't `@Serializable`. */
  fun notSerializable(type: Class<*>) {
    logger()
      .log(
        WARNING,
        "Nav3 can't name entries of type %s because the type is not @Serializable. Using " +
          "$UNKNOWN_ENTRY_NAME. Add @Serializable or use a custom BackStackEntryMapper.",
        type.name,
      )
  }

  /** Logs that serial names for entries of [type] can't be resolved because the type is generic. */
  fun genericType(type: Class<*>) {
    logger()
      .log(
        WARNING,
        "Nav3 can't name entries of type %s because the type has type parameters. Using " +
          "$UNKNOWN_ENTRY_NAME. Use a custom BackStackEntryMapper.",
        type.name,
      )
  }

  /**
   * Logs that the compatibility check threw [error], which doesn't mean kotlinx.serialization is
   * incompatible. The mapper handles subsequent failures per type.
   */
  fun compatibilityCheckFailed(error: RuntimeException) {
    // DEBUG b/c a failed check doesn't affect what's recorded.
    logger()
      .log(
        DEBUG,
        error,
        "Nav3 couldn't verify kotlinx.serialization compatibility (see the attached error). " +
          "Handling failures per entry type.",
      )
  }

  /**
   * Logs [error] indicating that the app's kotlinx.serialization version can't be used to encode
   * properties. Entries are recorded by name without arguments.
   */
  fun incompatibleEncoder(error: Throwable) {
    logger()
      .log(
        WARNING,
        "Nav3 SerialNameAndProperties is incompatible with this app's kotlinx.serialization " +
          "version. Recording names without arguments. $INCOMPATIBLE_KOTLINX_ADVICE",
        error,
      )
  }

  /**
   * Logs why encoding the properties of an entry of [type] failed. Logged once per type and kind of
   * failure, as whether encoding fails can depend on the entry's values (e.g., whether a contextual
   * property is null, or which subtype a sealed property has).
   *
   * Attaches [error] unless it's a [DropArgumentsException], which carries only the reason that's
   * logged.
   */
  @Suppress("LongMethod") // One flat branch per kind of failure.
  fun propertyFailure(type: Class<*>, error: Throwable) {
    when (error) {
      is DropArgumentsException ->
        logOncePerType(type, PropertyFailure.OVER_LIMITS) {
          log(
            WARNING,
            "Nav3 dropped arguments for type %s (%s). Limits are $MAX_ARGUMENT_DEPTH levels, " +
              "$MAX_ARGUMENT_VALUES values, $MAX_ARGUMENT_CHARACTERS characters, and " +
              "$MAX_SERIALIZER_NESTING nested serializer calls. Map keys must stringify to " +
              "distinct strings. Use a custom BackStackEntryMapper to select fewer properties or " +
              "flatten nested values.",
            type.name,
            error.reason.serializedValue,
          )
        }
      is SerializationException ->
        logOncePerType(type, PropertyFailure.UNENCODABLE) {
          log(
            WARNING,
            error,
            "Nav3 couldn't encode properties for type %s. Recording names without arguments. " +
              "Contextual and open polymorphic properties and structured map keys aren't " +
              "supported. Use a custom BackStackEntryMapper to select supported properties or " +
              "extract arguments directly. See the attached error.",
            type.name,
          )
        }
      is ArgumentProtocolException ->
        logOncePerType(type, PropertyFailure.PROTOCOL_VIOLATION) {
          log(
            WARNING,
            error,
            "Nav3 couldn't encode properties for type %s because a value was written outside " +
              "the encoder's protocol (by a custom serializer or an SDK bug). Recording names " +
              "without arguments. See the attached error.",
            type.name,
          )
        }
      is LinkageError ->
        logOncePerType(type, PropertyFailure.UNLOADABLE) {
          log(
            WARNING,
            error,
            "Nav3 couldn't encode properties for type %s because a required class couldn't be " +
              "linked, initialized, or found. Recording names without arguments. See the " +
              "attached error. If all types fail, kotlinx.serialization may be incompatible. " +
              INCOMPATIBLE_KOTLINX_ADVICE,
            type.name,
          )
        }
      else ->
        logOncePerType(type, PropertyFailure.THROWING) {
          log(
            WARNING,
            error,
            "Nav3 couldn't encode properties for type %s because a serializer threw. Recording " +
              "names without arguments. See the attached error.",
            type.name,
          )
        }
    }
  }

  /** Runs [log] on the logger unless a [failure] of this kind was already logged for [type]. */
  private inline fun logOncePerType(
    type: Class<*>,
    failure: PropertyFailure,
    log: ILogger.() -> Unit,
  ) {
    if (loggedPropertyFailures.add(type to failure)) {
      logger().log()
    }
  }

  /** Why encoding an entry's properties failed, which determines the warning we log. */
  private enum class PropertyFailure {
    /** Encoding threw a [SerializationException], e.g., for a contextual property. */
    UNENCODABLE,

    /**
     * The entry broke an argument limit, e.g., by having too many values, or has a map with two
     * keys recorded as the same string.
     */
    OVER_LIMITS,

    /**
     * A value was written out of order or couldn't be recorded (an [ArgumentProtocolException]),
     * e.g., by a custom serializer that writes values outside its elements.
     */
    PROTOCOL_VIOLATION,

    /** A serializer threw something other than a [SerializationException] or [LinkageError]. */
    THROWING,

    /** A class a serializer needs couldn't be linked, initialized, or found. */
    UNLOADABLE,
  }

  /**
   * Logs why [type] can't be named. [error] is what reading its annotations, serializer, or
   * descriptor threw, or `null` if the serializer lookup found none without throwing.
   *
   * [error] is attached in full. The lookup never sees an entry's values, so it only contains the
   * app's own messages (e.g., from a custom serializer) rather than nav route info.
   */
  fun unresolved(type: Class<*>, error: Throwable?) {
    val reason = if (error != null) LOOK_UP_FAILED else SERIALIZER_NOT_FOUND
    val advice =
      // An ExceptionInInitializerError only means the app's own initializer threw an exception.
      if (error is LinkageError && error !is ExceptionInInitializerError) {
        // E.g., an app serializer compiled against a newer kotlinx.serialization than the app
        // ships.
        "See the attached error. If all types fail, kotlinx.serialization may be incompatible. " +
          INCOMPATIBLE_KOTLINX_ADVICE
      } else if (error != null) {
        "See the attached error or use a custom BackStackEntryMapper."
      } else {
        "See BackStackEntryMapper.SerialName's documentation or use a custom BackStackEntryMapper."
      }
    logger()
      .log(
        WARNING,
        error,
        "Nav3 can't name entries of type %s because %s. Using $UNKNOWN_ENTRY_NAME. $advice",
        type.name,
        reason,
      )
  }

  companion object {

    /** Why a type can't be named, if reading its annotations, serializer, or descriptor threw. */
    const val LOOK_UP_FAILED: String = "reading its annotations, serializer, or descriptor failed"

    /** Why a type can't be named, if its serializer lookup found none without throwing. */
    const val SERIALIZER_NOT_FOUND: String =
      "no serializer was found (the type may be generic or require R8 keep rules)"
  }
}
