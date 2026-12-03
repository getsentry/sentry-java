package io.sentry.cache

import com.google.common.truth.Truth.assertThat
import io.sentry.DateUtils
import io.sentry.Hint
import io.sentry.ILogger
import io.sentry.IScope
import io.sentry.IScopes
import io.sentry.ISerializer
import io.sentry.NoOpLogger
import io.sentry.ScopeCallback
import io.sentry.SentryCrashLastRunState
import io.sentry.SentryEnvelope
import io.sentry.SentryEnvelopeHeader
import io.sentry.SentryEnvelopeItem
import io.sentry.SentryEvent
import io.sentry.SentryOptions
import io.sentry.SentryUUID
import io.sentry.Session
import io.sentry.Session.State
import io.sentry.Session.State.Ok
import io.sentry.UncaughtExceptionHandlerIntegration.UncaughtExceptionHint
import io.sentry.cache.EnvelopeCache.PREFIX_CURRENT_SESSION_FILE
import io.sentry.cache.EnvelopeCache.SUFFIX_SESSION_FILE
import io.sentry.hints.AbnormalExit
import io.sentry.hints.NativeCrashExit
import io.sentry.hints.SessionEndHint
import io.sentry.hints.SessionStartHint
import io.sentry.protocol.SentryId
import io.sentry.util.HintUtils
import java.io.File
import java.io.Writer
import java.nio.file.Files
import java.nio.file.Path
import java.util.Date
import java.util.concurrent.TimeUnit
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.same
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class EnvelopeCacheTest {
  private class Fixture {
    val dir: Path = Files.createTempDirectory("sentry-session-cache-test")
    val options = SentryOptions()
    val logger = mock<ILogger>()

    fun getSUT(optionsCallback: ((SentryOptions) -> Unit)? = null): EnvelopeCache {
      options.cacheDirPath = dir.toAbsolutePath().toFile().absolutePath

      options.setLogger(logger)
      options.setDebug(true)

      optionsCallback?.invoke(options)

      return EnvelopeCache.create(options) as EnvelopeCache
    }
  }

  private val fixture = Fixture()

  @BeforeTest
  fun `set up`() {
    SentryCrashLastRunState.getInstance().reset()
  }

  @Test
  fun `stores envelopes`() {
    val cache = fixture.getSUT()

    val file = File(fixture.options.cacheDirPath!!)
    val nofFiles = { file.list()?.size }

    assertEquals(0, nofFiles())

    cache.store(SentryEnvelope.from(fixture.options.serializer, createSession(), null))

    assertEquals(1, nofFiles())

    file.deleteRecursively()
  }

  @Test
  fun `creates cache dir on store when it does not exist yet`() {
    val cache = fixture.getSUT()

    val file = File(fixture.options.cacheDirPath!!)
    assertTrue(file.deleteRecursively())
    assertFalse(file.exists())

    cache.store(SentryEnvelope.from(fixture.options.serializer, createSession(), null))

    assertTrue(file.exists())
    assertEquals(1, file.list()?.size)

    file.deleteRecursively()
  }

  @Test
  fun `tolerates discarding unknown envelope`() {
    val cache = fixture.getSUT()

    cache.discard(SentryEnvelope.from(fixture.options.serializer, createSession(), null))

    // no exception thrown
  }

  @Test
  fun `does not create cache dir on discard`() {
    val cache = fixture.getSUT()

    val file = File(fixture.options.cacheDirPath!!)
    assertTrue(file.deleteRecursively())
    assertFalse(file.exists())

    cache.discard(SentryEnvelope.from(fixture.options.serializer, createSession(), null))

    assertFalse(file.exists())
  }

  @Test
  fun `creates current file on session start`() {
    val cache = fixture.getSUT()

    val file = File(fixture.options.cacheDirPath!!)

    val envelope = SentryEnvelope.from(fixture.options.serializer, createSession(), null)

    val hints = HintUtils.createWithTypeCheckHint(SessionStartHint())
    val didStore = cache.storeEnvelope(envelope, hints)

    val currentFile =
      File(fixture.options.cacheDirPath!!, "$PREFIX_CURRENT_SESSION_FILE$SUFFIX_SESSION_FILE")
    assertTrue(currentFile.exists())

    file.deleteRecursively()

    assertTrue(didStore)
  }

  @Test
  fun `deletes current file on session end`() {
    val cache = fixture.getSUT()

    val file = File(fixture.options.cacheDirPath!!)

    val envelope = SentryEnvelope.from(fixture.options.serializer, createSession(), null)

    val hints = HintUtils.createWithTypeCheckHint(SessionStartHint())
    val didStore = cache.storeEnvelope(envelope, hints)

    val currentFile =
      File(fixture.options.cacheDirPath!!, "$PREFIX_CURRENT_SESSION_FILE$SUFFIX_SESSION_FILE")
    assertTrue(currentFile.exists())

    HintUtils.setTypeCheckHint(hints, SessionEndHint())
    cache.store(envelope, hints)
    assertFalse(currentFile.exists())

    file.deleteRecursively()
    assertTrue(didStore)
  }

  @Test
  fun `delayed same SID SessionStart preserves newer unhandled snapshot`() {
    val cache = fixture.getSUT()
    val sid = SentryUUID.generateSentryId()
    val currentSessionFile = EnvelopeCache.getCurrentSessionFile(fixture.options.cacheDirPath!!)
    val previousSessionFile = EnvelopeCache.getPreviousSessionFile(fixture.options.cacheDirPath!!)
    val newerSession = createSession(sessionId = sid)
    newerSession.recordNonTerminatingUnhandledError()
    cache.persistCurrentSession(newerSession)

    val delayedStart = createSession(sessionId = sid)
    val envelope = SentryEnvelope.from(fixture.options.serializer, delayedStart, null)
    cache.storeEnvelope(envelope, HintUtils.createWithTypeCheckHint(SessionStartHint()))

    val persistedSession =
      fixture.options.serializer.deserialize(
        currentSessionFile.bufferedReader(),
        Session::class.java,
      )!!
    assertThat(persistedSession.sessionId).isEqualTo(sid)
    assertThat(persistedSession.hasNonTerminatingUnhandledError()).isTrue()
    assertThat(persistedSession.errorCount()).isEqualTo(1)
    assertThat(previousSessionFile.exists()).isFalse()
  }

  @Test
  fun `delayed same SID SessionStart preserves newer error count snapshot`() {
    val cache = fixture.getSUT()
    val sid = SentryUUID.generateSentryId()
    val currentSessionFile = EnvelopeCache.getCurrentSessionFile(fixture.options.cacheDirPath!!)
    val previousSessionFile = EnvelopeCache.getPreviousSessionFile(fixture.options.cacheDirPath!!)
    val newerSession = createSession(sessionId = sid)
    newerSession.update(null, null, true)
    cache.persistCurrentSession(newerSession)

    val delayedStart = createSession(sessionId = sid)
    val envelope = SentryEnvelope.from(fixture.options.serializer, delayedStart, null)
    cache.storeEnvelope(envelope, HintUtils.createWithTypeCheckHint(SessionStartHint()))

    val persistedSession =
      fixture.options.serializer.deserialize(
        currentSessionFile.bufferedReader(),
        Session::class.java,
      )!!
    assertThat(persistedSession.sessionId).isEqualTo(sid)
    assertThat(persistedSession.hasNonTerminatingUnhandledError()).isFalse()
    assertThat(persistedSession.errorCount()).isEqualTo(1)
    assertThat(previousSessionFile.exists()).isFalse()
  }

  @Test
  fun `failed persist stops the delayed same SID SessionStart from being skipped`() {
    val cache = fixture.getSUT()
    val sid = SentryUUID.generateSentryId()
    val currentSessionFile = EnvelopeCache.getCurrentSessionFile(fixture.options.cacheDirPath!!)
    val newerSession = createSession(sessionId = sid)
    newerSession.recordNonTerminatingUnhandledError()
    cache.persistCurrentSession(newerSession)

    // a directory where the session file belongs makes the write fail
    assertTrue(currentSessionFile.delete())
    assertTrue(currentSessionFile.mkdir())
    cache.persistCurrentSession(newerSession)
    assertThat(currentSessionFile.exists()).isFalse()

    val delayedStart = createSession(sessionId = sid)
    val envelope = SentryEnvelope.from(fixture.options.serializer, delayedStart, null)
    cache.storeEnvelope(envelope, HintUtils.createWithTypeCheckHint(SessionStartHint()))

    val persistedSession =
      fixture.options.serializer.deserialize(
        currentSessionFile.bufferedReader(),
        Session::class.java,
      )!!
    assertThat(persistedSession.sessionId).isEqualTo(sid)
    assertThat(persistedSession.hasNonTerminatingUnhandledError()).isFalse()
    assertThat(persistedSession.errorCount()).isEqualTo(0)
  }

  @Test
  fun `null SIDs on SessionStart rotate instead of preserving as same session`() {
    val cache = fixture.getSUT()
    val currentSession = createSession(sessionId = null)
    currentSession.update(null, null, true)
    cache.persistCurrentSession(currentSession)
    val startingSession = createSession(sessionId = null)

    val envelope = SentryEnvelope.from(fixture.options.serializer, startingSession, null)
    cache.storeEnvelope(envelope, HintUtils.createWithTypeCheckHint(SessionStartHint()))

    val currentSessionFile = EnvelopeCache.getCurrentSessionFile(fixture.options.cacheDirPath!!)
    val previousSessionFile = EnvelopeCache.getPreviousSessionFile(fixture.options.cacheDirPath!!)
    val persistedCurrent =
      fixture.options.serializer.deserialize(
        currentSessionFile.bufferedReader(),
        Session::class.java,
      )!!
    val persistedPrevious =
      fixture.options.serializer.deserialize(
        previousSessionFile.bufferedReader(),
        Session::class.java,
      )!!
    assertThat(persistedCurrent.sessionId).isNull()
    assertThat(persistedCurrent.errorCount()).isEqualTo(0)
    assertThat(persistedPrevious.sessionId).isNull()
    assertThat(persistedPrevious.errorCount()).isEqualTo(1)
  }

  @Test
  fun `different SID SessionStart rotates current session`() {
    val cache = fixture.getSUT()
    val currentSession = createSession()
    cache.persistCurrentSession(currentSession)
    val nextSession = createSession()

    val envelope = SentryEnvelope.from(fixture.options.serializer, nextSession, null)
    cache.storeEnvelope(envelope, HintUtils.createWithTypeCheckHint(SessionStartHint()))

    val currentSessionFile = EnvelopeCache.getCurrentSessionFile(fixture.options.cacheDirPath!!)
    val previousSessionFile = EnvelopeCache.getPreviousSessionFile(fixture.options.cacheDirPath!!)
    val persistedCurrent =
      fixture.options.serializer.deserialize(
        currentSessionFile.bufferedReader(),
        Session::class.java,
      )!!
    val persistedPrevious =
      fixture.options.serializer.deserialize(
        previousSessionFile.bufferedReader(),
        Session::class.java,
      )!!
    assertThat(persistedCurrent.sessionId).isEqualTo(nextSession.sessionId)
    assertThat(persistedPrevious.sessionId).isEqualTo(currentSession.sessionId)
  }

  @Test
  fun `queued SessionEnd of the previous session keeps the persisted live session`() {
    val cache = fixture.getSUT()
    val sid = SentryUUID.generateSentryId()
    val currentSessionFile = EnvelopeCache.getCurrentSessionFile(fixture.options.cacheDirPath!!)
    val liveSession = createSession(sessionId = sid)
    liveSession.recordNonTerminatingUnhandledError()
    cache.persistCurrentSession(liveSession)

    // the previous session's end envelope is still queued when the live session is persisted
    cache.storeEnvelope(
      SentryEnvelope.from(fixture.options.serializer, createSession(), null),
      HintUtils.createWithTypeCheckHint(SessionEndHint()),
    )
    // so is the live session's start, which is older than the persisted copy
    cache.storeEnvelope(
      SentryEnvelope.from(fixture.options.serializer, createSession(sessionId = sid), null),
      HintUtils.createWithTypeCheckHint(SessionStartHint()),
    )

    val persistedSession =
      fixture.options.serializer.deserialize(
        currentSessionFile.bufferedReader(),
        Session::class.java,
      )!!
    assertThat(persistedSession.sessionId).isEqualTo(sid)
    assertThat(persistedSession.hasNonTerminatingUnhandledError()).isTrue()
  }

  @Test
  fun `crash envelope with the session after the event keeps a file that holds another session`() {
    val cache = fixture.getSUT()
    val currentSessionFile = EnvelopeCache.getCurrentSessionFile(fixture.options.cacheDirPath!!)
    val otherSession = writeSession(currentSessionFile, createSession())
    val serializer = fixture.options.serializer
    val envelope =
      SentryEnvelope(
        SentryEnvelopeHeader(),
        listOf(
          SentryEnvelopeItem.fromEvent(serializer, SentryEvent()),
          SentryEnvelopeItem.fromSession(serializer, createSession()),
        ),
      )

    cache.storeEnvelope(
      envelope,
      HintUtils.createWithTypeCheckHint(UncaughtExceptionHint(0, NoOpLogger.getInstance())),
    )

    assertThat(readSessionId(currentSessionFile)).isEqualTo(otherSession.sessionId)
  }

  @Test
  fun `deleteCurrentSessionFile deletes the file of the ended session`() {
    val cache = fixture.getSUT()
    val currentSessionFile = EnvelopeCache.getCurrentSessionFile(fixture.options.cacheDirPath!!)
    val endedSession = writeSession(currentSessionFile, createSession())

    cache.deleteCurrentSessionFile(endedSession.sessionId)

    assertThat(currentSessionFile.exists()).isFalse()
  }

  @Test
  fun `deleteCurrentSessionFile keeps a file that holds another session`() {
    val cache = fixture.getSUT()
    val currentSessionFile = EnvelopeCache.getCurrentSessionFile(fixture.options.cacheDirPath!!)
    val otherSession = writeSession(currentSessionFile, createSession())

    cache.deleteCurrentSessionFile(SentryUUID.generateSentryId())

    assertThat(readSessionId(currentSessionFile)).isEqualTo(otherSession.sessionId)
  }

  @Test
  fun `deleteCurrentSessionFile without a session id deletes the file`() {
    val cache = fixture.getSUT()
    val currentSessionFile = EnvelopeCache.getCurrentSessionFile(fixture.options.cacheDirPath!!)
    writeSession(currentSessionFile, createSession())

    cache.deleteCurrentSessionFile(null)

    assertThat(currentSessionFile.exists()).isFalse()
  }

  @Test
  fun `failed persist lets the delayed SessionStart write the session`() {
    val sid = SentryUUID.generateSentryId()
    val liveSession = createSession(sessionId = sid)
    val delayedStart = createSession(sessionId = sid)
    val serializer = mock<ISerializer>()
    whenever(serializer.serialize(same(liveSession), any<Writer>()))
      .thenThrow(RuntimeException("forced ex"))
    whenever(serializer.deserialize(any(), eq(Session::class.java))).thenReturn(delayedStart)
    val cache = fixture.getSUT { options -> options.setSerializer(serializer) }

    cache.persistCurrentSession(liveSession)

    val envelope = SentryEnvelope.from(SentryOptions.empty().serializer, delayedStart, null)
    cache.storeEnvelope(envelope, HintUtils.createWithTypeCheckHint(SessionStartHint()))

    verify(serializer).serialize(same(delayedStart), any<Writer>())
  }

  @Test
  fun `failed persist after the move keeps the last run's session from the next SessionStart`() {
    val liveSession = createSession()
    val serializer = mock<ISerializer>()
    whenever(serializer.serialize(same(liveSession), any<Writer>()))
      .thenThrow(RuntimeException("forced ex"))
    // first the persist reads the last run's session file, then the SessionStart reads its envelope
    whenever(serializer.deserialize(any(), eq(Session::class.java)))
      .thenReturn(createSession(), liveSession)
    val cache = fixture.getSUT { options -> options.setSerializer(serializer) }
    val currentSessionFile = EnvelopeCache.getCurrentSessionFile(fixture.options.cacheDirPath!!)
    val previousSessionFile = EnvelopeCache.getPreviousSessionFile(fixture.options.cacheDirPath!!)
    currentSessionFile.writeText("session content from last run")

    cache.persistCurrentSession(liveSession)
    assertThat(currentSessionFile.exists()).isFalse()

    val envelope = SentryEnvelope.from(SentryOptions.empty().serializer, liveSession, null)
    cache.storeEnvelope(envelope, HintUtils.createWithTypeCheckHint(SessionStartHint()))

    assertThat(previousSessionFile.readText()).isEqualTo("session content from last run")
  }

  @Test
  fun `updates current file on session update and read it back`() {
    val cache = fixture.getSUT()

    val file = File(fixture.options.cacheDirPath!!)

    val envelope = SentryEnvelope.from(fixture.options.serializer, createSession(), null)

    val hints = HintUtils.createWithTypeCheckHint(SessionStartHint())
    val didStore = cache.storeEnvelope(envelope, hints)

    val currentFile =
      File(fixture.options.cacheDirPath!!, "$PREFIX_CURRENT_SESSION_FILE$SUFFIX_SESSION_FILE")
    assertTrue(currentFile.exists())

    val session =
      fixture.options.serializer.deserialize(
        currentFile.bufferedReader(Charsets.UTF_8),
        Session::class.java,
      )
    assertNotNull(session)

    currentFile.delete()

    file.deleteRecursively()
    assertTrue(didStore)
  }

  @Test
  fun `when native crash marker file exist, mark isCrashedLastRun`() {
    val cache = fixture.getSUT()

    val file = File(fixture.options.cacheDirPath!!)
    val markerFile = File(fixture.options.cacheDirPath!!, EnvelopeCache.NATIVE_CRASH_MARKER_FILE)
    markerFile.mkdirs()
    assertTrue(markerFile.exists())

    val envelope = SentryEnvelope.from(fixture.options.serializer, createSession(), null)

    val hints = HintUtils.createWithTypeCheckHint(SessionStartHint())
    val didStore = cache.storeEnvelope(envelope, hints)

    val newEnvelope = SentryEnvelope.from(fixture.options.serializer, createSession(), null)

    // since the first store call would set as readCrashedLastRun=true
    SentryCrashLastRunState.getInstance().reset()

    cache.store(newEnvelope, hints)
    file.deleteRecursively()

    // passing empty string since readCrashedLastRun is already set
    assertTrue(SentryCrashLastRunState.getInstance().isCrashedLastRun("", false)!!)
    assertTrue(didStore)
  }

  @Test
  fun `when java crash marker file exist, mark isCrashedLastRun`() {
    val cache = fixture.getSUT()

    val markerFile = File(fixture.options.cacheDirPath!!, EnvelopeCache.CRASH_MARKER_FILE)
    markerFile.mkdirs()
    assertTrue(markerFile.exists())

    val envelope = SentryEnvelope.from(fixture.options.serializer, createSession(), null)

    val hints = HintUtils.createWithTypeCheckHint(SessionStartHint())
    val didStore = cache.storeEnvelope(envelope, hints)

    // passing empty string since readCrashedLastRun is already set
    assertTrue(SentryCrashLastRunState.getInstance().isCrashedLastRun("", false)!!)
    assertFalse(markerFile.exists())
    assertTrue(didStore)
  }

  @Test
  fun `write java marker file to disk when uncaught exception hint`() {
    val cache = fixture.getSUT()

    val markerFile = File(fixture.options.cacheDirPath!!, EnvelopeCache.CRASH_MARKER_FILE)
    assertFalse(markerFile.exists())

    val envelope = SentryEnvelope.from(fixture.options.serializer, SentryEvent(), null)

    val hints =
      HintUtils.createWithTypeCheckHint(UncaughtExceptionHint(0, NoOpLogger.getInstance()))
    val didStore = cache.storeEnvelope(envelope, hints)

    assertTrue(markerFile.exists())
    assertTrue(didStore)
  }

  @Test
  fun `store with StartSession hint flushes previous session`() {
    val cache = fixture.getSUT()

    val envelope = SentryEnvelope.from(fixture.options.serializer, SentryEvent(), null)
    val hints = HintUtils.createWithTypeCheckHint(SessionStartHint())
    cache.storeEnvelope(envelope, hints)

    assertTrue(cache.waitPreviousSessionFlush())
  }

  @Test
  fun `SessionStart hint saves unfinished session to previous_session file`() {
    val cache = fixture.getSUT()

    val previousSessionFile = EnvelopeCache.getPreviousSessionFile(fixture.options.cacheDirPath!!)
    val currentSessionFile = EnvelopeCache.getCurrentSessionFile(fixture.options.cacheDirPath!!)
    val session = createSession()
    fixture.options.serializer.serialize(session, currentSessionFile.bufferedWriter())

    assertFalse(previousSessionFile.exists())

    val envelope = SentryEnvelope.from(fixture.options.serializer, SentryEvent(), null)
    val hints = HintUtils.createWithTypeCheckHint(SessionStartHint())
    cache.storeEnvelope(envelope, hints)

    assertTrue(previousSessionFile.exists())
    val persistedSession =
      fixture.options.serializer.deserialize(
        previousSessionFile.bufferedReader(),
        Session::class.java,
      )
    assertEquals("dis", persistedSession!!.distinctId)
  }

  @Test
  fun `AbnormalExit hint marks previous session as abnormal with abnormal mechanism and current timestamp`() {
    val cache = fixture.getSUT()

    val previousSessionFile = EnvelopeCache.getPreviousSessionFile(fixture.options.cacheDirPath!!)
    val session = createSession()
    fixture.options.serializer.serialize(session, previousSessionFile.bufferedWriter())

    val envelope = SentryEnvelope.from(fixture.options.serializer, SentryEvent(), null)
    val abnormalHint =
      object : AbnormalExit {
        override fun mechanism(): String? = "abnormal_mechanism"

        override fun ignoreCurrentThread(): Boolean = false

        override fun timestamp(): Long? = null
      }
    val hints = HintUtils.createWithTypeCheckHint(abnormalHint)
    cache.storeEnvelope(envelope, hints)

    val updatedSession =
      fixture.options.serializer.deserialize(
        previousSessionFile.bufferedReader(),
        Session::class.java,
      )
    assertEquals(State.Abnormal, updatedSession!!.status)
    assertEquals("abnormal_mechanism", updatedSession.abnormalMechanism)
    assertTrue { updatedSession.timestamp!!.time - DateUtils.getCurrentDateTime().time < 1000 }
  }

  @Test
  fun `previous session uses AbnormalExit hint timestamp when available`() {
    val cache = fixture.getSUT()

    val previousSessionFile = EnvelopeCache.getPreviousSessionFile(fixture.options.cacheDirPath!!)
    val sessionStarted = Date(2023, 10, 1)
    val sessionExitedWithAbnormal = sessionStarted.time + TimeUnit.HOURS.toMillis(3)
    val session = createSession(sessionStarted)
    fixture.options.serializer.serialize(session, previousSessionFile.bufferedWriter())

    val envelope = SentryEnvelope.from(fixture.options.serializer, SentryEvent(), null)
    val abnormalHint =
      object : AbnormalExit {
        override fun mechanism(): String = "abnormal_mechanism"

        override fun ignoreCurrentThread(): Boolean = false

        override fun timestamp(): Long = sessionExitedWithAbnormal
      }
    val hints = HintUtils.createWithTypeCheckHint(abnormalHint)
    cache.storeEnvelope(envelope, hints)

    val updatedSession =
      fixture.options.serializer.deserialize(
        previousSessionFile.bufferedReader(),
        Session::class.java,
      )
    assertEquals(sessionExitedWithAbnormal, updatedSession!!.timestamp!!.time)
  }

  @Test
  fun `AbnormalExit hint keeps persisted unhandled session as abnormal`() {
    val cache = fixture.getSUT()

    val previousSessionFile = EnvelopeCache.getPreviousSessionFile(fixture.options.cacheDirPath!!)
    val session = createSession().apply { recordNonTerminatingUnhandledError() }
    fixture.options.serializer.serialize(session, previousSessionFile.bufferedWriter())

    val envelope = SentryEnvelope.from(fixture.options.serializer, SentryEvent(), null)
    val abnormalHint =
      object : AbnormalExit {
        override fun mechanism(): String = "abnormal_mechanism"

        override fun ignoreCurrentThread(): Boolean = false

        override fun timestamp(): Long = session.started!!.time + TimeUnit.HOURS.toMillis(1)
      }
    val hints = HintUtils.createWithTypeCheckHint(abnormalHint)
    cache.storeEnvelope(envelope, hints)

    val updatedSession =
      fixture.options.serializer.deserialize(
        previousSessionFile.bufferedReader(),
        Session::class.java,
      )
    assertEquals(State.Abnormal, updatedSession!!.status)
    assertEquals("abnormal_mechanism", updatedSession.abnormalMechanism)
    assertFalse(updatedSession.hasNonTerminatingUnhandledError())
  }

  @Test
  fun `when AbnormalExit happened before previous session start, does not mark as abnormal`() {
    val cache = fixture.getSUT()

    val previousSessionFile = EnvelopeCache.getPreviousSessionFile(fixture.options.cacheDirPath!!)
    val sessionStarted = Date(2023, 10, 1)
    val sessionExitedWithAbnormal = sessionStarted.time - TimeUnit.HOURS.toMillis(3)
    val session = createSession(sessionStarted)
    fixture.options.serializer.serialize(session, previousSessionFile.bufferedWriter())

    val envelope = SentryEnvelope.from(fixture.options.serializer, SentryEvent(), null)
    val abnormalHint =
      object : AbnormalExit {
        override fun mechanism(): String = "abnormal_mechanism"

        override fun ignoreCurrentThread(): Boolean = false

        override fun timestamp(): Long = sessionExitedWithAbnormal
      }
    val hints = HintUtils.createWithTypeCheckHint(abnormalHint)
    cache.storeEnvelope(envelope, hints)

    val updatedSession =
      fixture.options.serializer.deserialize(
        previousSessionFile.bufferedReader(),
        Session::class.java,
      )
    assertEquals(Ok, updatedSession!!.status)
    assertEquals(null, updatedSession.abnormalMechanism)
  }

  @Test
  fun `NativeCrashExit hint marks previous session as crashed with crash timestamp`() {
    val cache = fixture.getSUT()

    val previousSessionFile = EnvelopeCache.getPreviousSessionFile(fixture.options.cacheDirPath!!)
    val session = createSession()
    fixture.options.serializer.serialize(session, previousSessionFile.bufferedWriter())

    val nativeCrashTimestamp = session.started!!.time + TimeUnit.HOURS.toMillis(3)
    val envelope = SentryEnvelope.from(fixture.options.serializer, SentryEvent(), null)
    val nativeCrashHint = NativeCrashExit { nativeCrashTimestamp }
    val hints = HintUtils.createWithTypeCheckHint(nativeCrashHint)
    cache.storeEnvelope(envelope, hints)

    val updatedSession =
      fixture.options.serializer.deserialize(
        previousSessionFile.bufferedReader(),
        Session::class.java,
      )
    assertEquals(State.Crashed, updatedSession!!.status)
    assertEquals(nativeCrashTimestamp, updatedSession.timestamp!!.time)
  }

  @Test
  fun `NativeCrashExit hint keeps persisted unhandled session as crashed`() {
    val cache = fixture.getSUT()

    val previousSessionFile = EnvelopeCache.getPreviousSessionFile(fixture.options.cacheDirPath!!)
    val session = createSession().apply { recordNonTerminatingUnhandledError() }
    fixture.options.serializer.serialize(session, previousSessionFile.bufferedWriter())

    val nativeCrashTimestamp = session.started!!.time + TimeUnit.HOURS.toMillis(1)
    val envelope = SentryEnvelope.from(fixture.options.serializer, SentryEvent(), null)
    val hints = HintUtils.createWithTypeCheckHint(NativeCrashExit { nativeCrashTimestamp })
    cache.storeEnvelope(envelope, hints)

    val updatedSession =
      fixture.options.serializer.deserialize(
        previousSessionFile.bufferedReader(),
        Session::class.java,
      )
    assertEquals(State.Crashed, updatedSession!!.status)
    assertEquals(nativeCrashTimestamp, updatedSession.timestamp!!.time)
    assertFalse(updatedSession.hasNonTerminatingUnhandledError())
  }

  @Test
  fun `when NativeCrashExit happened before previous session start, does not mark as crashed`() {
    val cache = fixture.getSUT()

    val previousSessionFile = EnvelopeCache.getPreviousSessionFile(fixture.options.cacheDirPath!!)
    val session = createSession()
    val nativeCrashTimestamp = session.started!!.time - TimeUnit.HOURS.toMillis(3)
    fixture.options.serializer.serialize(session, previousSessionFile.bufferedWriter())

    val envelope = SentryEnvelope.from(fixture.options.serializer, SentryEvent(), null)
    val nativeCrashHint = NativeCrashExit { nativeCrashTimestamp }
    val hints = HintUtils.createWithTypeCheckHint(nativeCrashHint)
    cache.storeEnvelope(envelope, hints)

    val updatedSession =
      fixture.options.serializer.deserialize(
        previousSessionFile.bufferedReader(),
        Session::class.java,
      )
    assertEquals(Ok, updatedSession!!.status)
    assertTrue(nativeCrashTimestamp < updatedSession.started!!.time)
    assertTrue(nativeCrashTimestamp < updatedSession.timestamp!!.time)
  }

  @Test
  fun `failing to store returns false`() {
    val serializer = mock<ISerializer>()
    val envelope = SentryEnvelope.from(SentryOptions.empty().serializer, createSession(), null)

    whenever(serializer.serialize(same(envelope), any())).thenThrow(RuntimeException("forced ex"))

    val cache = fixture.getSUT { options -> options.setSerializer(serializer) }

    val didStore = cache.storeEnvelope(envelope, Hint())

    assertFalse(didStore)
  }

  private fun createSession(
    started: Date? = null,
    sessionId: String? = SentryUUID.generateSentryId(),
  ): Session =
    Session(
      Ok,
      started ?: DateUtils.getCurrentDateTime(),
      DateUtils.getCurrentDateTime(),
      0,
      "dis",
      sessionId,
      true,
      null,
      null,
      null,
      null,
      "env",
      "rel",
      null,
    )

  @Test
  fun `two items with the same event id can be stored side-by-side`() {
    val cache = fixture.getSUT()

    val eventId = SentryId()

    val envelopeA =
      SentryEnvelope.from(
        fixture.options.serializer,
        SentryEvent().apply { setEventId(eventId) },
        null,
      )

    val envelopeB =
      SentryEnvelope.from(
        fixture.options.serializer,
        SentryEvent().apply { setEventId(eventId) },
        null,
      )

    cache.store(envelopeA, Hint())
    cache.store(envelopeB, Hint())

    assertEquals(2, cache.directory.file.list()?.size)
  }

  @Test
  fun `movePreviousSession moves current session file to previous session file`() {
    val cache = fixture.getSUT()

    val currentSessionFile = EnvelopeCache.getCurrentSessionFile(fixture.options.cacheDirPath!!)
    val previousSessionFile = EnvelopeCache.getPreviousSessionFile(fixture.options.cacheDirPath!!)

    // Create a current session file
    currentSessionFile.createNewFile()
    currentSessionFile.writeText("current session content")

    assertTrue(currentSessionFile.exists())
    assertFalse(previousSessionFile.exists())

    // Call movePreviousSession directly
    cache.movePreviousSession(currentSessionFile, previousSessionFile)

    // Current file should be moved to previous
    assertFalse(currentSessionFile.exists())
    assertTrue(previousSessionFile.exists())
    assertEquals("current session content", previousSessionFile.readText())
  }

  @Test
  fun `movePreviousSession does nothing when current session file does not exist`() {
    val cache = fixture.getSUT()

    val currentSessionFile = EnvelopeCache.getCurrentSessionFile(fixture.options.cacheDirPath!!)
    val previousSessionFile = EnvelopeCache.getPreviousSessionFile(fixture.options.cacheDirPath!!)

    assertFalse(currentSessionFile.exists())
    assertFalse(previousSessionFile.exists())

    // Call movePreviousSession when no files exist
    cache.movePreviousSession(currentSessionFile, previousSessionFile)

    // Nothing should happen
    assertFalse(currentSessionFile.exists())
    assertFalse(previousSessionFile.exists())
  }

  @Test
  fun `movePreviousSession is idempotent wrt the previous session`() {
    val cache = fixture.getSUT()

    val currentSessionFile = EnvelopeCache.getCurrentSessionFile(fixture.options.cacheDirPath!!)
    val previousSessionFile = EnvelopeCache.getPreviousSessionFile(fixture.options.cacheDirPath!!)

    // Create a current session file
    currentSessionFile.createNewFile()
    currentSessionFile.writeText("session content from last run")

    assertTrue(currentSessionFile.exists())
    assertFalse(previousSessionFile.exists())

    // First call: moves session.json -> previous_session.json
    cache.movePreviousSession(currentSessionFile, previousSessionFile)

    assertFalse(currentSessionFile.exists())
    assertTrue(previousSessionFile.exists())
    assertEquals("session content from last run", previousSessionFile.readText())

    // Second call should be idempotent: previous_session.json should be preserved
    // This simulates the race where both MovePreviousSession runnable and
    // storeInternal (SessionStart) both call movePreviousSession
    cache.movePreviousSession(currentSessionFile, previousSessionFile)

    // previous_session.json should still exist with original content
    assertTrue(previousSessionFile.exists())
    assertEquals("session content from last run", previousSessionFile.readText())
  }

  @Test
  fun `movePreviousSession deletes file and moves session when previous session file already exists`() {
    val cache = fixture.getSUT()

    val currentSessionFile = EnvelopeCache.getCurrentSessionFile(fixture.options.cacheDirPath!!)
    val previousSessionFile = EnvelopeCache.getPreviousSessionFile(fixture.options.cacheDirPath!!)

    // Create both files
    currentSessionFile.createNewFile()
    currentSessionFile.writeText("current session content")
    previousSessionFile.createNewFile()
    previousSessionFile.writeText("existing previous content")

    assertTrue(currentSessionFile.exists())
    assertTrue(previousSessionFile.exists())

    // Call movePreviousSession when previous already exists
    cache.movePreviousSession(currentSessionFile, previousSessionFile)

    // Current session should be moved to previous
    assertFalse(currentSessionFile.exists())
    assertTrue(previousSessionFile.exists())
    assertEquals("current session content", previousSessionFile.readText())
  }

  @Test
  fun `persistCurrentSession before the init-time move keeps both sessions in place`() {
    val cache = fixture.getSUT()
    val currentSessionFile = EnvelopeCache.getCurrentSessionFile(fixture.options.cacheDirPath!!)
    val previousSessionFile = EnvelopeCache.getPreviousSessionFile(fixture.options.cacheDirPath!!)
    val lastRunSession = writeSession(currentSessionFile, createSession())
    val liveSession = createSession()

    // a hybrid SDK persists the live session before the executor runs MovePreviousSession
    cache.persistCurrentSession(liveSession)
    cache.movePreviousSession(currentSessionFile, previousSessionFile, scopesWith(liveSession))

    assertThat(readSessionId(previousSessionFile)).isEqualTo(lastRunSession.sessionId)
    assertThat(readSessionId(currentSessionFile)).isEqualTo(liveSession.sessionId)
  }

  @Test
  fun `SessionStart before the init-time move keeps both sessions in place`() {
    val cache = fixture.getSUT()
    val currentSessionFile = EnvelopeCache.getCurrentSessionFile(fixture.options.cacheDirPath!!)
    val previousSessionFile = EnvelopeCache.getPreviousSessionFile(fixture.options.cacheDirPath!!)
    val lastRunSession = writeSession(currentSessionFile, createSession())
    val liveSession = createSession()

    cache.storeEnvelope(
      SentryEnvelope.from(fixture.options.serializer, liveSession, null),
      HintUtils.createWithTypeCheckHint(SessionStartHint()),
    )
    cache.movePreviousSession(currentSessionFile, previousSessionFile, scopesWith(liveSession))

    assertThat(readSessionId(previousSessionFile)).isEqualTo(lastRunSession.sessionId)
    assertThat(readSessionId(currentSessionFile)).isEqualTo(liveSession.sessionId)
  }

  @Test
  fun `init-time move moves the last run's session when the live session is not written yet`() {
    val cache = fixture.getSUT()
    val currentSessionFile = EnvelopeCache.getCurrentSessionFile(fixture.options.cacheDirPath!!)
    val previousSessionFile = EnvelopeCache.getPreviousSessionFile(fixture.options.cacheDirPath!!)
    val lastRunSession = writeSession(currentSessionFile, createSession())

    cache.movePreviousSession(currentSessionFile, previousSessionFile, scopesWith(createSession()))

    assertThat(currentSessionFile.exists()).isFalse()
    assertThat(readSessionId(previousSessionFile)).isEqualTo(lastRunSession.sessionId)
  }

  @Test
  fun `init-time move without a live session moves the last run's session`() {
    val cache = fixture.getSUT()
    val currentSessionFile = EnvelopeCache.getCurrentSessionFile(fixture.options.cacheDirPath!!)
    val previousSessionFile = EnvelopeCache.getPreviousSessionFile(fixture.options.cacheDirPath!!)
    val lastRunSession = writeSession(currentSessionFile, createSession())

    cache.movePreviousSession(currentSessionFile, previousSessionFile, scopesWith(null))

    assertThat(currentSessionFile.exists()).isFalse()
    assertThat(readSessionId(previousSessionFile)).isEqualTo(lastRunSession.sessionId)
  }

  @Test
  fun `persistCurrentSession after the previous session was handled does not move an earlier session of this process`() {
    val cache = fixture.getSUT()
    val currentSessionFile = EnvelopeCache.getCurrentSessionFile(fixture.options.cacheDirPath!!)
    val previousSessionFile = EnvelopeCache.getPreviousSessionFile(fixture.options.cacheDirPath!!)
    cache.flushPreviousSession()
    // the earlier session's SessionEnd is still queued, so its file is still there
    writeSession(currentSessionFile, createSession())
    val nextSession = createSession()

    cache.persistCurrentSession(nextSession)

    assertThat(previousSessionFile.exists()).isFalse()
    assertThat(readSessionId(currentSessionFile)).isEqualTo(nextSession.sessionId)
  }

  @Test
  fun `failed move in persistCurrentSession still writes the live session for the init-time move to skip`() {
    val cache = fixture.getSUT()
    val currentSessionFile = EnvelopeCache.getCurrentSessionFile(fixture.options.cacheDirPath!!)
    val previousSessionFile = EnvelopeCache.getPreviousSessionFile(fixture.options.cacheDirPath!!)
    writeSession(currentSessionFile, createSession())
    // a non-empty directory where the previous session file belongs makes the move fail
    assertTrue(File(previousSessionFile, "blocker").mkdirs())
    val liveSession = createSession()

    cache.persistCurrentSession(liveSession)
    assertTrue(previousSessionFile.deleteRecursively())
    cache.movePreviousSession(currentSessionFile, previousSessionFile, scopesWith(liveSession))

    assertThat(previousSessionFile.exists()).isFalse()
    assertThat(readSessionId(currentSessionFile)).isEqualTo(liveSession.sessionId)
  }

  @Test
  fun `failed move and failed write in persistCurrentSession leave the file for a later move`() {
    val lastRunSession = createSession()
    val liveSession = createSession()
    val serializer = mock<ISerializer>()
    whenever(serializer.serialize(same(liveSession), any<Writer>()))
      .thenThrow(RuntimeException("forced ex"))
    whenever(serializer.deserialize(any(), eq(Session::class.java))).thenReturn(lastRunSession)
    val cache = fixture.getSUT { options -> options.setSerializer(serializer) }
    val currentSessionFile = EnvelopeCache.getCurrentSessionFile(fixture.options.cacheDirPath!!)
    val previousSessionFile = EnvelopeCache.getPreviousSessionFile(fixture.options.cacheDirPath!!)
    currentSessionFile.writeText("session content from last run")
    assertTrue(File(previousSessionFile, "blocker").mkdirs())

    cache.persistCurrentSession(liveSession)
    // the file is not deleted, because it is the last run's session. Here the throwing serializer
    // truncated it; a write that fails to open the file leaves it intact for the later move.
    assertThat(currentSessionFile.exists()).isTrue()

    assertTrue(previousSessionFile.deleteRecursively())
    cache.movePreviousSession(currentSessionFile, previousSessionFile, scopesWith(liveSession))

    assertThat(currentSessionFile.exists()).isFalse()
    assertThat(previousSessionFile.exists()).isTrue()
  }

  private fun writeSession(file: File, session: Session): Session {
    file.bufferedWriter().use { fixture.options.serializer.serialize(session, it) }
    return session
  }

  private fun readSessionId(file: File): String? =
    file.bufferedReader().use {
      fixture.options.serializer.deserialize(it, Session::class.java)?.sessionId
    }

  private fun scopesWith(session: Session?): IScopes {
    val scope = mock<IScope>()
    whenever(scope.session).thenReturn(session)
    val scopes = mock<IScopes>()
    doAnswer { (it.arguments[0] as ScopeCallback).run(scope) }
      .whenever(scopes)
      .configureScope(any<ScopeCallback>())
    return scopes
  }
}
