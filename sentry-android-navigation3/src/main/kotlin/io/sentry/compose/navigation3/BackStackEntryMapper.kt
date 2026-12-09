package io.sentry.compose.navigation3

import io.sentry.compose.navigation3.internal.backstack.BuiltInBackStackEntryMappers
import io.sentry.compose.navigation3.internal.contract.UnknownEntryReason
import org.jetbrains.annotations.ApiStatus

/**
 * Maps a back stack entry to a displayable name and optional diagnostic arguments.
 *
 * See [SerialName] and [SerialNameAndProperties] for out-of-the-box mappers, or else provide your
 * own. You can fall back to one or more of the built-in mappers for any entries you don't need to
 * handle yourself:
 * ```kotlin
 * val mapper = BackStackEntryMapper<Any> { entry ->
 *   when (entry) {
 *     // Explicitly handle any entries with sensitive info or that you otherwise
 *     // want to special-case.
 *     is Cart -> SentryBackStackEntry(
 *       name = Cart.serializer().descriptor.serialName,
 *       arguments = mapOf("cartId" to entry.cartId),
 *     )
 *
 *     // Consider falling back to a built-in mapper for the rest.
 *     else -> BackStackEntryMapper.SerialNameAndProperties.map(entry)
 *   }
 * }
 * ```
 *
 * **Privacy / PII**
 *
 * Host apps are responsible for filtering their own arguments whether they use custom or built-in
 * mappers, including removing any sensitive or personal information. Only return names and
 * arguments that are known to be safe or have been pre-scrubbed.
 *
 * In particular, the `dataCollection` options and `sendDefaultPii` are ***not*** applicable to the
 * values returned by any `BackStackEntryMapper`, and the built-in mappers filter only a limited set
 * of secrets (see the `SerialNameAndProperties` documentation for more details).
 *
 * **Performance**
 *
 * Mappers are invoked synchronously from [SentryNavEffect] on the same apply thread that runs the
 * effect. Avoid non-performant mappings.
 *
 * **Choosing appropriate names**
 *
 * If you use a custom mapper, return stable, low-cardinality names (e.g., `Home`, `DetailScreen`,
 * etc.) that don't depend on object identity, argument values, or runtime class-name preservation.
 *
 * In particular, avoid `::class.simpleName`, as R8 obfuscates class names and may associate them
 * with different symbols across builds.
 *
 * **Names fall back to "/unknown"**
 *
 * If [map] throws a non-fatal error, returns `null`, or returns a blank
 * [name][SentryBackStackEntry.name], Sentry records the destination as "/unknown". (Fatal errors,
 * such as [OutOfMemoryError] or [LinkageError], are propagated rather than being caught.)
 *
 * Each "/unknown" entry records an `unknown_entry_reason` describing why it couldn't be named
 * (e.g., `"mapping_failed"` if [map] threw).
 *
 * An "/unknown" entry signals that name extraction needs to be fixed while avoiding misleading gaps
 * in nav state. For instance, if a user navigates from /home -> /detail -> /settings, but the
 * mapper for /detail throws, the back stack record will be /home -> /unknown -> /settings rather
 * than /home -> /settings.
 *
 * **Choosing appropriate arguments**
 *
 * Argument values may be any of the following scalar types:
 *
 * - [String]
 * - [CharSequence]
 * - [Char]
 * - [Boolean]
 * - any [Number] (`NaN` and infinite values are sent as the strings `"NaN"`, `"Infinity"`, and
 *   `"-Infinity"`)
 * - enums (via [Enum.name])
 * - `null`
 *
 * Or any of the following container types:
 *
 * - primitive arrays
 * - [Array]s
 * - [Collection]s
 * - [Map]s
 *
 * Containers may be nested, but they must bottom out in supported scalar types.
 *
 * **Unsupported arguments types are stringified or dropped**
 *
 * All non-supported argument types are stringified via `toString()`.
 *
 * No arguments are recorded for a back stack entry if [map] throws or returns `null`.
 *
 * The SDK also drops an entry's arguments if they are:
 *
 * - cyclic,
 * - too deeply nested,
 * - too large, or
 * - contain a map with two keys stringified the same way (e.g., `1` and `"1"`).
 *
 * In that case, it records why under `dropped_by_sentry` in the entry's arguments (e.g.,
 * `"max_argument_count_exceeded"`).
 */
@ApiStatus.Experimental
public fun interface BackStackEntryMapper<in T : Any> {

  public fun map(backStackEntry: T): SentryBackStackEntry?

  public companion object {

    /**
     * A convenience [BackStackEntryMapper] for apps that use kotlinx.serialization and only need to
     * track the [serial names][kotlinx.serialization.descriptors.SerialDescriptor.serialName] of
     * their back stack entries.
     *
     * For instance, given:
     * ```
     * @Serializable
     * @SerialName("ProductDetailScreen")
     * data class ProductDetail(val productId: String) : NavKey
     * ```
     *
     * this mapper returns `"ProductDetailScreen"` for `ProductDetail(productId = "zyx987")` but
     * omits the destination's properties (`productId`). (To also record properties as Sentry
     * arguments, see [SerialNameAndProperties].)
     *
     * **Name == SerialDescriptor.serialName**
     *
     * Each back stack entry is named after its
     * [`SerialDescriptor.serialName`][kotlinx.serialization.descriptors.SerialDescriptor.serialName],
     * i.e.:
     *
     * - the entry's `@SerialName` if it has one; or else
     * - the entry's fully qualified class name (e.g., "com.example.Home").
     *
     * **Sharing names**
     *
     * Entries will share a Sentry name if their serializers have the same serial name. In
     * particular:
     *
     * - All constants of an enum share the enum class's serial name, regardless of any
     *   `@SerialName` on the constants. (A constant's `@SerialName` only changes how
     *   [SerialNameAndProperties] records it as an argument.)
     *
     * - Classes that share a custom serializer (`@Serializable(with = ...)`) share its descriptor's
     *   serial name, regardless of any `@SerialName` on the classes.
     *
     * To tell such entries apart, define a custom [BackStackEntryMapper], e.g., one that names enum
     * constants after [Enum.name].
     *
     * **Unknown names**
     *
     * This mapper throws an [UnknownEntryException] for any entry it can't map to a Sentry name,
     * e.g., back stack entries that lack a `@Serializable` annotation, are generic, or whose
     * serializers can't be found or used.
     *
     * [SentryNavEffect] catches those exceptions and records an "/unknown" name and
     * `unknown_entry_reason` for each entry that couldn't be mapped. Custom mappers that delegate
     * to this mapper and are passed to `SentryNavEffect` should therefore avoid swallowing any of
     * this mapper's exceptions, as doing so would drop the underlying `unknown_entry_reason`s.
     *
     * Code that calls [map] outside a mapper passed to `SentryNavEffect` must catch the exception.
     *
     * With SDK debugging enabled, the first unnamed entry of each entry type also logs a warning.
     *
     * See the discussion of
     * [Unknown Destination Names](https://docs.sentry.io/platforms/android/integrations/navigation/#unknown-destination-names)
     * in the Sentry Android Navigation docs for more details.
     */
    public val SerialName: BackStackEntryMapper<Any>
      get() = BuiltInBackStackEntryMappers.serialName

    /**
     * Like [SerialName], but also returns the properties of each back stack entry, if any, as
     * Sentry arguments. (Note: Properties may contain PII or other sensitive information; see below
     * for details about how to filter sensitive properties so they aren't sent to Sentry.)
     *
     * For instance, given:
     * ```
     * @Serializable
     * @SerialName("ProductDetailScreen")
     * data class ProductDetail(val userId: String, val productId: String) : NavKey
     * ```
     *
     * this mapper returns `"ProductDetailScreen"` for `ProductDetail(userId = "123abc", productId =
     * "zyx987")`, along with these arguments:
     * ```json
     * {
     *   "userId": "123abc",
     *   "productId": "zyx987"
     * }
     * ```
     *
     * Entry names follow the rules for [SerialName], including throwing an [UnknownEntryException]
     * for any entry that can't be mapped to a Sentry name.
     *
     * Entries that can't be named are recorded as "/unknown" without arguments, as their inability
     * to be named means they have no usable serializer. The argument limits described in
     * [BackStackEntryMapper] apply.
     *
     * **Privacy / PII**
     *
     * ***Warning!*** This mapper returns every property that each back stack entry's serializer
     * encodes, which may include private data and PII. Properties the serializer doesn't encode
     * (e.g., `@Transient` ones) aren't returned. Apart from the limited filtering of secrets
     * described below, properties are sent as-is.
     *
     * If an entry contains data that shouldn't be sent to Sentry, either filter that property out
     * of this mapper's arguments, or use a custom [BackStackEntryMapper] that special-cases the
     * entry and falls back to this mapper (or [SerialName]) for the rest. See
     * [Choosing Which Arguments to Send](https://docs.sentry.io/platforms/android/integrations/navigation/#choosing-which-arguments-to-send)
     * for examples.
     *
     * **Limited filtering of secrets**
     *
     * If a property's
     * [serial name](https://kotlinlang.org/api/kotlinx.serialization/kotlinx-serialization-core/kotlinx.serialization.descriptors/-serial-descriptor/serial-name.html)
     * or map key contains a term from
     * [Sentry's sensitive denylist](https://develop.sentry.dev/sdk/foundations/client/data-collection/#sensitive-denylist)
     * (ignoring case), then its value will be replaced with `"[Filtered]"`. Note that the denylist
     * is meant to filter secrets; it does ***not*** filter all PII. See
     * [Choosing Which Arguments to Send](https://docs.sentry.io/platforms/android/integrations/navigation/#choosing-which-arguments-to-send)
     * for more details.
     *
     * **Argument encoding failures**
     *
     * Argument encoding failures preserve the entry's name and replace its arguments with a drop
     * reason, e.g., `{"dropped_by_sentry": "encoding_failed"}`. With `debug` enabled, the first
     * failure of each kind for each entry type also logs a warning.
     */
    public val SerialNameAndProperties: BackStackEntryMapper<Any>
      get() = BuiltInBackStackEntryMappers.serialNameAndProperties
  }
}

/** Info about a given back stack entry, suitable for display in Sentry. */
@ApiStatus.Experimental
public class SentryBackStackEntry(
  /**
   * A host-app defined name for a given back stack entry.
   *
   * Sentry interprets the name as a navigation destination. For instance, the following
   * `SentryBackStackEntry` instances:
   * ```kotlin
   * SentryBackStackEntry(name = "Home")
   * SentryBackStackEntry(name = "ProductDetail", arguments = mapOf("product_id" to 1234))
   * ```
   *
   * will produce a breadcrumb like this:
   * ```json
   * {
   *   "from": "/Home",
   *   "to": "/ProductDetail",
   *   "to_arguments": {
   *     "product_id": 1234
   *   }
   * }
   * ```
   *
   * Note that the Sentry SDK normalizes `name` to include a "/" prefix.
   */
  public val name: String,
  /**
   * Arguments from a given back stack entry, as selected by the host app.
   *
   * Useful for capturing any properties in the back stack key that have diagnostic value.
   *
   * Sentry treats these as metadata to be displayed alongside [name] in appropriate contexts. (See
   * the `name` KDoc for an example.)
   */
  public val arguments: Map<String, Any?>? = null,
) {

  override fun equals(other: Any?): Boolean =
    this === other ||
      (other is SentryBackStackEntry && name == other.name && arguments == other.arguments)

  override fun hashCode(): Int = 31 * name.hashCode() + (arguments?.hashCode() ?: 0)

  /** Omits arguments because they may contain sensitive host-app data. */
  override fun toString(): String = "SentryBackStackEntry(name=$name)"
}

/**
 * An exception indicating that a back stack entry couldn't be given a Sentry name.
 *
 * It has no stack trace, as it reports an expected (if anomalous) outcome rather than a bug.
 */
@ApiStatus.Experimental
public class UnknownEntryException internal constructor(internal val reason: UnknownEntryReason) :
  RuntimeException(
    "A Nav3 back stack entry couldn't be named (${reason.serializedValue}).",
  ) {

  override fun fillInStackTrace(): Throwable = this
}
