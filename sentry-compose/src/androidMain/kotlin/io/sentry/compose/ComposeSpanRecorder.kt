package io.sentry.compose

import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableStateOf
import io.sentry.ISpan
import io.sentry.SentryDate
import io.sentry.SentryLongDate
import io.sentry.time.AnchoredClock
import java.lang.ref.WeakReference
import org.jetbrains.annotations.ApiStatus

@ApiStatus.Internal
public val LocalComposeSpanRecorder: ProvidableCompositionLocal<ComposeSpanRecorder?> =
  compositionLocalOf<ComposeSpanRecorder?> { null }

/** Buffers a bounded number of Compose measurements until their owner is known. UI thread only. */
@ApiStatus.Internal
public class ComposeSpanRecorder(private val clock: AnchoredClock) {
  public val startTimestamp: SentryDate?
    get() = pending?.let { SentryLongDate(clock.startTime().epochNanos()) }

  private var discarded = false
  private val replacement = mutableStateOf<Any?>(null)
  internal val recordingIdentity: Any
    get() = replacement.value ?: this

  internal fun now(): SentryDate = SentryLongDate(clock.now().epochNanos())

  private class Measurement(val start: SentryDate, val emit: (ISpan) -> Unit)

  private var pending: MutableList<Measurement>? = mutableListOf()
  private var owner: WeakReference<ISpan>? = null

  public val acceptsMeasurements: Boolean
    get() = pending != null || owner?.get()?.isFinished == false

  public fun record(start: SentryDate, emit: (ISpan) -> Unit) {
    val measurements = pending
    if (measurements != null) {
      if (measurements.size < MAX_PENDING_MEASUREMENTS) {
        measurements.add(Measurement(start, emit))
      }
    } else {
      owner?.get()?.takeUnless { it.isFinished }?.let(emit)
    }
  }

  public fun attach(span: ISpan) {
    if (discarded) return
    val measurements = pending
    pending = null
    owner = WeakReference(span)
    if (measurements != null) {
      measurements.sortedBy { it.start }.forEach { it.emit(span) }
    } else {
      replacement.value = Any()
    }
  }

  public fun discard() {
    discarded = true
    pending = null
    owner = null
  }
}

private const val MAX_PENDING_MEASUREMENTS = 128
