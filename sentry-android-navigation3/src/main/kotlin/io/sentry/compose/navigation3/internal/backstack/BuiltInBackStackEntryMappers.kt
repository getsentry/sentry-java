package io.sentry.compose.navigation3.internal.backstack

import androidx.annotation.VisibleForTesting
import io.sentry.ILogger
import io.sentry.ScopesAdapter
import io.sentry.SentryLevel.WARNING
import io.sentry.compose.navigation3.BackStackEntryMapper
import io.sentry.compose.navigation3.SentryBackStackEntry
import io.sentry.compose.navigation3.internal.backstack.kotlinx.KotlinxBackStackEntryMapper
import io.sentry.compose.navigation3.internal.common.INCOMPATIBLE_KOTLINX_ADVICE
import io.sentry.compose.navigation3.internal.common.UnknownEntryReasonSource
import io.sentry.compose.navigation3.internal.contract.UNKNOWN_ENTRY_NAME
import io.sentry.compose.navigation3.internal.contract.UnknownEntryReason
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

internal object BuiltInBackStackEntryMappers {

  private val logger: () -> ILogger = { ScopesAdapter.getInstance().options.logger }

  /**
   * A built-in [BackStackEntryMapper] for apps that use kotlinx.serialization and only need to
   * track the serial name of each of their back stack entries (and not each entry's properties).
   *
   * Falls back to [UnavailableBackStackEntryMapper] if the underlying kotlinx mapper can't be
   * created.
   *
   * See [BackStackEntryMapper.SerialName] for more details.
   */
  val serialName: DeferredBackStackEntryMapper =
    // Uses a deferred map because apps may read this while composing, which Compose can discard.
    // SentryNavEffect is careful to call serialName.map() only from an effect.
    DeferredBackStackEntryMapper {
      create(logger) { KotlinxBackStackEntryMapper(logger = logger) }
    }

  /**
   * Like [serialName], but also returns the properties of each back stack entry as Sentry
   * arguments.
   *
   * Falls back to [UnavailableBackStackEntryMapper] if the underlying kotlinx mapper can't be
   * created.
   *
   * See [BackStackEntryMapper.SerialNameAndProperties] for more details.
   */
  val serialNameAndProperties: DeferredBackStackEntryMapper =
    // Deferred for the same reason as serialName.
    DeferredBackStackEntryMapper {
      create(logger) { KotlinxBackStackEntryMapper(includeProperties = true, logger = logger) }
    }

  /**
   * Returns the mapper created by [newKotlinxMapper], or an [UnavailableBackStackEntryMapper] if
   * the mapper can't be linked or initialized.
   */
  @VisibleForTesting
  fun create(
    logger: () -> ILogger,
    newKotlinxMapper: () -> BackStackEntryMapper<Any>,
  ): BackStackEntryMapper<Any> {
    return try {
      newKotlinxMapper()
    } catch (e: LinkageError) {
      // A missing or incompatible kotlinx-serialization-core version will throw a LinkageError, as
      // will a failed initializer in it or in the SDK. Fall back instead of crashing.
      logger()
        .log(
          WARNING,
          "Nav3 built-in mapper creation failed. Using $UNKNOWN_ENTRY_NAME for all entries. See " +
            "the attached error. $INCOMPATIBLE_KOTLINX_ADVICE",
          e,
        )
      UnavailableBackStackEntryMapper(logger)
    }
  }

  /**
   * Returns an [UnknownEntryReason] explaining why our built-in mappers couldn't produce a
   * [SentryBackStackEntry] for the provided [backStackEntry], or `null` otherwise (e.g., mapping
   * succeeded or no mapping has been attempted yet for that type).
   *
   * Evaluates entries on a per-type basis, i.e., once an entry mapping fails, this method will
   * return the same reason for all entries of that type, even if those entries have different
   * properties.
   */
  fun unknownEntryReason(backStackEntry: Any): UnknownEntryReason? =
    // Custom mappers may delegate to any of our built-in mappers, so we check all of them. The
    // order doesn't matter because they share the same encoding infrastructure and so generate
    // the same UnknownEntryReason for a given entry type.
    serialName.unknownEntryReason(backStackEntry)
      ?: serialNameAndProperties.unknownEntryReason(backStackEntry)
}

/**
 * A fallback for situations where the host app doesn't support a built-in [BackStackEntryMapper].
 *
 * Maps every back stack entry to `null` and gives
 * [UnknownEntryReason.KOTLINX_SERIALIZATION_VERSION] as the reason for each entry type. Logs once
 * per requested entry type.
 */
internal class UnavailableBackStackEntryMapper(
  private val logger: () -> ILogger,
) : BackStackEntryMapper<Any>, UnknownEntryReasonSource {

  private val unnamedTypes = Collections.newSetFromMap(ConcurrentHashMap<Class<*>, Boolean>())

  override fun map(backStackEntry: Any): SentryBackStackEntry? {
    val type = backStackEntry.javaClass

    if (unnamedTypes.add(type)) {
      logger()
        .log(
          WARNING,
          "Nav3 mapper unavailable for type %s. Using $UNKNOWN_ENTRY_NAME. Use a custom " +
            "BackStackEntryMapper.",
          type.name,
        )
    }

    return null
  }

  override fun unknownEntryReason(backStackEntry: Any): UnknownEntryReason? =
    if (backStackEntry.javaClass in unnamedTypes) {
      UnknownEntryReason.KOTLINX_SERIALIZATION_VERSION
    } else {
      null
    }
}

/**
 * A [BackStackEntryMapper] that creates the mapper it delegates to on its first [map] call, rather
 * than when it's constructed.
 *
 * If [create] throws, [map] throws too and the next [map] call will try to create the mapper again.
 */
internal class DeferredBackStackEntryMapper(
  create: () -> BackStackEntryMapper<Any>,
) : BackStackEntryMapper<Any>, UnknownEntryReasonSource {

  // Publication mode lets us avoid holding a lock while mapper creation calls the app's logger.
  private val mapper = lazy(mode = LazyThreadSafetyMode.PUBLICATION, initializer = create)

  override fun map(backStackEntry: Any): SentryBackStackEntry? = mapper.value.map(backStackEntry)

  /**
   * Returns this mapper's [UnknownEntryReason] reason if the mapper is an
   * [UnknownEntryReasonSource], and `null` otherwise.
   */
  override fun unknownEntryReason(backStackEntry: Any): UnknownEntryReason? =
    if (mapper.isInitialized()) {
      (mapper.value as? UnknownEntryReasonSource)?.unknownEntryReason(backStackEntry)
    } else {
      null
    }
}
