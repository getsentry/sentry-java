package io.sentry.android.replay

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.os.Handler
import android.os.HandlerThread
import android.view.View
import io.sentry.SentryLevel.DEBUG
import io.sentry.SentryLevel.ERROR
import io.sentry.SentryLevel.WARNING
import io.sentry.SentryOptions
import io.sentry.android.replay.util.MainLooperHandler
import io.sentry.util.AutoClosableReentrantLock
import io.sentry.vendor.curtains.OnRootViewsChangedListener
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.atomic.AtomicBoolean

@SuppressLint("UseRequiresApi")
@TargetApi(26)
internal class WindowRecorder(
  private val options: SentryOptions,
  private val screenshotRecorderCallback: ScreenshotRecorderCallback? = null,
  private val windowCallback: WindowCallback,
  private val mainLooperHandler: MainLooperHandler,
  private val replayExecutor: ScheduledExecutorService,
) : Recorder, OnRootViewsChangedListener, ExecutorProvider {

  private val isRecording = AtomicBoolean(false)
  private val windowSizeTracker = WindowSizeTracker(options, windowCallback)
  private val rootViewsLock = AutoClosableReentrantLock()
  private val capturerLock = AutoClosableReentrantLock()
  private val backgroundProcessingHandlerLock = AutoClosableReentrantLock()

  @Volatile private var capturer: Capturer? = null

  @Volatile private var backgroundProcessingHandlerThread: HandlerThread? = null
  @Volatile private var backgroundProcessingHandler: Handler? = null

  private class Capturer(
    private val options: SentryOptions,
    private val mainLooperHandler: MainLooperHandler,
  ) : Runnable {

    var recorder: ScreenshotRecorder? = null
    var config: ScreenshotRecorderConfig? = null
    private val isRecording = AtomicBoolean(true)

    fun resume() {
      if (options.sessionReplay.isDebug) {
        options.logger.log(DEBUG, "Resuming the capture runnable.")
      }
      recorder?.resume()
      isRecording.getAndSet(true)
      // Remove any existing callbacks to prevent concurrent capture loops
      mainLooperHandler.removeCallbacks(this)
      val posted = mainLooperHandler.post(this)
      if (!posted) {
        options.logger.log(
          WARNING,
          "Failed to post the capture runnable, main looper is not ready.",
        )
      }
    }

    fun pause() {
      recorder?.pause()
      isRecording.getAndSet(false)
    }

    fun stop() {
      recorder?.close()
      recorder = null
      isRecording.getAndSet(false)
    }

    override fun run() {
      // protection against the case where the capture is executed after the recording has stopped
      if (!isRecording.get()) {
        if (options.sessionReplay.isDebug) {
          options.logger.log(DEBUG, "Not capturing frames, recording is not running.")
        }
        return
      }

      try {
        if (options.sessionReplay.isDebug) {
          options.logger.log(DEBUG, "Capturing a frame.")
        }
        recorder?.capture()
      } catch (e: Throwable) {
        options.logger.log(ERROR, "Failed to capture a frame", e)
      }

      if (options.sessionReplay.isDebug) {
        options.logger.log(
          DEBUG,
          "Posting the capture runnable again, frame rate is ${config?.frameRate ?: 1} fps.",
        )
      }
      val posted = mainLooperHandler.postDelayed(this, 1000L / (config?.frameRate ?: 1))
      if (!posted) {
        options.logger.log(
          WARNING,
          "Failed to post the capture runnable, main looper is shutting down.",
        )
      }
    }
  }

  override fun onRootViewsChanged(root: View, added: Boolean) {
    // outside rootViewsLock: the tracker logs and reports the window size, which may call back in
    windowSizeTracker.onRootViewsChanged(root, added)
    rootViewsLock.acquire().use {
      val newRoot = windowSizeTracker.currentRoot
      if (added) {
        // a root without a phone window isn't tracked, and isn't recorded either
        if (newRoot == root) {
          capturer?.recorder?.bind(root)
        }
      } else {
        capturer?.recorder?.unbind(root)
        if (newRoot != null && root != newRoot) {
          capturer?.recorder?.bind(newRoot)
        }
      }
    }
  }

  override fun start() {
    isRecording.getAndSet(true)
  }

  override fun onConfigurationChanged(config: ScreenshotRecorderConfig) {
    if (!isRecording.get()) {
      return
    }

    if (capturer == null) {
      capturerLock.acquire().use {
        if (capturer == null) {
          // don't recreate runnable for every config change, just update the config
          capturer = Capturer(options, mainLooperHandler)
        }
      }
    }

    capturer?.config = config
    capturer?.recorder?.close()
    capturer?.recorder = ScreenshotRecorder(config, options, this, screenshotRecorderCallback)

    val newRoot = windowSizeTracker.currentRoot
    if (newRoot != null) {
      capturer?.recorder?.bind(newRoot)
    }

    // Remove any existing callbacks to prevent concurrent capture loops
    mainLooperHandler.removeCallbacks(capturer)

    val posted =
      mainLooperHandler.postDelayed(
        capturer,
        100L, // delay the first run by a bit, to allow root view listener to register
      )
    if (!posted) {
      options.logger.log(
        WARNING,
        "Failed to post the capture runnable, main looper is shutting down.",
      )
    }
  }

  override fun resume() {
    capturer?.resume()
  }

  override fun pause() {
    capturer?.pause()
  }

  override fun reset() {
    rootViewsLock.acquire().use {
      capturer?.recorder?.unbind(windowSizeTracker.currentRoot)
      windowSizeTracker.reset()
    }
  }

  override fun stop() {
    capturer?.stop()
    capturerLock.acquire().use { capturer = null }
    isRecording.set(false)
  }

  override fun close() {
    reset()
    mainLooperHandler.removeCallbacks(capturer)
    backgroundProcessingHandlerLock.acquire().use {
      backgroundProcessingHandler?.removeCallbacksAndMessages(null)
      backgroundProcessingHandlerThread?.quitSafely()
    }
    stop()
  }

  override fun getExecutor(): ScheduledExecutorService = replayExecutor

  override fun getMainLooperHandler(): MainLooperHandler = mainLooperHandler

  override fun getBackgroundHandler(): Handler {
    // only start the background thread if it's actually needed, as it's only used by Canvas Capture
    // Strategy
    if (backgroundProcessingHandler == null) {
      backgroundProcessingHandlerLock.acquire().use {
        if (backgroundProcessingHandler == null) {
          backgroundProcessingHandlerThread = HandlerThread("SentryReplayBackgroundProcessing")
          backgroundProcessingHandlerThread?.start()
          backgroundProcessingHandler = Handler(backgroundProcessingHandlerThread!!.looper)
        }
      }
    }
    return backgroundProcessingHandler!!
  }
}

internal interface ExecutorProvider {
  /** Returns an executor suitable for background tasks. */
  fun getExecutor(): ScheduledExecutorService

  /** Returns a handler associated with the main thread looper. */
  fun getMainLooperHandler(): MainLooperHandler

  /** Returns a handler associated with a background thread looper. */
  fun getBackgroundHandler(): Handler
}
