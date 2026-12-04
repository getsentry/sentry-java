package io.sentry.android.replay.capture

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.view.MotionEvent
import io.sentry.Breadcrumb
import io.sentry.DateUtils
import io.sentry.IScopes
import io.sentry.SentryLevel.ERROR
import io.sentry.SentryOptions
import io.sentry.SentryReplayEvent.ReplayType
import io.sentry.SentryReplayEvent.ReplayType.BUFFER
import io.sentry.SentryReplayEvent.ReplayType.SESSION
import io.sentry.android.replay.RecordingMetadata
import io.sentry.android.replay.ReplayCache
import io.sentry.android.replay.ReplayCache.Companion.SEGMENT_KEY_BIT_RATE
import io.sentry.android.replay.ReplayCache.Companion.SEGMENT_KEY_DIST
import io.sentry.android.replay.ReplayCache.Companion.SEGMENT_KEY_ENVIRONMENT
import io.sentry.android.replay.ReplayCache.Companion.SEGMENT_KEY_FLUSHED
import io.sentry.android.replay.ReplayCache.Companion.SEGMENT_KEY_FRAME_RATE
import io.sentry.android.replay.ReplayCache.Companion.SEGMENT_KEY_HEIGHT
import io.sentry.android.replay.ReplayCache.Companion.SEGMENT_KEY_ID
import io.sentry.android.replay.ReplayCache.Companion.SEGMENT_KEY_RELEASE
import io.sentry.android.replay.ReplayCache.Companion.SEGMENT_KEY_REPLAY_ID
import io.sentry.android.replay.ReplayCache.Companion.SEGMENT_KEY_REPLAY_SCREEN_AT_START
import io.sentry.android.replay.ReplayCache.Companion.SEGMENT_KEY_REPLAY_TYPE
import io.sentry.android.replay.ReplayCache.Companion.SEGMENT_KEY_SDK_NAME
import io.sentry.android.replay.ReplayCache.Companion.SEGMENT_KEY_SDK_VERSION
import io.sentry.android.replay.ReplayCache.Companion.SEGMENT_KEY_TIMESTAMP
import io.sentry.android.replay.ReplayCache.Companion.SEGMENT_KEY_WIDTH
import io.sentry.android.replay.ScreenshotRecorderConfig
import io.sentry.android.replay.capture.CaptureStrategy.Companion.createSegment
import io.sentry.android.replay.capture.CaptureStrategy.ReplaySegment
import io.sentry.android.replay.gestures.ReplayGestureConverter
import io.sentry.android.replay.util.ReplayRunnable
import io.sentry.protocol.SentryId
import io.sentry.rrweb.RRWebEvent
import io.sentry.time.AnchoredClock
import io.sentry.time.Deadline
import io.sentry.time.MonotonicTicker
import io.sentry.time.Stopwatch
import io.sentry.time.Timestamp
import io.sentry.transport.ICurrentDateProvider
import io.sentry.util.AutoClosableReentrantLock
import java.io.File
import java.util.Date
import java.util.Deque
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

@SuppressLint("UseRequiresApi")
@TargetApi(26)
internal abstract class BaseCaptureStrategy
@Suppress("LongParameterList")
constructor(
  private val options: SentryOptions,
  private val scopes: IScopes?,
  // TODO [v9]: Remove ICurrentDateProvider and anchor on options.epochClock (JAVA-827).
  dateProvider: ICurrentDateProvider,
  private val ticker: MonotonicTicker,
  protected val replayExecutor: ScheduledExecutorService,
  protected val persistingExecutor: ScheduledExecutorService,
  private val replayCacheProvider: ((replayId: SentryId) -> ReplayCache)? = null,
  /** The timeline of the recording this strategy takes over, if it continues one. */
  continuedTimeline: AnchoredClock? = null,
) : CaptureStrategy {
  internal companion object {
    private const val TAG = "CaptureStrategy"
    // https://github.com/getsentry/sentry-javascript/blob/30eb68fff5077211c30c61ba74625e66ab514870/packages/replay-internal/src/coreHandlers/handleAfterSendEvent.ts#L41
    private const val MAX_CONTEXT_VALUES = 100
  }

  protected val clock =
    ReplayClock(
      { Timestamp.ofEpochNanos(DateUtils.millisToNanos(dateProvider.currentTimeMillis)) },
      ticker,
      continuedTimeline,
    )

  /**
   * Screenshots arrive on more than one thread, so checking for a jump and restarting the clock
   * happen together, and two frames can't both follow one jump.
   */
  private val timelineLock = AutoClosableReentrantLock()

  /**
   * The timeline of the frames that the tasks on [replayExecutor] stored. It is the timeline of
   * [clock], except while the task of a frame that followed a jump is still queued. Only that task
   * changes it.
   */
  @Volatile
  protected var executorTimeline: AnchoredClock = clock.timeline
    private set

  private val gestureConverter = ReplayGestureConverter({ clock.nowMillis() }, ticker)

  protected val isTerminating = AtomicBoolean(false)
  protected var cache: ReplayCache? = null
  internal var recorderConfig: ScreenshotRecorderConfig? by
    persistableAtomicNullable(propertyName = "") { _, _, newValue ->
      if (newValue == null) {
        // recorderConfig is only nullable on init, but never after
        return@persistableAtomicNullable
      }
      cache?.persistSegmentValues(SEGMENT_KEY_HEIGHT, newValue.recordingHeight.toString())
      cache?.persistSegmentValues(SEGMENT_KEY_WIDTH, newValue.recordingWidth.toString())
      cache?.persistSegmentValues(SEGMENT_KEY_FRAME_RATE, newValue.frameRate.toString())
      cache?.persistSegmentValues(SEGMENT_KEY_BIT_RATE, newValue.bitRate.toString())
    }
  override var segmentTimestamp by
    persistableAtomicNullable<Date>(propertyName = SEGMENT_KEY_TIMESTAMP) { _, _, newValue ->
      cache?.persistSegmentValues(
        SEGMENT_KEY_TIMESTAMP,
        if (newValue == null) null else DateUtils.getTimestamp(newValue),
      )
    }
  /**
   * When the recording reaches its `sessionDuration` cap, or `null` while nothing is being
   * recorded. Only [SessionCaptureStrategy] enforces a cap; buffer mode records indefinitely.
   */
  @Volatile protected var replayDeadline: Deadline? = null
  private var recordingMetadata: RecordingMetadata? by
    persistableAtomicNullable(propertyName = "") { _, _, newValue ->
      persistMetadataValue(SEGMENT_KEY_RELEASE, newValue?.release)
      persistMetadataValue(SEGMENT_KEY_ENVIRONMENT, newValue?.environment)
      persistMetadataValue(SEGMENT_KEY_DIST, newValue?.dist)
      persistMetadataValue(SEGMENT_KEY_SDK_NAME, newValue?.sdkVersion?.name)
      persistMetadataValue(SEGMENT_KEY_SDK_VERSION, newValue?.sdkVersion?.version)
    }
  protected var screenAtStart by
    persistableAtomicNullable<String>(propertyName = SEGMENT_KEY_REPLAY_SCREEN_AT_START)
  override var currentReplayId: SentryId by
    persistableAtomic(initialValue = SentryId.EMPTY_ID, propertyName = SEGMENT_KEY_REPLAY_ID)
  override var currentSegment: Int by
    persistableAtomic(initialValue = -1, propertyName = SEGMENT_KEY_ID)
  override val replayCacheDir: File?
    get() = cache?.replayCacheDir

  override var replayType by persistableAtomic<ReplayType>(propertyName = SEGMENT_KEY_REPLAY_TYPE)
  // Tracks whether the buffer was flushed (segments sent to server). Used by fromDisk()
  // to decide whether to normalize the segment ID to 0 on crash recovery: if never flushed,
  // no segments reached the server, so the recovered segment must be 0.
  override var isFlushed: Boolean by
    persistableAtomic(initialValue = false, propertyName = SEGMENT_KEY_FLUSHED)

  protected val currentEvents: Deque<RRWebEvent> = ConcurrentLinkedDeque()
  private val replayContextLock = Any()
  private val currentTraceIds: MutableSet<String> = linkedSetOf()
  private val currentSegmentNames: MutableSet<String> = linkedSetOf()

  override fun start(segmentId: Int, replayId: SentryId, replayType: ReplayType?) {
    cache = replayCacheProvider?.invoke(replayId) ?: ReplayCache(options, replayId)

    this.currentReplayId = replayId
    this.currentSegment = segmentId
    this.replayType = replayType ?: (if (this is SessionCaptureStrategy) SESSION else BUFFER)

    segmentTimestamp = DateUtils.getDateTime(clock.nowMillis())
    replayDeadline = Deadline.after(ticker, options.sessionReplay.sessionDuration, MILLISECONDS)
    // the same values MainEventProcessor applies to current-run segments
    recordingMetadata =
      RecordingMetadata(
        release = options.release,
        environment = options.environment,
        dist = options.dist,
        sdkVersion = options.sessionReplay.sdkVersion ?: options.sdkVersion,
      )
  }

  private fun persistMetadataValue(key: String, value: String?) {
    // the segment file stores one key=value per line, so values with line breaks can't be stored
    cache?.persistSegmentValues(key, value?.takeIf { '\n' !in it && '\r' !in it })
  }

  override fun resume() {
    // only frames follow a jump, so the first frame after a jump while paused does
    val resumedAt = RequestTime()
    // Keep the timeline update behind queued frames and pause/flush segment creation.
    replayExecutor.submit(
      ReplayRunnable("$TAG.resume") {
        segmentTimestamp = DateUtils.getDateTime(resumedAt.millis())
      },
    )
  }

  override fun pause() = Unit

  override fun stop() {
    // Keep cleanup behind queued frames; a later start uses a new capture strategy instance.
    replayExecutor.submit(
      ReplayRunnable("$TAG.stop") {
        cache?.close()
        replayDeadline = null
        segmentTimestamp = null
        currentReplayId = SentryId.EMPTY_ID
      },
    )
  }

  protected fun createSegmentInternal(
    duration: Long,
    currentSegmentTimestamp: Date,
    replayId: SentryId,
    segmentId: Int,
    height: Int,
    width: Int,
    frameRate: Int,
    bitRate: Int,
    replayType: ReplayType = this.replayType,
    cache: ReplayCache? = this.cache,
    screenAtStart: String? = this.screenAtStart,
    breadcrumbs: List<Breadcrumb>? = null,
    events: Deque<RRWebEvent> = this.currentEvents,
    videoFile: File? = null,
  ): ReplaySegment {
    val (traceIds, segmentNames) =
      synchronized(replayContextLock) {
        val context = currentTraceIds.toList() to currentSegmentNames.toList()
        currentTraceIds.clear()
        currentSegmentNames.clear()
        context
      }
    return createSegment(
      scopes,
      options,
      duration,
      currentSegmentTimestamp,
      replayId,
      segmentId,
      height,
      width,
      replayType,
      cache,
      frameRate,
      bitRate,
      screenAtStart,
      breadcrumbs,
      events,
      traceIds,
      segmentNames,
      videoFile,
    )
  }

  override fun onConfigurationChanged(recorderConfig: ScreenshotRecorderConfig) {
    this.recorderConfig = recorderConfig
  }

  /**
   * Stamps a frame captured now. If the wall clock jumped since the previous frame, the recording
   * first moves onto a new timeline anchored on it, unless the jump is forward by more than
   * [maxForwardJumpMillis].
   */
  protected fun stampFrame(maxForwardJumpMillis: Long = Long.MAX_VALUE): StampedFrame =
    timelineLock.acquire().use {
      val jumpMillis = clock.wallClockJumpMillis()
      when {
        jumpMillis == 0L -> StampedFrame(clock.nowMillis())
        jumpMillis > maxForwardJumpMillis -> StampedFrame(clock.nowMillis(), jumpedTooFar = true)
        else -> {
          val oldTimelineEnd = clock.nowMillis()
          val jump = TimelineJump(oldTimelineEnd, clock.restart())
          StampedFrame(jump.newTimelineStart, jump)
        }
      }
    }

  /**
   * Called from the task of the frame that followed [jump], before the frame is stored. The frames
   * and touch events left from the old timeline would land in the wrong place on the new one, so
   * they are dropped.
   */
  protected fun dropOldTimeline(jump: TimelineJump) {
    cache?.rotate(until = Long.MAX_VALUE)
    currentEvents.clear()
    executorTimeline = jump.newTimeline
  }

  override fun onTouchEvent(event: MotionEvent) {
    recorderConfig?.let { config ->
      val rrwebEvents = gestureConverter.convert(event, config)
      if (rrwebEvents != null) {
        currentEvents += rrwebEvents
      }
    }
  }

  override fun registerTraceId(traceId: SentryId) {
    if (traceId != SentryId.EMPTY_ID) {
      synchronized(replayContextLock) {
        if (currentTraceIds.size < MAX_CONTEXT_VALUES) {
          currentTraceIds.add(traceId.toString())
        }
      }
    }
  }

  override fun registerSegmentName(segmentName: String) {
    if (segmentName.isNotEmpty()) {
      synchronized(replayContextLock) {
        if (currentSegmentNames.size < MAX_CONTEXT_VALUES) {
          currentSegmentNames.add(segmentName)
        }
      }
    }
  }

  protected class StampedFrame(
    val timestamp: Long,
    /** Set when the recording moved onto a new timeline at this frame. */
    val jump: TimelineJump? = null,
    /** The wall clock jumped forward too far to follow, so the frame stayed on the old timeline. */
    val jumpedTooFar: Boolean = false,
  )

  /** Where the old timeline ended, and the timeline the recording moved onto. */
  protected class TimelineJump(val oldTimelineEnd: Long, val newTimeline: AnchoredClock) {
    val newTimelineStart: Long = newTimeline.startTime().epochMillis
  }

  /**
   * The time of a request, read in its task on [executorTimeline], the timeline of the frames the
   * task finds, minus the time the task waited in the queue. So a busy executor doesn't stretch the
   * segment, and a request that raced a wall-clock jump doesn't mix two timelines.
   */
  protected inner class RequestTime {
    private val waited = Stopwatch.started(ticker)

    /** Called from the request's task. */
    fun millis(): Long = executorTimeline.nowMillis() - waited.elapsed(MILLISECONDS)
  }

  private inline fun <T> persistableAtomicNullable(
    initialValue: T? = null,
    propertyName: String,
    crossinline onChange: (propertyName: String?, oldValue: T?, newValue: T?) -> Unit =
      { _, _, newValue ->
        cache?.persistSegmentValues(propertyName, newValue?.toString())
      },
  ): ReadWriteProperty<Any?, T?> =
    object : ReadWriteProperty<Any?, T?> {
      private val value = AtomicReference(initialValue)

      private fun runInBackground(task: () -> Unit) {
        if (options.threadChecker.isMainThread) {
          persistingExecutor.submit(ReplayRunnable("$TAG.runInBackground") { task() })
        } else {
          try {
            task()
          } catch (e: Throwable) {
            options.logger.log(ERROR, "Failed to execute task $TAG.runInBackground", e)
          }
        }
      }

      override fun getValue(thisRef: Any?, property: KProperty<*>): T? = value.get()

      override fun setValue(thisRef: Any?, property: KProperty<*>, value: T?) {
        val oldValue = this.value.getAndSet(value)
        if (oldValue != value) {
          runInBackground { onChange(propertyName, oldValue, value) }
        }
      }
    }

  private inline fun <T> persistableAtomic(
    initialValue: T? = null,
    propertyName: String,
    crossinline onChange: (propertyName: String?, oldValue: T?, newValue: T?) -> Unit =
      { _, _, newValue ->
        cache?.persistSegmentValues(propertyName, newValue.toString())
      },
  ): ReadWriteProperty<Any?, T> =
    persistableAtomicNullable<T>(initialValue, propertyName, onChange) as ReadWriteProperty<Any?, T>
}
