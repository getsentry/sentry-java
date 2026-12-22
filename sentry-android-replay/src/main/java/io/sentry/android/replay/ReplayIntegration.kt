package io.sentry.android.replay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.view.MotionEvent
import io.sentry.Breadcrumb
import io.sentry.DataCategory.All
import io.sentry.DataCategory.Replay
import io.sentry.DateUtils
import io.sentry.Hint
import io.sentry.HybridSdkApi
import io.sentry.IConnectionStatusProvider.ConnectionStatus
import io.sentry.IConnectionStatusProvider.ConnectionStatus.DISCONNECTED
import io.sentry.IConnectionStatusProvider.IConnectionStatusObserver
import io.sentry.IScopes
import io.sentry.ISentryExecutorService
import io.sentry.NoOpReplayBreadcrumbConverter
import io.sentry.ReplayBreadcrumbConverter
import io.sentry.ReplayController
import io.sentry.SentryIntegrationPackageStorage
import io.sentry.SentryLevel.DEBUG
import io.sentry.SentryLevel.ERROR
import io.sentry.SentryLevel.INFO
import io.sentry.SentryLevel.WARNING
import io.sentry.SentryOptions
import io.sentry.SentryReplayEvent
import io.sentry.TypeCheckHint
import io.sentry.android.replay.ReplayLifecycleState.CLOSED
import io.sentry.android.replay.ReplayLifecycleState.PAUSED
import io.sentry.android.replay.ReplayLifecycleState.RESUMED
import io.sentry.android.replay.ReplayLifecycleState.STARTED
import io.sentry.android.replay.ReplayLifecycleState.STOPPED
import io.sentry.android.replay.capture.BufferCaptureStrategy
import io.sentry.android.replay.capture.CaptureStrategy
import io.sentry.android.replay.capture.CaptureStrategy.ReplaySegment
import io.sentry.android.replay.capture.SessionCaptureStrategy
import io.sentry.android.replay.gestures.GestureRecorder
import io.sentry.android.replay.gestures.TouchRecorderCallback
import io.sentry.android.replay.util.MainLooperHandler
import io.sentry.android.replay.util.ReplayExecutorService
import io.sentry.android.replay.util.ReplayRunnable
import io.sentry.android.replay.util.appContext
import io.sentry.android.replay.util.sample
import io.sentry.android.replay.util.submitSafely
import io.sentry.cache.PersistingOptionsObserver
import io.sentry.cache.PersistingOptionsObserver.DIST_FILENAME
import io.sentry.cache.PersistingOptionsObserver.ENVIRONMENT_FILENAME
import io.sentry.cache.PersistingOptionsObserver.RELEASE_FILENAME
import io.sentry.cache.PersistingScopeObserver.BREADCRUMBS_FILENAME
import io.sentry.cache.PersistingScopeObserver.REPLAY_FILENAME
import io.sentry.hints.Backfillable
import io.sentry.internal.InternalIntegration
import io.sentry.internal.InternalServices
import io.sentry.internal.LegacyOptionsBridge
import io.sentry.protocol.SentryId
import io.sentry.time.EpochClock
import io.sentry.time.MonotonicTicker
import io.sentry.time.Timestamp
import io.sentry.transport.ICurrentDateProvider
import io.sentry.transport.RateLimiter
import io.sentry.transport.RateLimiter.IRateLimitObserver
import io.sentry.util.FileUtils
import io.sentry.util.HintUtils
import io.sentry.util.IntegrationUtils.addIntegrationToSdkVersion
import io.sentry.vendor.curtains.OnRootViewsChangedListener
import io.sentry.vendor.curtains.RootViewsSpy
import io.sentry.vendor.pcg.Random
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.util.Date
import java.util.LinkedList
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.jetbrains.annotations.ApiStatus

@ApiStatus.Internal
@HybridSdkApi
public class ReplayIntegration
private constructor(
  private val context: Context,
  /** Null reads the wall clock from [InternalServices.getEpochClock] once registered. */
  private val injectedEpochClock: EpochClock?,
  private val recorderProvider: (() -> Recorder)?,
  private val replayCacheProvider: ((replayId: SentryId) -> ReplayCache)?,
) :
  InternalIntegration,
  Closeable,
  ScreenshotRecorderCallback,
  TouchRecorderCallback,
  ReplayController,
  IConnectionStatusObserver,
  IRateLimitObserver,
  WindowCallback {
  private companion object {
    init {
      SentryIntegrationPackageStorage.getInstance()
        .addPackage("maven:io.sentry:sentry-android-replay", BuildConfig.VERSION_NAME)
    }

    // Replays recorded by this process. Their folders hold segment videos the transport may still
    // read after the replay stopped, so the startup cleanup of previous replays must keep them.
    // Shared across instances, because a second SDK init registers a new ReplayIntegration.
    val replayIdsOfThisProcess = CopyOnWriteArraySet<String>()

    private const val RGBA_BYTES_PER_PIXEL = 4
  }

  // Each public constructor takes a different number of parameters, so a null argument can't
  // match two of them.
  @HybridSdkApi public constructor(context: Context) : this(context.appContext(), null, null, null)

  @HybridSdkApi
  public constructor(
    context: Context,
    recorderProvider: (() -> Recorder)?,
    replayCacheProvider: ((replayId: SentryId) -> ReplayCache)?,
  ) : this(context.appContext(), null, recorderProvider, replayCacheProvider)

  @Deprecated(
    "The integration takes the wall clock from the SDK when it is registered.",
    ReplaceWith("ReplayIntegration(context)"),
  )
  public constructor(
    context: Context,
    dateProvider: ICurrentDateProvider,
  ) : this(context.appContext(), dateProvider.toEpochClock(), null, null)

  @HybridSdkApi
  @Deprecated(
    "The integration takes the wall clock from the SDK when it is registered.",
    ReplaceWith("ReplayIntegration(context, recorderProvider, replayCacheProvider)"),
  )
  public constructor(
    context: Context,
    dateProvider: ICurrentDateProvider,
    recorderProvider: (() -> Recorder)? = null,
    replayCacheProvider: ((replayId: SentryId) -> ReplayCache)? = null,
  ) : this(context, dateProvider.toEpochClock(), recorderProvider, replayCacheProvider)

  internal constructor(
    context: Context,
    epochClock: EpochClock?,
    recorderProvider: (() -> Recorder)?,
    replayCacheProvider: ((replayId: SentryId) -> ReplayCache)?,
    replayCaptureStrategyProvider: ((isFullSession: Boolean) -> CaptureStrategy)? = null,
    mainLooperHandler: MainLooperHandler? = null,
    gestureRecorderProvider: (() -> GestureRecorder)? = null,
  ) : this(context.appContext(), epochClock, recorderProvider, replayCacheProvider) {
    this.replayCaptureStrategyProvider = replayCaptureStrategyProvider
    this.mainLooperHandler = mainLooperHandler ?: MainLooperHandler()
    this.gestureRecorderProvider = gestureRecorderProvider
  }

  private var lastKnownConnectionStatus: ConnectionStatus = ConnectionStatus.UNKNOWN
  @Volatile private var debugMaskingEnabled: Boolean = false
  private lateinit var options: SentryOptions
  private lateinit var epochClock: EpochClock
  private lateinit var monotonicTicker: MonotonicTicker
  private var scopes: IScopes? = null
  @Volatile private var recorder: Recorder? = null
  private var windowSizeTracker: WindowSizeTracker? = null
  private var frameBitmap: Bitmap? = null
  private var gestureRecorder: GestureRecorder? = null
  private val random = ThreadLocal<Random>()
  internal val rootViewsSpy by lazy { RootViewsSpy.install() }
  internal val lazyReplayExecutor = lazy {
    val delegate = Executors.newSingleThreadScheduledExecutor(ReplayExecutorServiceThreadFactory())
    ReplayExecutorService(delegate, options)
  }
  internal val replayExecutor by lazyReplayExecutor
  internal val lazyPersistingExecutor = lazy {
    val delegate =
      Executors.newSingleThreadScheduledExecutor(ReplayPersistingExecutorServiceThreadFactory())
    ReplayExecutorService(delegate, options)
  }
  internal val persistingExecutor by lazyPersistingExecutor

  internal val isEnabled = AtomicBoolean(false)
  internal var isManualPause = false
  // Not reset by start()/stop(), only resumeTouchTracking() clears it, so touches cannot leak
  // by accident. Set directly instead of enqueueOnMainThread like lifecycle commands: it does not
  // touch ReplayState, so ordering does not matter, and a queued set could let already-pending
  // touch events through.
  @Volatile private var isTouchTrackingPaused = false
  public val replayCacheDir: File?
    get() = state.get().captureStrategy?.replayCacheDir

  private var replayBreadcrumbConverter: ReplayBreadcrumbConverter =
    NoOpReplayBreadcrumbConverter.getInstance()
  private var replayCaptureStrategyProvider: ((isFullSession: Boolean) -> CaptureStrategy)? = null
  private var mainLooperHandler: MainLooperHandler = MainLooperHandler()
  private var gestureRecorderProvider: (() -> GestureRecorder)? = null
  private val state = AtomicReference(ReplayState())

  /**
   * Sets the [Recorder] that captures frames in place of the replay's own one, which draws the
   * app's views. It takes effect when this integration registers, so it must be set before, e.g. in
   * the options configuration callback of `SentryAndroid.init`; a later call is ignored. The
   * recorder hands its frames to this integration's [onScreenshotRecorded] overloads, in the size
   * [Recorder.onConfigurationChanged] gives it. While
   * [io.sentry.SentryReplayOptions.isTrackConfiguration] is on (the default), the replay works out
   * that size from the app's window, as it does for its own recorder. With it off, nothing sizes
   * the recorder until [onConfigurationChanged] is called.
   */
  @ApiStatus.Internal
  @HybridSdkApi
  public fun setRecorder(recorder: Recorder?) {
    if (isEnabled.get()) {
      options.logger.log(
        WARNING,
        "Session replay ignored setRecorder, which must be called before the replay registers",
      )
      return
    }
    this.recorder = recorder
  }

  @Deprecated(
    "The SDK registers this integration with its internal services; " +
      "registering it without them will stop working in 9.0.",
  )
  override fun register(scopes: IScopes, options: SentryOptions) {
    register(scopes, options, LegacyOptionsBridge.servicesOf(options))
  }

  override fun register(scopes: IScopes, options: SentryOptions, services: InternalServices) {
    this.options = options
    this.epochClock = injectedEpochClock ?: services.epochClock
    this.monotonicTicker = services.monotonicTicker

    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
      options.logger.log(INFO, "Session replay is only supported on API 26 and above")
      return
    }

    this.scopes = scopes
    recorder =
      recorderProvider?.invoke()
        ?: recorder
        ?: WindowRecorder(options, this, this, mainLooperHandler, replayExecutor)
    windowSizeTracker =
      if (recorder is OnRootViewsChangedListener || !options.sessionReplay.isTrackConfiguration) {
        null
      } else {
        WindowSizeTracker(options, this)
      }
    gestureRecorder = gestureRecorderProvider?.invoke() ?: GestureRecorder(options, this)
    isEnabled.set(true)

    options.connectionStatusProvider.addConnectionStatusObserver(this)
    scopes.rateLimiter?.addRateLimitObserver(this)

    addIntegrationToSdkVersion("Replay")

    finalizePreviousReplay(services.executorService)
  }

  override fun isRecording(): Boolean = state.get().isRecording

  override fun start() {
    enqueueOnMainThread { startInternal(isFullSession = true) }
  }

  override fun startBuffering() {
    enqueueOnMainThread { startInternal(isFullSession = false) }
  }

  override fun onAppForegrounded(startNewSession: Boolean) {
    enqueueOnMainThread {
      if (!isEnabled.get()) {
        return@enqueueOnMainThread
      }
      if (startNewSession) {
        val wasManuallyPaused = isManualPause
        stopInternal()
        val isFullSession = sample(options.sessionReplay.sessionSampleRate)
        if (!isFullSession && !options.sessionReplay.isSessionReplayForErrorsEnabled) {
          options.logger.log(
            INFO,
            "Session replay is not started, full session was not sampled and onErrorSampleRate is not specified",
          )
        } else {
          startInternal(isFullSession)
        }
        isManualPause = wasManuallyPaused
        if (wasManuallyPaused) {
          pauseInternal()
        }
      }
      resumeInternal()
    }
  }

  override fun onAppBackgrounded() {
    enqueueOnMainThread { pauseInternal() }
  }

  override fun onAppSessionEnded() {
    enqueueOnMainThread { stopInternal(resetManualPause = false) }
  }

  private fun startInternal(isFullSession: Boolean) {
    if (!isEnabled.get()) {
      return
    }

    val current = state.get()
    if (!current.lifecycleState.isAllowed(STARTED)) {
      options.logger.log(
        DEBUG,
        "Session replay is already being recorded, not starting a new one",
      )
      return
    }

    isManualPause = false
    val strategy =
      replayCaptureStrategyProvider?.invoke(isFullSession)
        ?: if (isFullSession) {
          SessionCaptureStrategy(
            options,
            scopes,
            epochClock,
            monotonicTicker,
            replayExecutor,
            persistingExecutor,
            replayCacheProvider,
          )
        } else {
          BufferCaptureStrategy(
            options,
            scopes,
            epochClock,
            monotonicTicker,
            replayExecutor,
            persistingExecutor,
            replayCacheProvider,
          )
        }
    recorder?.start()
    strategy.start()
    val replayId: SentryId? = strategy.currentReplayId
    if (replayId != null && replayId != SentryId.EMPTY_ID) {
      replayIdsOfThisProcess += replayId.toString()
    }
    state.set(
      ReplayState(
        generation = current.generation + 1,
        lifecycleState = STARTED,
        replayId = replayId ?: SentryId.EMPTY_ID,
        captureStrategy = strategy,
      ),
    )

    registerRootViewListeners()
  }

  override fun resume() {
    enqueueOnMainThread {
      isManualPause = false
      resumeInternal()
    }
  }

  private fun resumeInternal() {
    val current = state.get()
    if (!isEnabled.get() || !current.lifecycleState.isAllowed(RESUMED)) {
      return
    }

    if (
      isManualPause ||
        lastKnownConnectionStatus == DISCONNECTED ||
        scopes?.rateLimiter?.isActiveForCategory(All) == true ||
        scopes?.rateLimiter?.isActiveForCategory(Replay) == true
    ) {
      return
    }

    current.captureStrategy?.resume()
    recorder?.resume()
    state.set(current.copy(lifecycleState = RESUMED))
  }

  override fun captureReplay(isTerminating: Boolean?): SentryId {
    val current = state.get()
    if (!isEnabled.get() || !current.isRecording) {
      return SentryId.EMPTY_ID
    }

    if (current.replayId == SentryId.EMPTY_ID) {
      options.logger.log(DEBUG, "Replay id is not set, not capturing for event")
      return SentryId.EMPTY_ID
    }

    if (current.isBuffering && !sample(options.sessionReplay.onErrorSampleRate)) {
      options.logger.log(
        INFO,
        "Replay wasn't sampled by onErrorSampleRate, not capturing for event",
      )
      return SentryId.EMPTY_ID
    }

    // Set it synchronously so the event that triggered the flush picks it up before conversion.
    scopes?.configureScope { it.replayId = current.replayId }
    if (isTerminating == true) {
      // A main-thread crash blocks the looper while flushing, so mark termination synchronously.
      current.captureStrategy?.captureReplay(true) { _, _ -> }
    } else {
      enqueueOnMainThread {
        captureCurrentReplay(current.generation, current.replayId) { strategy, onSegmentSent ->
          strategy.captureReplay(false, onSegmentSent)
        }
      }
    }
    return current.replayId
  }

  private fun captureCurrentReplay(
    expectedGeneration: Long,
    expectedReplayId: SentryId,
    capture: (CaptureStrategy, (Int, Date?) -> Unit) -> Unit,
  ) {
    val current = state.get()
    val strategy = current.captureStrategy
    if (!current.matches(expectedGeneration, expectedReplayId) || strategy == null) {
      scopes?.configureScope {
        if (it.replayId == expectedReplayId) {
          it.replayId = SentryId.EMPTY_ID
        }
      }
      options.logger.log(
        INFO,
        "Replay was stopped or restarted before capture could run, not capturing replay",
      )
      return
    }

    // Convert before capturing, so the callback knows which strategy continues the replay.
    val activeStrategy = strategy.convert()
    capture(strategy) { sentSegmentId, newTimestamp ->
      // Runs on the replay executor, which the converted strategy shares. Setting the next segment
      // from the sent segment id lands before any segment the converted strategy creates later
      // (e.g. on stop), even if queued buffer tasks changed currentSegment after convert() ran.
      // A stale strategy (stopped or restarted replay) is not in the state anymore, so updating it
      // has no effect.
      activeStrategy.currentSegment = sentSegmentId + 1
      // Keep the timeline anchor from convert() when only buffered segments were sent.
      if (newTimestamp != null) {
        activeStrategy.segmentTimestamp = newTimestamp
      }
      activeStrategy.isFlushed = true
    }
    val replayId: SentryId? = activeStrategy.currentReplayId
    state.set(
      current.copy(
        replayId = replayId ?: SentryId.EMPTY_ID,
        captureStrategy = activeStrategy,
      ),
    )
  }

  override fun getReplayId(): SentryId = state.get().replayId

  override fun flush() {
    enqueueOnMainThread {
      val current = state.get()
      if (!current.isRecording) {
        startInternal(isFullSession = true)
      } else {
        captureCurrentReplay(current.generation, current.replayId) { strategy, onSegmentSent ->
          strategy.flush(onSegmentSent)
        }
      }
    }
  }

  override fun setBreadcrumbConverter(converter: ReplayBreadcrumbConverter) {
    replayBreadcrumbConverter = converter
  }

  override fun getBreadcrumbConverter(): ReplayBreadcrumbConverter = replayBreadcrumbConverter

  override fun pause() {
    enqueueOnMainThread {
      isManualPause = true
      pauseInternal()
    }
  }

  override fun pauseTouchTracking() {
    isTouchTrackingPaused = true
  }

  override fun resumeTouchTracking() {
    isTouchTrackingPaused = false
  }

  override fun enableDebugMaskingOverlay() {
    debugMaskingEnabled = true
  }

  override fun disableDebugMaskingOverlay() {
    debugMaskingEnabled = false
  }

  override fun isDebugMaskingOverlayEnabled(): Boolean = debugMaskingEnabled

  override fun registerTraceId(traceId: SentryId) {
    val current = state.get()
    if (!isEnabled.get() || !current.isRecording) {
      return
    }
    current.captureStrategy?.registerTraceId(traceId)
  }

  override fun registerSegmentName(segmentName: String) {
    val current = state.get()
    if (!isEnabled.get() || !current.isRecording) {
      return
    }
    current.captureStrategy?.registerSegmentName(segmentName)
  }

  private fun pauseInternal() {
    val current = state.get()
    if (!isEnabled.get() || !current.lifecycleState.isAllowed(PAUSED)) {
      return
    }

    recorder?.pause()
    current.captureStrategy?.pause()
    state.set(current.copy(lifecycleState = PAUSED))
  }

  override fun stop() {
    enqueueOnMainThread { stopInternal() }
  }

  private fun stopInternal(resetManualPause: Boolean = true) {
    val current = state.get()
    if (!isEnabled.get() || !current.lifecycleState.isAllowed(STOPPED)) {
      return
    }

    unregisterRootViewListeners()
    recorder?.reset()
    recorder?.stop()
    gestureRecorder?.stop()
    current.captureStrategy?.stop()
    if (lazyReplayExecutor.isInitialized()) {
      // Queued behind the frames still to be stored, which read the bitmap.
      replayExecutor.submit(
        ReplayRunnable("ReplayIntegration.release_frame_bitmap") {
          frameBitmap?.recycle()
          frameBitmap = null
        },
      )
    }
    if (resetManualPause) {
      isManualPause = false
    }
    state.set(
      current.copy(
        lifecycleState = STOPPED,
        replayId = SentryId.EMPTY_ID,
        captureStrategy = null,
      ),
    )
  }

  @HybridSdkApi
  override fun onScreenshotRecorded(bitmap: Bitmap) {
    var screen: String? = null
    scopes?.configureScope { screen = it.screen?.substringAfterLast('.') }
    state.get().captureStrategy?.onScreenshotRecorded(bitmap) { frameTimeStamp ->
      storeFrame(this, bitmap, frameTimeStamp, screen)
    }
    enqueueOnMainThread { checkCanRecord() }
  }

  /**
   * Records a frame the recorder of [setRecorder] captured. The calling thread only hands it over:
   * the pixels are copied into a bitmap and stored on the replay's own thread. A frame that arrives
   * while the replay is stopped or paused is dropped.
   */
  @ApiStatus.Internal
  @HybridSdkApi
  override fun onScreenshotRecorded(pixels: ByteArray, width: Int, height: Int) {
    val current = state.get()
    if (current.lifecycleState != STARTED && current.lifecycleState != RESUMED) {
      return
    }
    val captureStrategy = current.captureStrategy ?: return
    if (
      width <= 0 ||
        height <= 0 ||
        pixels.size.toLong() != width.toLong() * height * RGBA_BYTES_PER_PIXEL
    ) {
      options.logger.log(
        ERROR,
        "Session replay dropped a frame of %d bytes, which doesn't hold %dx%d RGBA pixels",
        pixels.size,
        width,
        height,
      )
      return
    }

    var screen: String? = null
    scopes?.configureScope { screen = it.screen?.substringAfterLast('.') }
    captureStrategy.onScreenshotRecorded { frameTimeStamp ->
      storeFrame(this, fillFrameBitmap(pixels, width, height), frameTimeStamp, screen)
    }
    enqueueOnMainThread { checkCanRecord() }
  }

  /** Copies [pixels] into [frameBitmap], which is reused while the frame size stays the same. */
  private fun fillFrameBitmap(pixels: ByteArray, width: Int, height: Int): Bitmap {
    val bitmap =
      frameBitmap?.takeIf { it.width == width && it.height == height }
        ?: newFrameBitmap(width, height)
    bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(pixels))
    return bitmap
  }

  private fun newFrameBitmap(width: Int, height: Int): Bitmap {
    frameBitmap?.recycle()
    // A failed allocation must not leave the recycled bitmap for a later frame of the old size.
    frameBitmap = null
    return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
      it.setHasAlpha(false)
      frameBitmap = it
    }
  }

  private fun storeFrame(
    cache: ReplayCache,
    bitmap: Bitmap,
    frameTimeStamp: Long,
    screen: String?,
  ) {
    val observer = options.sessionReplay.frameObserver
    if (observer != null) {
      val copy = bitmap.copy(bitmap.config!!, false)
      if (copy != null) {
        try {
          val hint = Hint()
          hint.set(TypeCheckHint.REPLAY_FRAME_BITMAP, copy)
          observer.onMaskedFrameCaptured(hint, frameTimeStamp, screen)
        } catch (e: Throwable) {
          options.logger.log(ERROR, "Error in ReplayFrameObserver", e)
          copy.recycle()
        }
      }
    }
    cache.addFrame(bitmap, frameTimeStamp, screen)
  }

  override fun onScreenshotRecorded(screenshot: File, frameTimestamp: Long) {
    var screen: String? = null
    scopes?.configureScope { screen = it.screen?.substringAfterLast('.') }
    state.get().captureStrategy?.onScreenshotRecorded { _ ->
      val observer = options.sessionReplay.frameObserver
      if (observer != null) {
        val bitmap = BitmapFactory.decodeFile(screenshot.absolutePath)
        if (bitmap != null) {
          try {
            val hint = Hint()
            hint.set(TypeCheckHint.REPLAY_FRAME_BITMAP, bitmap)
            observer.onMaskedFrameCaptured(hint, frameTimestamp, screen)
          } catch (e: Throwable) {
            options.logger.log(ERROR, "Error in ReplayFrameObserver", e)
            bitmap.recycle()
          }
        }
      }
      addFrame(screenshot, frameTimestamp, screen)
    }
    enqueueOnMainThread { checkCanRecord() }
  }

  override fun close() {
    if (!isEnabled.get()) {
      return
    }

    val isMainThread = options.threadChecker.isMainThread
    if (isMainThread) {
      closeInternal()
      shutdownExecutors(waitForTermination = false)
      return
    }

    val closeCompleted = CountDownLatch(1)
    if (
      !mainLooperHandler.post {
        try {
          closeInternal()
        } finally {
          shutdownExecutors(waitForTermination = false)
          closeCompleted.countDown()
        }
      }
    ) {
      return
    }
    try {
      if (closeCompleted.await(options.shutdownTimeoutMillis, MILLISECONDS)) {
        shutdownExecutors(waitForTermination = true)
      }
    } catch (e: InterruptedException) {
      Thread.currentThread().interrupt()
    }
  }

  private fun shutdownExecutors(waitForTermination: Boolean) {
    if (lazyReplayExecutor.isInitialized()) {
      if (waitForTermination) {
        replayExecutor.shutdown()
      } else {
        replayExecutor.gracefulShutdown()
      }
    }
    if (lazyPersistingExecutor.isInitialized()) {
      if (waitForTermination) {
        persistingExecutor.shutdown()
      } else {
        persistingExecutor.gracefulShutdown()
      }
    }
  }

  private fun closeInternal() {
    if (!state.get().lifecycleState.isAllowed(CLOSED)) {
      return
    }

    options.connectionStatusProvider.removeConnectionStatusObserver(this)
    scopes?.rateLimiter?.removeRateLimitObserver(this)
    stopInternal()
    recorder?.close()
    recorder = null
    rootViewsSpy.close()
    state.set(state.get().copy(lifecycleState = CLOSED))
  }

  override fun onConnectionStatusChanged(status: ConnectionStatus) {
    enqueueOnMainThread {
      lastKnownConnectionStatus = status
      if (state.get().captureStrategy !is SessionCaptureStrategy) {
        // we only want to stop recording when offline for session mode
        return@enqueueOnMainThread
      }

      if (status == DISCONNECTED) {
        pauseInternal()
      } else {
        // being positive for other states, even if it's NO_PERMISSION
        resumeInternal()
      }
    }
  }

  override fun onRateLimitChanged(rateLimiter: RateLimiter) {
    enqueueOnMainThread {
      if (state.get().captureStrategy !is SessionCaptureStrategy) {
        // we only want to stop recording when rate-limited for session mode
        return@enqueueOnMainThread
      }

      if (rateLimiter.isActiveForCategory(All) || rateLimiter.isActiveForCategory(Replay)) {
        pauseInternal()
      } else {
        resumeInternal()
      }
    }
  }

  override fun onTouchEvent(event: MotionEvent) {
    val current = state.get()
    if (!isEnabled.get() || isTouchTrackingPaused || !current.isTouchRecordingAllowed) {
      return
    }
    current.captureStrategy?.onTouchEvent(event)
  }

  // Lifecycle commands are always queued so calls from main cannot overtake earlier commands.
  private inline fun enqueueOnMainThread(crossinline block: () -> Unit) {
    mainLooperHandler.post { block() }
  }

  /**
   * Check if we're offline or rate-limited and pause for session mode to not overflow the envelope
   * cache.
   */
  private fun checkCanRecord() {
    if (
      state.get().captureStrategy is SessionCaptureStrategy &&
        (lastKnownConnectionStatus == DISCONNECTED ||
          scopes?.rateLimiter?.isActiveForCategory(All) == true ||
          scopes?.rateLimiter?.isActiveForCategory(Replay) == true)
    ) {
      pauseInternal()
    }
  }

  private fun registerRootViewListeners() {
    if (recorder is OnRootViewsChangedListener) {
      rootViewsSpy.listeners += (recorder as OnRootViewsChangedListener)
    }
    windowSizeTracker?.let { rootViewsSpy.listeners += it }
    rootViewsSpy.listeners += gestureRecorder
  }

  private fun unregisterRootViewListeners() {
    if (recorder is OnRootViewsChangedListener) {
      rootViewsSpy.listeners -= (recorder as OnRootViewsChangedListener)
    }
    windowSizeTracker?.let {
      rootViewsSpy.listeners -= it
      it.reset()
    }
    rootViewsSpy.listeners -= gestureRecorder
  }

  private fun cleanupReplays(unfinishedReplayId: String = "") {
    // clean up old replays, but keep the replays of this process and the previous process's
    // unfinished replay (its folder is cleaned up after its envelope is assembled)
    val keptReplayIds = replayIdsOfThisProcess + listOfNotNull(unfinishedReplayId.ifBlank { null })
    options.cacheDirPath?.let { cacheDir ->
      File(cacheDir).listFiles()?.forEach { file ->
        val name = file.name
        if (name.startsWith("replay_") && keptReplayIds.none { name.contains(it) }) {
          FileUtils.deleteRecursively(file)
        }
      }
    }
  }

  private fun finalizePreviousReplay(executor: ISentryExecutorService) {
    executor.submitSafely(options, "ReplayIntegration.finalize_previous_replay") {
      val persistingScopeObserver = options.findPersistingScopeObserver()
      val previousReplayIdString =
        persistingScopeObserver?.read(options, REPLAY_FILENAME, String::class.java)
          ?: run {
            cleanupReplays()
            return@submitSafely
          }
      val previousReplayId = SentryId(previousReplayIdString)
      // when this task runs late, the persisted replay id can already be one this process recorded,
      // which is not a previous replay to recover
      if (
        previousReplayId == SentryId.EMPTY_ID ||
          previousReplayId.toString() in replayIdsOfThisProcess
      ) {
        cleanupReplays()
        return@submitSafely
      }
      val lastSegment =
        ReplayCache.fromDisk(options, previousReplayId, replayCacheProvider)
          ?: run {
            cleanupReplays()
            return@submitSafely
          }

      @Suppress("UNCHECKED_CAST")
      val breadcrumbs =
        persistingScopeObserver.read(options, BREADCRUMBS_FILENAME, List::class.java)
          as? List<Breadcrumb>
      val segment =
        CaptureStrategy.createSegment(
          scopes = scopes,
          options = options,
          duration = lastSegment.duration,
          currentSegmentTimestamp = lastSegment.timestamp,
          replayId = previousReplayId,
          segmentId = lastSegment.id,
          height = lastSegment.recorderConfig.recordingHeight,
          width = lastSegment.recorderConfig.recordingWidth,
          frameRate = lastSegment.recorderConfig.frameRate,
          bitRate = lastSegment.recorderConfig.bitRate,
          cache = lastSegment.cache,
          replayType = lastSegment.replayType,
          screenAtStart = lastSegment.screenAtStart,
          breadcrumbs = breadcrumbs,
          events = LinkedList(lastSegment.events),
        )

      if (segment is ReplaySegment.Created) {
        segment.replay.applyRecordingMetadata(lastSegment.metadata, options)
        val hint = HintUtils.createWithTypeCheckHint(PreviousReplayHint())
        segment.capture(scopes, hint)
      }
      cleanupReplays(
        unfinishedReplayId = previousReplayIdString,
      ) // will be cleaned up after the envelope is assembled
    }
  }

  override fun onWindowSizeChanged(width: Int, height: Int) {
    if (!isEnabled.get() || !state.get().isRecording) {
      return
    }
    if (options.sessionReplay.isTrackConfiguration) {
      val recorderConfig =
        ScreenshotRecorderConfig.fromSize(context, options.sessionReplay, width, height)
      onConfigurationChanged(recorderConfig)
    }
  }

  @HybridSdkApi
  public fun onConfigurationChanged(config: ScreenshotRecorderConfig) {
    val current = state.get()
    if (!isEnabled.get() || !current.isRecording) {
      return
    }
    current.captureStrategy?.onConfigurationChanged(config)
    recorder?.onConfigurationChanged(config)

    // we have to restart recorder with a new config and pause immediately if the replay is paused
    if (current.lifecycleState == PAUSED) {
      recorder?.pause()
    }
  }

  private fun sample(rate: Double?): Boolean =
    (random.get() ?: Random().also { random.set(it) }).sample(rate)

  private data class ReplayState(
    val generation: Long = 0,
    val lifecycleState: ReplayLifecycleState = ReplayLifecycleState.INITIAL,
    val replayId: SentryId = SentryId.EMPTY_ID,
    val captureStrategy: CaptureStrategy? = null,
  ) {
    val isBuffering: Boolean
      get() = captureStrategy is BufferCaptureStrategy

    val isRecording: Boolean
      get() = lifecycleState >= STARTED && lifecycleState < STOPPED

    val isTouchRecordingAllowed: Boolean
      get() = lifecycleState == STARTED || lifecycleState == RESUMED

    fun matches(generation: Long, replayId: SentryId): Boolean =
      isRecording && this.generation == generation && this.replayId == replayId
  }

  private class PreviousReplayHint : Backfillable {
    override fun shouldEnrich(): Boolean = false
  }

  private class ReplayExecutorServiceThreadFactory : ThreadFactory {
    private var cnt = 0

    override fun newThread(r: Runnable): Thread {
      val ret = Thread(r, "SentryReplayIntegration-" + cnt++)
      ret.setDaemon(true)
      return ret
    }
  }

  private class ReplayPersistingExecutorServiceThreadFactory : ThreadFactory {
    private var cnt = 0

    override fun newThread(r: Runnable): Thread {
      val ret = Thread(r, "SentryReplayPersister-" + cnt++)
      ret.setDaemon(true)
      return ret
    }
  }
}

/**
 * Replays from the previous run are sent with a [Backfillable] hint, so MainEventProcessor does not
 * apply release, environment, dist or SDK from the current run. Use the values persisted with the
 * replay when it started recording instead.
 *
 * Replays recorded by older SDK versions don't have them stored. For those, read release,
 * environment and dist from the options persisted by the previous run: this runs on the SDK
 * executor before Sentry.init persists the current options, so they still describe that run. The
 * SDK falls back to the one MainEventProcessor applies to current-run segments rather than none.
 */
private fun SentryReplayEvent.applyRecordingMetadata(
  metadata: RecordingMetadata?,
  options: SentryOptions,
) {
  if (metadata != null) {
    release = metadata.release
    environment = metadata.environment
    dist = metadata.dist
    sdk = metadata.sdkVersion ?: options.sessionReplay.sdkVersion ?: options.sdkVersion
  } else {
    release = PersistingOptionsObserver.read(options, RELEASE_FILENAME, String::class.java)
    environment = PersistingOptionsObserver.read(options, ENVIRONMENT_FILENAME, String::class.java)
    dist = PersistingOptionsObserver.read(options, DIST_FILENAME, String::class.java)
    sdk = options.sessionReplay.sdkVersion ?: options.sdkVersion
  }
}

// TODO [v9]: Remove with the constructors that take an ICurrentDateProvider (JAVA-827).
@Suppress("DEPRECATION")
private fun ICurrentDateProvider.toEpochClock(): EpochClock = EpochClock {
  Timestamp.ofEpochNanos(DateUtils.millisToNanos(currentTimeMillis))
}
