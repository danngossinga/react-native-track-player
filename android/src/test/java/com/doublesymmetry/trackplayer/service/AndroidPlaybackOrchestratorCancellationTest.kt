package com.doublesymmetry.trackplayer.service

import com.doublesymmetry.kotlinaudio.models.AudioPlayerState
import com.doublesymmetry.kotlinaudio.models.MediaType
import com.doublesymmetry.trackplayer.model.Track
import com.doublesymmetry.trackplayer.model.TrackAudioItem
import com.doublesymmetry.trackplayer.model.TrackQueueIds
import com.doublesymmetry.trackplayer.module.completePlaybackCommand
import com.doublesymmetry.trackplayer.utils.RejectionException
import com.google.android.exoplayer2.Player
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AndroidPlaybackOrchestratorCancellationTest {
    @Test
    fun pingPongCandidateFinalRebaseSeeksWithoutPreparingTheSameTrackAgain() = runTest {
        val engineA = FakeCrossfadeEngine("engineA")
        val engineB = FakeCrossfadeEngine("engineB")
        val orchestrator = AndroidPlaybackOrchestrator.forTesting(
            backgroundScope,
            RecordingOrchestratorDelegate(),
            engineA,
            engineB
        )
        val items = testItems(2)
        val queueStore = AndroidTrackQueue().apply { replaceWith(items) }
        val backend = PingPongPlaybackBackend(
            orchestrator,
            Any(),
            queueStore,
            PlaybackTransitionGenerationSidecar(),
            suspendControlSurface = {},
            resumeControlSurface = {},
            activateControlSurface = {},
            onCommitted = {},
            onDisposed = {}
        )
        val preview = PlaybackBackendSnapshot(
            queueIds = items.map { it.track.queueId.toString() },
            activeIndex = 0,
            activeTrackId = items[0].track.queueId.toString(),
            positionMs = 1_000L,
            playWhenReady = true,
            volume = 0.8f,
            rate = 1f,
            repeatMode = 0,
            transitionGeneration = 1L
        )
        try {
            backend.prepareSilently(preview)
            backend.restore(preview)
            assertEquals(1, engineA.prepareCalls)

            val finalSnapshot = preview.copy(positionMs = 4_000L)
            backend.prepareSilently(finalSnapshot)
            backend.restore(finalSnapshot)

            assertEquals(1, engineA.prepareCalls)
            assertEquals(4_000L, engineA.positionMs)
        } finally {
            backend.dispose()
        }
    }

    @Test
    fun removedActiveTrackPayloadResolvesExplicitPreviousTrackFromOldQueue() {
        val previousTrack = allocateTrack()

        val resolved = resolvePreviousTrackForPlaybackEvent(
            tracks = emptyList(),
            previousIndex = 0,
            explicitPreviousTrack = previousTrack
        )

        assertTrue(resolved === previousTrack)
    }

    // Djeeloo 2027-01-02 (lock screen): while a seek runs, the media session and progress read the
    // asked position, not the one the song is leaving (the session showed it at speed 0 until the
    // seek ended). iOS does the same through `currentTime`.
    @Test
    fun aSeekPublishesItsTargetWhileItRuns() = runTest {
        val engineA = FakeCrossfadeEngine("engineA")
        val engineB = FakeCrossfadeEngine("engineB")
        val delegate = RecordingOrchestratorDelegate()
        val orchestrator = AndroidPlaybackOrchestrator.forTesting(
            backgroundScope,
            delegate,
            engineA,
            engineB
        )
        try {
            orchestrator.setQueue(testItems(1))
            orchestrator.play()
            engineA.positionSource = { 12_000L }
            delegate.snapshots.clear()

            orchestrator.seekTo(40_000L)

            val seeking = delegate.snapshots.filter {
                it.orchestratorState == AndroidPlaybackOrchestratorState.SEEKING
            }
            assertTrue(seeking.isNotEmpty())
            assertTrue(seeking.all { it.positionMs == 40_000L })
        } finally {
            orchestrator.release()
        }
    }

    // Greptile on fork PR 46: a seek after a stop prepares the song again first (LOADING), where
    // the engine reports its reset position (0 here); the target is published then too. A later
    // LOADING that is not a seek (a play after another stop) reads the engine again.
    @Test
    fun aSeekAfterAStopPublishesItsTargetWhileTheSongLoads() = runTest {
        val engineA = FakeCrossfadeEngine("engineA")
        val engineB = FakeCrossfadeEngine("engineB")
        val delegate = RecordingOrchestratorDelegate()
        val orchestrator = AndroidPlaybackOrchestrator.forTesting(
            backgroundScope,
            delegate,
            engineA,
            engineB
        )
        try {
            orchestrator.setQueue(testItems(1))
            orchestrator.play()
            orchestrator.stop()
            engineA.positionSource = { 0L }
            delegate.snapshots.clear()

            orchestrator.seekTo(40_000L)

            val loading = delegate.snapshots.filter {
                it.orchestratorState == AndroidPlaybackOrchestratorState.LOADING
            }
            assertTrue(loading.isNotEmpty())
            assertTrue(loading.all { it.positionMs == 40_000L })

            orchestrator.stop()
            delegate.snapshots.clear()
            orchestrator.play()

            val loadingAgain = delegate.snapshots.filter {
                it.orchestratorState == AndroidPlaybackOrchestratorState.LOADING
            }
            assertTrue(loadingAgain.isNotEmpty())
            assertTrue(loadingAgain.all { it.positionMs == 0L })
        } finally {
            orchestrator.release()
        }
    }

    @Test
    fun remappingRetainedActiveTrackPublishesItsNewIndexExactlyOnce() = runTest {
        val engineA = FakeCrossfadeEngine("engineA")
        val engineB = FakeCrossfadeEngine("engineB")
        val delegate = RecordingOrchestratorDelegate()
        val orchestrator = AndroidPlaybackOrchestrator.forTesting(
            backgroundScope,
            delegate,
            engineA,
            engineB
        )
        try {
            val original = testItems(2)
            orchestrator.setQueue(original)
            orchestrator.play()
            orchestrator.skip(1)
            orchestrator.seekTo(2_345L)
            delegate.activeTrackChanges.clear()
            delegate.snapshots.clear()

            orchestrator.setQueue(listOf(original[1]))

            assertEquals(
                listOf(
                    ActiveTrackChange(
                        index = 0,
                        previousIndex = 1,
                        oldPositionMs = 2_345L,
                        previousItem = original[1]
                    )
                ),
                delegate.activeTrackChanges
            )
            val snapshot = orchestrator.snapshot()
            assertEquals(0, snapshot.currentIndex)
            assertTrue(snapshot.currentItem === original[1])
            assertEquals(snapshot, delegate.snapshots.last())
        } finally {
            orchestrator.release()
        }
    }

    // Djeeloo DJE-313 (2026-12-28): when the playing song comes back as another object, the
    // queue sync finds it again by its queue id. Ids taken from the clock were shared by a whole
    // album made in the same millisecond, the match was refused and the song stopped. (A change
    // of metadata alone keeps the same Track and takes a short path that needs no id: see
    // relabellingKeepsAnArmedFadeAndThePreparedSong.)
    @Test
    fun replacingThePlayingItemKeepsItPlayingOnlyWhenQueueIdsAreUnique() = runTest {
        for (unique in listOf(true, false)) {
            val orchestrator = AndroidPlaybackOrchestrator.forTesting(
                backgroundScope,
                RecordingOrchestratorDelegate(),
                FakeCrossfadeEngine("engineA"),
                FakeCrossfadeEngine("engineB")
            )
            try {
                val items = testItems(3)
                items.forEach { it.track.setQueueId(if (unique) TrackQueueIds.next() else 42L) }
                orchestrator.setQueue(items)
                orchestrator.play()
                orchestrator.skip(1)

                // Another Track object with the same queue id: the full queue sync runs and
                // finds the playing song by that id.
                val sameId = allocateTrack().also { it.setQueueId(items[1].track.queueId) }
                val renamed = items[1].copy(track = sameId, title = "Renamed")
                orchestrator.setQueue(listOf(items[0], renamed, items[2]))

                val snapshot = orchestrator.snapshot()
                if (unique) {
                    assertEquals(1, snapshot.currentIndex)
                    assertTrue(snapshot.currentItem === renamed)
                    assertTrue(snapshot.playWhenReady)
                } else {
                    // The old shared id: the song was stopped (the bug this test keeps away).
                    assertEquals(-1, snapshot.currentIndex)
                    assertFalse(snapshot.playWhenReady)
                }
            } finally {
                orchestrator.release()
            }
        }
    }

    // Djeeloo device check 2 (2026-12-27), review round 1: after the stall watchdog pauses a play
    // whose engine failed (servers unreachable), the fan's next play must load the track again
    // where it stopped; reusing the dead ExoPlayer rejected crossfade_engine_error forever.
    @Test
    fun playAfterTheActiveEngineFailedLoadsTheTrackAgainWhereItStopped() = runTest {
        val engineA = FakeCrossfadeEngine("engineA")
        val engineB = FakeCrossfadeEngine("engineB")
        val orchestrator = AndroidPlaybackOrchestrator.forTesting(
            backgroundScope,
            RecordingOrchestratorDelegate(),
            engineA,
            engineB
        )
        try {
            orchestrator.setQueue(testItems(2))
            orchestrator.play()
            orchestrator.seekTo(12_000L)
            val prepares = engineA.prepareCalls
            engineA.playerErrorMessage = "Source error"
            orchestrator.pause()

            orchestrator.play()

            assertEquals(prepares + 1, engineA.prepareCalls)
            assertNull(engineA.playerErrorMessage)
            assertEquals(12_000L, engineA.positionMs)
            assertEquals(AndroidPlaybackOrchestratorState.PLAYING_SINGLE, orchestrator.snapshot().orchestratorState)
        } finally {
            orchestrator.release()
        }
    }

    // DJE-304 / one player for every mode (Dan 2026-12-30): the crossfade player said nothing when
    // the playing song failed (an expired preview link), so the app never asked for a new one.
    @Test
    fun aSongFailingWhilePlayingIsReportedOnceAndPutsThePlayerInError() = runTest {
        val engineA = FakeCrossfadeEngine("engineA")
        val engineB = FakeCrossfadeEngine("engineB")
        val delegate = RecordingOrchestratorDelegate()
        val orchestrator = AndroidPlaybackOrchestrator.forTesting(backgroundScope, delegate, engineA, engineB)
        try {
            orchestrator.setQueue(testItems(2))
            orchestrator.play()
            assertTrue(delegate.playbackErrors.isEmpty())

            engineA.playerErrorMessage = "Response code: 403"
            advanceTimeBy(300L)
            runCurrent()

            assertEquals(listOf(AndroidPlaybackOrchestrator.GENERIC_ENGINE_ERROR_CODE to "Response code: 403"), delegate.playbackErrors)
            assertEquals(AndroidPlaybackOrchestratorState.ERROR, orchestrator.state)
            assertEquals(AudioPlayerState.ERROR, delegate.playbackStates.last())

            advanceTimeBy(2_000L)
            runCurrent()
            assertEquals(1, delegate.playbackErrors.size)
        } finally {
            orchestrator.release()
        }
    }

    @Test
    fun aSongThatFailsAgainAfterAReloadIsReportedAgain() = runTest {
        val engineA = FakeCrossfadeEngine("engineA")
        val engineB = FakeCrossfadeEngine("engineB")
        val delegate = RecordingOrchestratorDelegate()
        val orchestrator = AndroidPlaybackOrchestrator.forTesting(backgroundScope, delegate, engineA, engineB)
        try {
            orchestrator.setQueue(testItems(2))
            orchestrator.play()
            engineA.playerErrorMessage = "Response code: 403"
            advanceTimeBy(300L)
            runCurrent()

            // The play loads the song again; it fails again within the same monitor tick.
            orchestrator.play()
            engineA.playerErrorMessage = "Response code: 403"
            advanceTimeBy(300L)
            runCurrent()

            assertEquals(2, delegate.playbackErrors.size)
        } finally {
            orchestrator.release()
        }
    }

    @Test
    fun aSkipWhoseSongFailsToLoadIsReportedWithTheEngineCode() = runTest {
        val engineA = FakeCrossfadeEngine("engineA")
        val engineB = FakeCrossfadeEngine("engineB")
        val delegate = RecordingOrchestratorDelegate()
        val orchestrator = AndroidPlaybackOrchestrator.forTesting(backgroundScope, delegate, engineA, engineB)
        try {
            orchestrator.setQueue(testItems(3))
            orchestrator.play()
            engineA.failNextPrepare = "android-io-bad-http-status" to "Response code: 410"
            engineB.failNextPrepare = "android-io-bad-http-status" to "Response code: 410"

            val failure = runCatching { orchestrator.skip(2) }.exceptionOrNull()
            advanceTimeBy(300L)
            runCurrent()

            assertTrue(failure is RejectionException)
            assertEquals(2, orchestrator.currentIndex)
            assertEquals(listOf("android-io-bad-http-status" to "Response code: 410"), delegate.playbackErrors)
            assertEquals(AndroidPlaybackOrchestratorState.ERROR, orchestrator.state)
        } finally {
            orchestrator.release()
        }
    }

    // Greptile (PR #37): a load of a song outside the queue that fails must still make it the
    // active track before `playback-error`, or the app renews the link of the song before.
    @Test
    fun aLoadWhoseSongFailsMakesItTheActiveTrackBeforeTheError() = runTest {
        val engineA = FakeCrossfadeEngine("engineA")
        val engineB = FakeCrossfadeEngine("engineB")
        val delegate = RecordingOrchestratorDelegate()
        val orchestrator = AndroidPlaybackOrchestrator.forTesting(backgroundScope, delegate, engineA, engineB)
        try {
            val items = testItems(2)
            // Own queue ids: the song loaded must not be found in the queue (load's other path).
            items.forEach { it.track.setQueueId(TrackQueueIds.next()) }
            orchestrator.setQueue(listOf(items[0]))
            orchestrator.play()
            runCurrent()
            delegate.activeTrackChanges.clear()
            engineA.failNextPrepare = "android-io-bad-http-status" to "Response code: 410"
            engineB.failNextPrepare = "android-io-bad-http-status" to "Response code: 410"

            val failure = runCatching { orchestrator.load(items[1]) }.exceptionOrNull()
            advanceTimeBy(300L)
            runCurrent()

            assertTrue(failure is RejectionException)
            assertEquals(listOf(0), delegate.activeTrackChanges.map { it.index })
            assertTrue(orchestrator.snapshot().currentItem === items[1])
            assertEquals(listOf("android-io-bad-http-status" to "Response code: 410"), delegate.playbackErrors)
        } finally {
            orchestrator.release()
        }
    }

    @Test
    fun replacingQueueWithoutStableCurrentIdentityStopsAndClearsActiveTrack() = runTest {
        val engineA = FakeCrossfadeEngine("engineA")
        val engineB = FakeCrossfadeEngine("engineB")
        val delegate = RecordingOrchestratorDelegate()
        val orchestrator = AndroidPlaybackOrchestrator.forTesting(
            backgroundScope,
            delegate,
            engineA,
            engineB
        )
        try {
            val original = testItems(2)
            orchestrator.setQueue(original)
            orchestrator.play()
            orchestrator.seekTo(4_321L)
            delegate.activeTrackChanges.clear()
            delegate.snapshots.clear()

            orchestrator.setQueue(testItems(2))

            val snapshot = orchestrator.snapshot()
            assertEquals(-1, snapshot.currentIndex)
            assertNull(snapshot.currentItem)
            assertFalse(snapshot.playWhenReady)
            assertEquals(AndroidPlaybackOrchestratorState.STOPPED, snapshot.orchestratorState)
            assertEquals(AudioPlayerState.STOPPED, snapshot.playbackState)
            assertEquals(
                listOf(
                    ActiveTrackChange(
                        null,
                        previousIndex = 0,
                        oldPositionMs = 4_321L,
                        previousItem = original[0]
                    )
                ),
                delegate.activeTrackChanges
            )
            assertTrue(delegate.snapshots.isNotEmpty())
            assertEquals(snapshot, delegate.snapshots.last())
            assertFalse(engineA.isPreparedFor(original[0]))
            assertFalse(engineB.isPreparedFor(original[1]))
        } finally {
            orchestrator.release()
        }
    }

    @Test
    fun replacingQueueInvalidatesBlockedPreloadAndRejectsItsLatePreparation() = runTest {
        val engineA = FakeCrossfadeEngine("engineA")
        val engineB = FakeCrossfadeEngine("engineB")
        val delegate = RecordingOrchestratorDelegate()
        val orchestrator = AndroidPlaybackOrchestrator.forTesting(
            backgroundScope,
            delegate,
            engineA,
            engineB
        )
        val blockedPreload = PrepareBlock(swallowCancellationUntilReleased = true)
        val blockedMaintenanceRelease = CompletableDeferred<Unit>()
        val blockedMaintenance = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) {
                    blockedMaintenanceRelease.await()
                }
            }
        }
        try {
            val original = testItems(2)
            engineB.blockNextPrepare = blockedPreload
            orchestrator.setQueue(original)
            orchestrator.play()
            runCurrent()
            assertTrue(blockedPreload.entered.isCompleted)
            val oldPreloadJob = requireNotNull(orchestrator.privateField("preloadJob") as? kotlinx.coroutines.Job)
            val replacementNext = testItems(1).single()
            orchestrator.setPrivateField("standbyMaintenanceJob", blockedMaintenance)

            orchestrator.setQueue(listOf(original[0], replacementNext))
            runCurrent()
            val cancellationObserved = blockedPreload.cancellationObserved.isCompleted
            val oldPreloadWasCancelled = oldPreloadJob.isCancelled
            val oldMaintenanceWasCancelled = blockedMaintenance.isCancelled

            blockedPreload.release.complete(Unit)
            runCurrent()
            assertFalse(engineB.isPreparedFor(replacementNext))
            blockedMaintenanceRelease.complete(Unit)
            runCurrent()

            assertTrue(cancellationObserved)
            assertTrue(oldPreloadWasCancelled)
            assertTrue(oldMaintenanceWasCancelled)
            assertFalse(engineB.isPreparedFor(original[1]))
            assertTrue(engineB.isPreparedFor(replacementNext))
            assertEquals(1, orchestrator.privateField("preloadTargetIndex"))
            val snapshot = orchestrator.snapshot()
            assertEquals(0, snapshot.currentIndex)
            assertTrue(snapshot.playWhenReady)
            assertEquals(AndroidPlaybackOrchestratorState.PLAYING_SINGLE, snapshot.orchestratorState)
        } finally {
            blockedPreload.release.complete(Unit)
            blockedMaintenanceRelease.complete(Unit)
            orchestrator.release()
        }
    }

    @Test
    fun settleDuringBlockedSkipRejectsLateCompletionAndLeavesStableSnapshot() = runTest {
        val engineA = FakeCrossfadeEngine("engineA")
        val engineB = FakeCrossfadeEngine("engineB")
        val delegate = RecordingOrchestratorDelegate()
        val orchestrator = AndroidPlaybackOrchestrator.forTesting(
            backgroundScope,
            delegate,
            engineA,
            engineB
        )
        try {
            val items = testItems(2)
            orchestrator.setQueue(items)
            orchestrator.play()
            runCurrent()

            val blockedPrepare = PrepareBlock(swallowCancellationUntilReleased = true)
            engineA.blockNextPrepare = blockedPrepare
            var bridgeResolveCount = 0
            val bridgeFailures = mutableListOf<Exception>()
            val skip = async(start = CoroutineStart.UNDISPATCHED) {
                completePlaybackCommand(
                    operation = { orchestrator.skip(1) },
                    resolve = { bridgeResolveCount += 1 },
                    reject = { bridgeFailures += it }
                )
            }
            blockedPrepare.entered.await()
            val ticket = requireNotNull(engineA.lastPrepareTicket)
            assertEquals(AndroidPlaybackOrchestratorState.LOADING, orchestrator.state)

            orchestrator.settleActiveTransition()
            blockedPrepare.cancellationObserved.await()
            val settled = orchestrator.snapshot()
            assertEquals(1, settled.currentIndex)
            assertEquals(AndroidPlaybackOrchestratorState.STOPPED, settled.orchestratorState)
            assertEquals(AudioPlayerState.STOPPED, settled.playbackState)
            assertFalse(settled.playWhenReady)
            assertEquals(1, ticket.cancellationCount)
            assertEquals(0, bridgeResolveCount)
            assertTrue(bridgeFailures.isEmpty())

            blockedPrepare.release.complete(Unit)
            runCurrent()
            skip.await()
            assertEquals(0, bridgeResolveCount)
            assertEquals(1, bridgeFailures.size)
            assertTrue(bridgeFailures.single() is RejectionException)
            assertEquals("cancelled", (bridgeFailures.single() as RejectionException).code)
            blockedPrepare.release.complete(Unit)
            runCurrent()
            assertEquals(1, bridgeFailures.size)
            assertEquals(1, orchestrator.currentIndex)
            assertEquals(AndroidPlaybackOrchestratorState.STOPPED, orchestrator.state)
            assertFalse(delegate.playbackStates.contains(AudioPlayerState.ERROR))
            assertTrue(delegate.playbackErrors.isEmpty())
        } finally {
            orchestrator.release()
        }
    }

    @Test
    fun cancelledCrossfadePrepareNeverPublishesPreparedMarkers() = runTest {
        val engineA = FakeCrossfadeEngine("engineA")
        val engineB = FakeCrossfadeEngine("engineB")
        val delegate = RecordingOrchestratorDelegate()
        val orchestrator = AndroidPlaybackOrchestrator.forTesting(
            backgroundScope,
            delegate,
            engineA,
            engineB
        )
        try {
            orchestrator.setQueue(testItems(3))
            orchestrator.play()
            runCurrent()
            orchestrator.skip(1)
            runCurrent()

            val blockedPrepare = PrepareBlock(swallowCancellationUntilReleased = true)
            engineB.blockNextPrepare = blockedPrepare
            supervisorScope {
                val preparation = async(start = CoroutineStart.UNDISPATCHED) {
                    orchestrator.crossFadePrepare(previous = true, seekTo = 3.0)
                }
                blockedPrepare.entered.await()

                // A normal command supersedes the operation ticket but does not call
                // cancelCrossfade(), so stale prepared markers cannot be hidden by cleanup.
                orchestrator.play()
                runCurrent()
                blockedPrepare.cancellationObserved.await()

                assertNull(orchestrator.privateField("preparedCrossfadeFromIndex"))
                assertNull(orchestrator.privateField("preparedCrossfadeToIndex"))
                assertEquals(0L, orchestrator.privateField("preparedCrossfadeSeekToMs"))

                blockedPrepare.release.complete(Unit)
                runCurrent()
                val error = runCatching { preparation.await() }.exceptionOrNull()
                assertTrue(error is RejectionException)
                assertEquals("cancelled", (error as RejectionException).code)
                assertNull(orchestrator.privateField("preparedCrossfadeFromIndex"))
                assertNull(orchestrator.privateField("preparedCrossfadeToIndex"))
                assertFalse(delegate.playbackStates.contains(AudioPlayerState.ERROR))
                // The cancelled preparation is reported with an event (like iOS), never as prepared.
                assertEquals(
                    listOf(CrossfadeEvent("cancelled", 1, 0, "superseded")),
                    delegate.crossfadeEvents.filter { it.state == "cancelled" || it.state == "prepared" }
                )
            }
        } finally {
            orchestrator.release()
        }
    }

    @Test
    fun songsAppendedDuringACrossfadePrepareLeaveThePlayingSongAlone() = runTest {
        // Djeeloo phone proof 2026-12-27: songs appended right after a fade, while the JS library
        // prepared the next fade, stopped the playing song and loaded it again (about 120 ms of
        // silence). As on iOS, only the standby preparation is dropped.
        val engineA = FakeCrossfadeEngine("engineA")
        val engineB = FakeCrossfadeEngine("engineB")
        val delegate = RecordingOrchestratorDelegate()
        val orchestrator = AndroidPlaybackOrchestrator.forTesting(
            backgroundScope,
            delegate,
            engineA,
            engineB
        )
        try {
            val items = testItems(2)
            orchestrator.setQueue(items)
            orchestrator.play()
            runCurrent()
            val preparesBefore = engineA.prepareCalls
            // Right after a fade the standby engine holds nothing: the preparation loads the next
            // song (otherwise it returns at once, the automatic preload having loaded it).
            engineB.reset()

            val blockedPrepare = PrepareBlock(swallowCancellationUntilReleased = false)
            engineB.blockNextPrepare = blockedPrepare
            supervisorScope {
                val preparation = async(start = CoroutineStart.UNDISPATCHED) {
                    orchestrator.crossFadePrepare()
                }
                blockedPrepare.entered.await()

                // The add keeps the same item objects (PingPongPlaybackBackend.add).
                orchestrator.setQueue(items + testItems(1))
                runCurrent()

                assertEquals(0, orchestrator.currentIndex)
                assertEquals(AndroidPlaybackOrchestratorState.PLAYING_SINGLE, orchestrator.state)
                assertTrue(orchestrator.snapshot().playWhenReady)
                assertTrue(engineA.isReady)
                assertEquals(preparesBefore, engineA.prepareCalls)
                assertFalse(delegate.playbackStates.contains(AudioPlayerState.STOPPED))
                val error = runCatching { preparation.await() }.exceptionOrNull()
                assertTrue(error is RejectionException)
                assertEquals(
                    listOf(CrossfadeEvent("cancelled", 0, 1, "queue")),
                    delegate.crossfadeEvents.filter { it.state == "cancelled" || it.state == "prepared" }
                )
            }
        } finally {
            orchestrator.release()
        }
    }

    @Test
    fun songsAppendedWhileAPrepareWaitsForTheCancelledPreloadGiveTheStateBack() =
        appendWhilePrepareWaitsForPreload(swallowCancellation = false)

    @Test
    fun songsAppendedWhileAPrepareWaitsForASlowCancelledPreloadGiveTheStateBack() =
        appendWhilePrepareWaitsForPreload(swallowCancellation = true)

    // Review round 1: the add lands while crossFadePrepare still waits for the automatic preload
    // it cancelled (state PRELOADING_NEXT). The playing song goes on, and the state must not stay
    // PRELOADING_NEXT, where the end of the song is never noticed.
    private fun appendWhilePrepareWaitsForPreload(swallowCancellation: Boolean) = runTest {
        val engineA = FakeCrossfadeEngine("engineA")
        val engineB = FakeCrossfadeEngine("engineB")
        val delegate = RecordingOrchestratorDelegate()
        val orchestrator = AndroidPlaybackOrchestrator.forTesting(
            backgroundScope,
            delegate,
            engineA,
            engineB
        )
        val blockedPreload = PrepareBlock(swallowCancellationUntilReleased = swallowCancellation)
        try {
            val items = testItems(2)
            engineB.blockNextPrepare = blockedPreload
            orchestrator.setQueue(items)
            orchestrator.play()
            runCurrent()
            assertEquals(AndroidPlaybackOrchestratorState.PRELOADING_NEXT, orchestrator.state)
            supervisorScope {
                val preparation = async(start = CoroutineStart.UNDISPATCHED) {
                    orchestrator.crossFadePrepare()
                }
                orchestrator.setQueue(items + testItems(1))
                runCurrent()
                blockedPreload.release.complete(Unit)
                runCurrent()
                runCatching { preparation.await() }
                testScheduler.advanceTimeBy(30_000)
                runCurrent()
                assertEquals(AndroidPlaybackOrchestratorState.PLAYING_SINGLE, orchestrator.state)
                assertTrue(orchestrator.snapshot().playWhenReady)
                assertFalse(delegate.playbackStates.contains(AudioPlayerState.STOPPED))
            }
        } finally {
            blockedPreload.release.complete(Unit)
            orchestrator.release()
        }
    }

    @Test
    fun refusedCrossfadePrepareLeavesALoadingSkipToFinish() = runTest {
        // A skip from the lock screen, a headset or the notification is still loading the next song
        // when the JS library, seeing the track change, asks to prepare the following crossfade.
        // The preparation is refused (playback is not active yet); it must not cancel the skip,
        // which would leave the player loading in silence.
        val engineA = FakeCrossfadeEngine("engineA")
        val engineB = FakeCrossfadeEngine("engineB")
        val delegate = RecordingOrchestratorDelegate()
        val orchestrator = AndroidPlaybackOrchestrator.forTesting(
            backgroundScope,
            delegate,
            engineA,
            engineB
        )
        try {
            orchestrator.setQueue(testItems(3))
            orchestrator.play()
            runCurrent()

            val blockedPrepare = PrepareBlock(swallowCancellationUntilReleased = false)
            engineA.blockNextPrepare = blockedPrepare
            supervisorScope {
                val skip = async(start = CoroutineStart.UNDISPATCHED) { orchestrator.skip(1) }
                blockedPrepare.entered.await()
                val skipTicket = requireNotNull(engineA.lastPrepareTicket)
                assertEquals(AndroidPlaybackOrchestratorState.LOADING, orchestrator.state)

                val refused = runCatching { orchestrator.crossFadePrepare() }.exceptionOrNull()
                assertTrue(refused is RejectionException)
                assertEquals("crossfade_not_playing", (refused as RejectionException).code)
                assertEquals(0, skipTicket.cancellationCount)
                assertFalse(blockedPrepare.cancellationObserved.isCompleted)

                // The skip finishes loading and plays the new song.
                skip.await()
                assertEquals(1, orchestrator.currentIndex)
                assertEquals(AndroidPlaybackOrchestratorState.PLAYING_SINGLE, orchestrator.state)
                assertTrue(orchestrator.snapshot().playWhenReady)
                assertEquals(
                    listOf(CrossfadeEvent("cancelled", 1, 2, "not_playing")),
                    delegate.crossfadeEvents.filter { it.state == "cancelled" }
                )
            }
        } finally {
            orchestrator.release()
        }
    }

    @Test
    fun everyLoadUsesTheLoadTimeoutSetAtThatMoment() = runTest {
        val engineA = FakeCrossfadeEngine("engineA")
        val engineB = FakeCrossfadeEngine("engineB")
        val orchestrator = AndroidPlaybackOrchestrator.forTesting(
            backgroundScope,
            RecordingOrchestratorDelegate(),
            engineA,
            engineB
        )
        try {
            // The service's setting, read at each load and seek: the first load, the song loaded by
            // a skip, the next one preloaded on the standby engine and a seek use it, and a new
            // value applies to the next one.
            var setting = 9_000L
            orchestrator.prepareTimeoutMs = { setting }
            orchestrator.setQueue(testItems(3))
            orchestrator.play()
            runCurrent()
            assertEquals(9_000L, engineA.lastPrepareTimeoutMs)

            setting = 12_000L
            val standbyLoads = engineB.prepareCalls
            orchestrator.skip(1)
            runCurrent()
            assertEquals(12_000L, engineA.lastPrepareTimeoutMs)
            assertTrue(engineB.prepareCalls > standbyLoads)
            assertEquals(12_000L, engineB.lastPrepareTimeoutMs)
            setting = 30_000L
            orchestrator.skip(0)
            runCurrent()
            assertEquals(30_000L, engineA.lastPrepareTimeoutMs)
            setting = 40_000L
            orchestrator.seekTo(20_000L)
            runCurrent()
            assertEquals(40_000L, engineA.lastSeekTimeoutMs)
        } finally {
            orchestrator.release()
        }
    }

    @Test
    fun theNextSongIsPreloadedOnlyOnceTheLoadedOnePlaysAsOnIOS() = runTest {
        val engineA = FakeCrossfadeEngine("engineA")
        val engineB = FakeCrossfadeEngine("engineB")
        val orchestrator = AndroidPlaybackOrchestrator.forTesting(
            backgroundScope,
            RecordingOrchestratorDelegate(),
            engineA,
            engineB
        )
        try {
            // A queue loaded paused (what the app does before play): the standby engine stays
            // idle, so nothing competes with the first song's start.
            orchestrator.setQueue(testItems(3))
            orchestrator.skip(0)
            runCurrent()
            assertEquals(1, engineA.prepareCalls)
            assertEquals(0, engineB.prepareCalls)
            assertEquals(AndroidPlaybackOrchestratorState.PAUSED, orchestrator.snapshot().orchestratorState)

            // Once it plays, the next song is preloaded.
            orchestrator.play()
            runCurrent()
            assertEquals(1, engineA.prepareCalls)
            assertEquals(1, engineB.prepareCalls)
            assertEquals(1, orchestrator.privateField("preloadTargetIndex"))
        } finally {
            orchestrator.release()
        }
    }

    @Test
    fun secondCrossfadeRejectsWithoutCancellingFirstAndPauseEmitsOneTerminalEvent() = runTest {
        val engineA = FakeCrossfadeEngine("engineA")
        val engineB = FakeCrossfadeEngine("engineB")
        val delegate = RecordingOrchestratorDelegate()
        val orchestrator = AndroidPlaybackOrchestrator.forTesting(
            backgroundScope,
            delegate,
            engineA,
            engineB
        )
        try {
            orchestrator.setQueue(testItems(2))
            orchestrator.play()
            runCurrent()

            supervisorScope {
                val first = async(start = CoroutineStart.UNDISPATCHED) {
                    orchestrator.crossFade(waitUntil = 30_000.0)
                }
                assertEquals(1, delegate.crossfadeEvents.count { it.state == "scheduled" })

                // A second call whose start is still ahead is refused. (One with its start already
                // reached starts the armed fade instead: see manualNextStartsTheArmedCrossfadeImmediately.)
                val secondError = runCatching {
                    orchestrator.crossFade(waitUntil = 40_000.0)
                }.exceptionOrNull()
                assertTrue(secondError is RejectionException)
                assertEquals("crossfade_in_progress", (secondError as RejectionException).code)
                assertTrue(first.isActive)
                assertEquals(0, delegate.crossfadeEvents.count { it.state == "cancelled" })

                orchestrator.pause()
                runCurrent()
                val firstError = runCatching { first.await() }.exceptionOrNull()
                assertTrue(firstError is RejectionException)
                assertEquals("cancelled", (firstError as RejectionException).code)
            }

            assertEquals(1, delegate.crossfadeEvents.count { it.state == "cancelled" })
            assertEquals(AndroidPlaybackOrchestratorState.PAUSED, orchestrator.state)
            assertFalse(delegate.playbackStates.contains(AudioPlayerState.ERROR))
            assertTrue(delegate.playbackErrors.isEmpty())
        } finally {
            orchestrator.release()
        }
    }

    // Bug seen in the Djeeloo app (Android): after a completed crossfade, the player schedules a
    // "standby maintenance" for later in the song. The JS player arms the next crossfade right away,
    // which changes the crossfade run id. When the maintenance woke up it threw "Crossfade was
    // cancelled." outside any caller, and the app crashed. It must now step aside quietly.
    @Test
    fun standbyMaintenanceStepsAsideWhenTheNextCrossfadeIsAlreadyScheduled() = runTest {
        val engineA = FakeCrossfadeEngine("engineA")
        val engineB = FakeCrossfadeEngine("engineB")
        val delegate = RecordingOrchestratorDelegate()
        // The app runs the orchestrator in MainScope, where an exception thrown by a background
        // job crashes the process. Record such exceptions here so the test fails on them explicitly.
        val uncaught = mutableListOf<Throwable>()
        val scope = CoroutineScope(
            backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext[Job]) +
                CoroutineExceptionHandler { _, error -> uncaught += error }
        )
        val orchestrator = AndroidPlaybackOrchestrator.forTesting(
            scope,
            delegate,
            engineA,
            engineB
        )
        try {
            orchestrator.setQueue(testItems(3))
            orchestrator.play()
            runCurrent()

            // First crossfade (0 -> 1) runs to the end: the maintenance is scheduled for later.
            orchestrator.crossFade(fadeDuration = 1_000.0)
            assertEquals(1, delegate.crossfadeEvents.count { it.state == "completed" })
            assertTrue(orchestrator.privateField("standbyMaintenanceJob") != null)

            supervisorScope {
                // The next crossfade (1 -> 2) is armed right away and waits for the end of the song.
                val next = async(start = CoroutineStart.UNDISPATCHED) {
                    orchestrator.crossFade(fadeDuration = 1_000.0, waitUntil = 59_000.0)
                }
                assertEquals(2, delegate.crossfadeEvents.count { it.state == "scheduled" })

                // Let the maintenance wake up (it waits about 50 s here): it must not throw.
                testScheduler.advanceTimeBy(55_000)
                runCurrent()
                assertTrue(next.isActive)

                orchestrator.pause()
                runCurrent()
                runCatching { next.await() }
            }
            assertTrue(delegate.playbackErrors.isEmpty())
            assertTrue("background job threw: $uncaught", uncaught.isEmpty())
        } finally {
            orchestrator.release()
        }
    }

    // Manual "next" while the automatic fade is armed and waiting for the end of the song: JS
    // calls crossFade again with waitUntil already reached. Android used to refuse it
    // (crossfade_in_progress) so "next" did nothing until the planned start; it must now start
    // the armed fade right away, as iOS does.
    @Test
    fun manualNextStartsTheArmedCrossfadeImmediately() = runTest {
        val engineA = FakeCrossfadeEngine("engineA")
        val engineB = FakeCrossfadeEngine("engineB")
        val delegate = RecordingOrchestratorDelegate()
        val orchestrator = AndroidPlaybackOrchestrator.forTesting(
            backgroundScope,
            delegate,
            engineA,
            engineB
        )
        try {
            orchestrator.setQueue(testItems(2))
            orchestrator.play()
            runCurrent()

            supervisorScope {
                val armed = async(start = CoroutineStart.UNDISPATCHED) {
                    orchestrator.crossFade(fadeDuration = 1_000.0, waitUntil = 50_000.0)
                }
                assertEquals(1, delegate.crossfadeEvents.count { it.state == "scheduled" })
                val startedAt = testScheduler.currentTime

                // The forced start resolves at once and does not report an error.
                orchestrator.crossFade(fadeDuration = 1_000.0, waitUntil = 0.0)
                armed.await()

                assertTrue(delegate.crossfadeEvents.none { it.errorCode == "crossfade_in_progress" })
                assertEquals(1, delegate.crossfadeEvents.count { it.state == "started" })
                assertEquals(1, delegate.crossfadeEvents.count { it.state == "completed" })
                // Started right away, not after the 50 s wait.
                assertTrue(testScheduler.currentTime - startedAt < 5_000)
            }
        } finally {
            orchestrator.release()
        }
    }

    @Test
    fun cancelScheduledCrossfadeCancelsOnlyTheWaitingFadeAndLetsANewOneBeArmed() = runTest {
        val engineA = FakeCrossfadeEngine("engineA")
        val engineB = FakeCrossfadeEngine("engineB")
        val delegate = RecordingOrchestratorDelegate()
        val orchestrator = AndroidPlaybackOrchestrator.forTesting(
            backgroundScope,
            delegate,
            engineA,
            engineB
        )
        try {
            orchestrator.setQueue(testItems(2))
            orchestrator.play()
            runCurrent()
            val statesBefore = delegate.playbackStates.size

            supervisorScope {
                val armed = async(start = CoroutineStart.UNDISPATCHED) {
                    orchestrator.crossFade(fadeDuration = 12_000.0, waitUntil = 50_000.0)
                }
                assertEquals(1, delegate.crossfadeEvents.count { it.state == "scheduled" })

                assertTrue(orchestrator.cancelScheduledCrossfade())
                val rejection = runCatching { armed.await() }.exceptionOrNull()
                assertTrue(rejection is RejectionException && rejection.code == "cancelled")
                assertEquals(
                    listOf("scheduled", "cancelled"),
                    delegate.crossfadeEvents.map { it.state }
                )
                // The music played on: no fade started, nothing paused, the song still plays.
                assertTrue(delegate.crossfadeEvents.none { it.state == "started" })
                assertEquals(AndroidPlaybackOrchestratorState.PLAYING_SINGLE, orchestrator.state)
                assertTrue(delegate.playbackStates.drop(statesBefore).none { it == AudioPlayerState.PAUSED })
                // Nothing left to cancel.
                assertFalse(orchestrator.cancelScheduledCrossfade())

                // A new fade (for example with a new length) can be armed at once.
                val rearmed = async(start = CoroutineStart.UNDISPATCHED) {
                    orchestrator.crossFade(fadeDuration = 4_000.0, waitUntil = 56_000.0)
                }
                assertTrue(delegate.crossfadeEvents.none { it.errorCode == "crossfade_in_progress" })
                assertEquals(2, delegate.crossfadeEvents.count { it.state == "scheduled" })
                assertTrue(orchestrator.cancelScheduledCrossfade())
                runCatching { rearmed.await() }
            }
        } finally {
            orchestrator.release()
        }
    }

    // Djeeloo (2026-12-30, "one player for every mode" phone proof): leaving the fade mode 15 s
    // before the end cancelled the waiting fade AND unloaded the next song, so the end of the
    // song reloaded it from scratch (a gap) instead of handing over at once. iOS keeps it.
    @Test
    fun cancelScheduledCrossfadeKeepsTheNextSongLoaded() = runTest {
        val engineA = FakeCrossfadeEngine("engineA")
        val engineB = FakeCrossfadeEngine("engineB")
        val delegate = RecordingOrchestratorDelegate()
        val orchestrator = AndroidPlaybackOrchestrator.forTesting(
            backgroundScope,
            delegate,
            engineA,
            engineB
        )
        try {
            val items = testItems(2)
            orchestrator.setQueue(items)
            orchestrator.play()
            runCurrent()

            supervisorScope {
                val armed = async(start = CoroutineStart.UNDISPATCHED) {
                    orchestrator.crossFade(fadeDuration = 8_000.0, waitUntil = 50_000.0)
                }
                runCurrent()
                assertTrue(engineA.isPreparedFor(items[1]) || engineB.isPreparedFor(items[1]))
                val preparesBefore = engineA.prepareCalls + engineB.prepareCalls

                assertTrue(orchestrator.cancelScheduledCrossfade())
                runCatching { armed.await() }
                runCurrent()

                // Still loaded on the standby engine, and not loaded a second time.
                assertTrue(engineA.isPreparedFor(items[1]) || engineB.isPreparedFor(items[1]))
                assertEquals(preparesBefore, engineA.prepareCalls + engineB.prepareCalls)
                assertEquals(AndroidPlaybackOrchestratorState.PLAYING_SINGLE, orchestrator.state)
            }
        } finally {
            orchestrator.release()
        }
    }

    // Greptile (PR #39): a fade may prepare the next song past its start (smart crossfade skips
    // its opening silence). Once cancelled, that song is loaded again at 0, where the seamless
    // advance needs it, instead of being reused where it stands.
    @Test
    fun cancelScheduledCrossfadeReloadsANextSongPreparedPastItsStart() = runTest {
        val engineA = FakeCrossfadeEngine("engineA")
        val engineB = FakeCrossfadeEngine("engineB")
        val delegate = RecordingOrchestratorDelegate()
        val orchestrator = AndroidPlaybackOrchestrator.forTesting(backgroundScope, delegate, engineA, engineB)
        try {
            val items = testItems(2)
            orchestrator.setQueue(items)
            orchestrator.play()
            runCurrent()

            supervisorScope {
                orchestrator.crossFadePrepare(previous = false, seekTo = 10.0)
                val armed = async(start = CoroutineStart.UNDISPATCHED) {
                    orchestrator.crossFade(fadeDuration = 8_000.0, waitUntil = 50_000.0)
                }
                runCurrent()
                val standby = if (engineB.isPreparedFor(items[1])) engineB else engineA
                assertTrue(standby.positionMs > 0L)
                val preparesBefore = engineA.prepareCalls + engineB.prepareCalls

                assertTrue(orchestrator.cancelScheduledCrossfade())
                runCatching { armed.await() }
                runCurrent()

                assertTrue(standby.isPreparedFor(items[1]))
                assertEquals(0L, standby.positionMs)
                assertEquals(preparesBefore + 1, engineA.prepareCalls + engineB.prepareCalls)
            }
        } finally {
            orchestrator.release()
        }
    }

    @Test
    fun cancelScheduledCrossfadeLeavesAFadeUnderWayAlone() = runTest {
        val engineA = FakeCrossfadeEngine("engineA")
        val engineB = FakeCrossfadeEngine("engineB")
        val delegate = RecordingOrchestratorDelegate()
        val orchestrator = AndroidPlaybackOrchestrator.forTesting(
            backgroundScope,
            delegate,
            engineA,
            engineB
        )
        try {
            orchestrator.setQueue(testItems(2))
            orchestrator.play()
            runCurrent()
            assertFalse(orchestrator.cancelScheduledCrossfade())

            supervisorScope {
                val running = async(start = CoroutineStart.UNDISPATCHED) {
                    orchestrator.crossFade(fadeDuration = 1_000.0, waitUntil = 0.0)
                }
                runCurrent()
                assertEquals(1, delegate.crossfadeEvents.count { it.state == "started" })
                assertFalse(orchestrator.cancelScheduledCrossfade())
                running.await()
                assertEquals(1, delegate.crossfadeEvents.count { it.state == "completed" })
                assertTrue(delegate.crossfadeEvents.none { it.state == "cancelled" })
            }
        } finally {
            orchestrator.release()
        }
    }

    // Djeeloo (2026-12-28, rename proof of app PR 495, parity row XF-META-01): on Android every
    // updateMetadataForTrack cancelled the armed fade, reset the standby engine and prepared the
    // next song again; iOS leaves both alone. A change of labels alone now swaps the items only.
    @Test
    fun relabellingKeepsAnArmedFadeAndThePreparedSong() = runTest {
        val engineA = FakeCrossfadeEngine("engineA")
        val engineB = FakeCrossfadeEngine("engineB")
        val delegate = RecordingOrchestratorDelegate()
        val orchestrator = AndroidPlaybackOrchestrator.forTesting(
            backgroundScope,
            delegate,
            engineA,
            engineB
        )
        try {
            val items = testItems(2)
            orchestrator.setQueue(items)
            orchestrator.play()
            runCurrent()

            supervisorScope {
                val armed = async(start = CoroutineStart.UNDISPATCHED) {
                    orchestrator.crossFade(fadeDuration = 1_000.0, waitUntil = 50_000.0)
                }
                runCurrent()
                assertEquals(1, delegate.crossfadeEvents.count { it.state == "scheduled" })
                val preparesBefore = engineA.prepareCalls + engineB.prepareCalls

                // The playing song, then the next one, renamed.
                val playingRenamed = items[0].copy(title = "Playing renamed")
                orchestrator.setQueue(listOf(playingRenamed, items[1]))
                val nextRenamed = items[1].copy(title = "Next renamed")
                orchestrator.setQueue(listOf(playingRenamed, nextRenamed))
                runCurrent()

                assertTrue(delegate.crossfadeEvents.none { it.state == "cancelled" })
                assertEquals(preparesBefore, engineA.prepareCalls + engineB.prepareCalls)
                val snapshot = orchestrator.snapshot()
                assertEquals(0, snapshot.currentIndex)
                assertTrue(snapshot.currentItem === playingRenamed)
                assertTrue(snapshot.playWhenReady)
                assertTrue(delegate.activeTrackChanges.none { it.index == null })
                // The next song is still the one loaded for the fade.
                assertTrue(engineA.isPreparedFor(nextRenamed) || engineB.isPreparedFor(nextRenamed))
                // Still armed: there is a waiting fade to cancel.
                assertTrue(orchestrator.cancelScheduledCrossfade())
                runCatching { armed.await() }
            }
        } finally {
            orchestrator.release()
        }
    }

    // Same row: iOS lets a fade under way finish when a song is renamed; the old Android sync
    // promoted the incoming song at once, cutting the fade short.
    @Test
    fun relabellingDuringAFadeLetsItFinish() = runTest {
        val engineA = FakeCrossfadeEngine("engineA")
        val engineB = FakeCrossfadeEngine("engineB")
        val delegate = RecordingOrchestratorDelegate()
        val orchestrator = AndroidPlaybackOrchestrator.forTesting(
            backgroundScope,
            delegate,
            engineA,
            engineB
        )
        try {
            val items = testItems(2)
            orchestrator.setQueue(items)
            orchestrator.play()
            runCurrent()

            supervisorScope {
                val running = async(start = CoroutineStart.UNDISPATCHED) {
                    orchestrator.crossFade(fadeDuration = 1_000.0, waitUntil = 0.0)
                }
                runCurrent()
                assertEquals(1, delegate.crossfadeEvents.count { it.state == "started" })

                orchestrator.setQueue(listOf(items[0], items[1].copy(title = "Incoming renamed")))
                running.await()

                assertTrue(delegate.crossfadeEvents.none { it.state == "cancelled" })
                assertEquals(1, delegate.crossfadeEvents.count { it.state == "completed" })
                assertEquals(1, orchestrator.snapshot().currentIndex)
            }
        } finally {
            orchestrator.release()
        }
    }

    // Djeeloo (2026-12-28, Android emulator): 8 s fades started 0.2 to 0.9 s late because the
    // wait counted 100 ms slices, each a little longer than asked, and never read the song's
    // position; the outgoing song ended before the fade. Here the song runs faster than the
    // counted time (as it does when every slice overruns): the fade starts when the song reaches
    // the asked position, as on iOS, not when 10 s of slices have been counted.
    @Test
    fun anArmedFadeStartsWhenTheSongReachesThePositionNotAfterTheCountedWait() = runTest {
        val engineA = FakeCrossfadeEngine("engineA")
        val engineB = FakeCrossfadeEngine("engineB")
        val delegate = RecordingOrchestratorDelegate()
        val orchestrator = AndroidPlaybackOrchestrator.forTesting(
            backgroundScope,
            delegate,
            engineA,
            engineB
        )
        try {
            orchestrator.setQueue(testItems(2))
            orchestrator.play()
            runCurrent()
            val startedAt = testScheduler.currentTime
            engineA.positionSource = { (testScheduler.currentTime - startedAt) * 2 }

            supervisorScope {
                val armed = async(start = CoroutineStart.UNDISPATCHED) {
                    orchestrator.crossFade(fadeDuration = 1_000.0, waitUntil = 10_000.0)
                }
                assertEquals(1, delegate.crossfadeEvents.count { it.state == "scheduled" })
                advanceTimeBy(4_900L)
                assertTrue(delegate.crossfadeEvents.none { it.state == "started" })
                advanceTimeBy(300L)
                // 10 000 ms of song after 5 000 ms counted: started, not 5 s later.
                assertEquals(1, delegate.crossfadeEvents.count { it.state == "started" })
                armed.await()
            }
        } finally {
            orchestrator.release()
        }
    }

    // Same row (XF-WAIT-01): a song that stalls 3 s during the wait (a rebuffer) must not have
    // its fade start early, at the counted time; the fade starts once the song reaches the asked
    // position, 3 s later, as on iOS.
    @Test
    fun anArmedFadeWaitsForAStalledSongToReachThePosition() = runTest {
        val engineA = FakeCrossfadeEngine("engineA")
        val engineB = FakeCrossfadeEngine("engineB")
        val delegate = RecordingOrchestratorDelegate()
        val orchestrator = AndroidPlaybackOrchestrator.forTesting(
            backgroundScope,
            delegate,
            engineA,
            engineB
        )
        try {
            orchestrator.setQueue(testItems(2))
            orchestrator.play()
            runCurrent()
            val startedAt = testScheduler.currentTime
            engineA.positionSource = {
                val played = testScheduler.currentTime - startedAt
                when {
                    played < 5_000L -> played
                    played < 8_000L -> 5_000L
                    else -> played - 3_000L
                }
            }

            supervisorScope {
                val armed = async(start = CoroutineStart.UNDISPATCHED) {
                    orchestrator.crossFade(fadeDuration = 1_000.0, waitUntil = 10_000.0)
                }
                advanceTimeBy(12_900L)
                // The old count started it at 10 000 ms, with the song at 7 000 ms.
                assertTrue(delegate.crossfadeEvents.none { it.state == "started" })
                advanceTimeBy(300L)
                assertEquals(1, delegate.crossfadeEvents.count { it.state == "started" })
                armed.await()
            }
        } finally {
            orchestrator.release()
        }
    }

    // Djeeloo (2026-12-28, emulator): the ramp counted its ticks, each a little longer than asked,
    // so an 8 s ramp took longer than 8 s and the outgoing song ended before it, its volume
    // falling from 0.14 to 0 at once. Here every tick comes late by its own length (the clock
    // runs twice as fast as the counted time): the ramp follows the clock and ends in about half
    // the counted time instead of the full second.
    @Test
    fun aRampWhoseTicksRunLateFollowsTheClock() = runTest {
        val engineA = FakeCrossfadeEngine("engineA")
        val engineB = FakeCrossfadeEngine("engineB")
        val delegate = RecordingOrchestratorDelegate()
        val orchestrator = AndroidPlaybackOrchestrator.forTesting(
            backgroundScope,
            delegate,
            engineA,
            engineB
        )
        try {
            orchestrator.setQueue(testItems(2))
            orchestrator.play()
            runCurrent()
            orchestrator.monotonicClockMs = { testScheduler.currentTime * 2 }

            supervisorScope {
                val startedAt = testScheduler.currentTime
                orchestrator.crossFade(fadeDuration = 1_000.0, waitUntil = 0.0)
                assertEquals(1, delegate.crossfadeEvents.count { it.state == "completed" })
                // Counted ticks alone took the full 1 000 ms.
                assertTrue(testScheduler.currentTime - startedAt <= 600)
            }
        } finally {
            orchestrator.release()
        }
    }

    // Greptile (PR 35): the ramp ended on its loop condition, so the tick that reached the
    // duration ran no guard. One tick late by 15 ms shifts the checks to 35, 55 ... 1 995 ms; the
    // next one reaches the 2 010 ms duration. The incoming song never moves (the fake's position
    // stays at 0), so that last tick, past the 2 000 ms stall grace, must fall back to it as
    // stalled, as iOS does, instead of reporting the fade completed.
    @Test
    fun theTickThatReachesTheEndStillChecksForAStalledIncomingSong() = runTest {
        val engineA = FakeCrossfadeEngine("engineA")
        val engineB = FakeCrossfadeEngine("engineB")
        val delegate = RecordingOrchestratorDelegate()
        val orchestrator = AndroidPlaybackOrchestrator.forTesting(
            backgroundScope,
            delegate,
            engineA,
            engineB
        )
        try {
            orchestrator.setQueue(testItems(2))
            orchestrator.play()
            runCurrent()
            var clockReads = 0
            orchestrator.monotonicClockMs = {
                clockReads += 1
                testScheduler.currentTime + if (clockReads > 1) 15L else 0L
            }

            supervisorScope {
                runCatching { orchestrator.crossFade(fadeDuration = 2_010.0, waitUntil = 0.0) }
                assertEquals(
                    listOf("incoming_stalled"),
                    delegate.crossfadeEvents.mapNotNull { it.errorCode }
                )
                assertTrue(delegate.crossfadeEvents.none { it.state == "completed" })
            }
        } finally {
            orchestrator.release()
        }
    }

    private data class CrossfadeEvent(
        val state: String,
        val fromIndex: Int,
        val toIndex: Int,
        val errorCode: String?
    )

    private data class ActiveTrackChange(
        val index: Int?,
        val previousIndex: Int?,
        val oldPositionMs: Long,
        val previousItem: TrackAudioItem? = null
    )

    private class RecordingOrchestratorDelegate : AndroidPlaybackOrchestratorDelegate {
        val playbackStates = mutableListOf<AudioPlayerState>()
        val playbackErrors = mutableListOf<Pair<String, String?>>()
        val crossfadeEvents = mutableListOf<CrossfadeEvent>()
        val activeTrackChanges = mutableListOf<ActiveTrackChange>()
        val snapshots = mutableListOf<AndroidPlaybackSnapshot>()

        override fun onPlaybackStateChanged(state: AudioPlayerState) {
            playbackStates += state
        }

        override fun onActiveTrackChanged(
            index: Int?,
            previousIndex: Int?,
            oldPositionMs: Long,
            previousItem: TrackAudioItem?
        ) {
            activeTrackChanges += ActiveTrackChange(index, previousIndex, oldPositionMs, previousItem)
        }
        override fun onQueueEnded(index: Int, positionMs: Long) = Unit

        override fun onCrossfadeState(
            state: String,
            fromIndex: Int,
            toIndex: Int,
            elapsedMs: Int?,
            fromVolume: Float?,
            toVolume: Float?,
            errorCode: String?
        ) {
            crossfadeEvents += CrossfadeEvent(state, fromIndex, toIndex, errorCode)
        }

        override fun onNowPlayingChanged(index: Int) = Unit

        override fun onPlaybackError(code: String, message: String?) {
            playbackErrors += code to message
        }

        override fun onSnapshotChanged(snapshot: AndroidPlaybackSnapshot) {
            snapshots += snapshot
        }
    }

    private class PrepareBlock(
        val swallowCancellationUntilReleased: Boolean
    ) {
        val entered = CompletableDeferred<Unit>()
        val cancellationObserved = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
    }

    private class FakeCrossfadeEngine(
        override val name: String
    ) : AndroidCrossfadeEnginePort {
        private var preparedItem: TrackAudioItem? = null
        private var ready = false
        private var position = 0L
        private var volume = 0f

        var blockNextPrepare: PrepareBlock? = null
        var prepareCalls = 0
            private set
        var lastPrepareTicket: PlaybackOperationTicket? = null
            private set
        var lastPrepareTimeoutMs: Long? = null
            private set
        var lastSeekTimeoutMs: Long? = null
            private set

        /** A test sets it to make the position move on its own, as a playing song's does. */
        var positionSource: (() -> Long)? = null

        override val positionMs: Long
            get() = positionSource?.invoke() ?: position
        override val durationMs: Long
            get() = preparedItem?.duration ?: 60_000L
        override val bufferedMs: Long
            get() = if (ready) durationMs else position
        override val isReady: Boolean
            get() = ready
        override val playbackState: Int
            get() = if (ready) Player.STATE_READY else Player.STATE_IDLE
        override val currentVolume: Float
            get() = volume
        /** A test sets it to act as an ExoPlayer that failed; a new prepare clears it. */
        override var playerErrorMessage: String? = null
        override var playerErrorCode: String? = null
        /** A test sets it (code to message) to make the next prepare fail as ExoPlayer would. */
        var failNextPrepare: Pair<String, String>? = null

        // By address, as the real engine compares its track key (the app's id, else the address):
        // a relabelled item of the same song is still the prepared one.
        override fun isPreparedFor(item: TrackAudioItem): Boolean = preparedItem?.audioUrl == item.audioUrl

        override suspend fun prepare(
            item: TrackAudioItem,
            positionMs: Long,
            timeoutMs: Long,
            ticket: PlaybackOperationTicket?
        ) {
            prepareCalls += 1
            lastPrepareTicket = ticket
            lastPrepareTimeoutMs = timeoutMs
            val block = blockNextPrepare.also { blockNextPrepare = null }
            if (block != null) {
                block.entered.complete(Unit)
                try {
                    if (ticket == null) {
                        block.release.await()
                    } else {
                        ticket.delayOrThrow(timeoutMs)
                    }
                } catch (error: PlaybackOperationCancelledException) {
                    block.cancellationObserved.complete(Unit)
                    if (!block.swallowCancellationUntilReleased) throw error
                    block.release.await()
                } catch (error: CancellationException) {
                    block.cancellationObserved.complete(Unit)
                    if (!block.swallowCancellationUntilReleased) throw error
                    withContext(NonCancellable) {
                        block.release.await()
                    }
                }
            }
            playerErrorCode = null
            playerErrorMessage = null
            failNextPrepare?.let { (code, message) ->
                failNextPrepare = null
                ready = false
                playerErrorCode = code
                playerErrorMessage = message
                throw RejectionException(message, "crossfade_engine_error")
            }
            preparedItem = item
            position = positionMs
            ready = true
        }

        override val isPlaying: Boolean get() = ready
        override fun play(rate: Float) = Unit
        override suspend fun awaitPlaying(timeoutMs: Long, ticket: PlaybackOperationTicket) = Unit
        override fun pause() = Unit

        override fun reset() {
            preparedItem = null
            ready = false
            position = 0L
            volume = 0f
        }

        override fun release() {
            reset()
        }

        override suspend fun seekTo(
            positionMs: Long,
            timeoutMs: Long,
            ticket: PlaybackOperationTicket?
        ) {
            ticket?.ensureActive()
            lastSeekTimeoutMs = timeoutMs
            position = positionMs
        }

        override fun setVolume(value: Float) {
            volume = value
        }

        override fun setRate(value: Float) = Unit
    }

    private fun testItems(count: Int): List<TrackAudioItem> = (0 until count).map { index ->
        TrackAudioItem(
            track = allocateTrack(),
            type = MediaType.DEFAULT,
            audioUrl = "https://example.invalid/$index.mp3",
            title = "Track $index",
            duration = 60_000L
        )
    }

    private fun Track.setQueueId(id: Long) {
        val field = Track::class.java.getDeclaredField("queueId")
        field.isAccessible = true
        field.setLong(this, id)
    }

    private fun allocateTrack(): Track {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val field = unsafeClass.getDeclaredField("theUnsafe")
        field.isAccessible = true
        val unsafe = field.get(null)
        return unsafeClass
            .getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, Track::class.java) as Track
    }

    private fun AndroidPlaybackOrchestrator.privateField(name: String): Any? {
        val field = AndroidPlaybackOrchestrator::class.java.getDeclaredField(name)
        field.isAccessible = true
        return field.get(this)
    }

    private fun AndroidPlaybackOrchestrator.setPrivateField(name: String, value: Any?) {
        val field = AndroidPlaybackOrchestrator::class.java.getDeclaredField(name)
        field.isAccessible = true
        field.set(this, value)
    }
}
