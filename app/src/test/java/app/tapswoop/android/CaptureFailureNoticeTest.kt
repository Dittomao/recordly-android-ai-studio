package app.tapswoop.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureFailureNoticeTest {

    // --- microphone ----------------------------------------------------- //

    @Test
    fun microphoneNoticeOnlyWhenInterrupted() {
        assertEquals(
            CaptureFailureNotice.MICROPHONE_INTERRUPTED_MESSAGE,
            CaptureFailureNotice.microphoneNotice(interrupted = true),
        )
        assertNull(CaptureFailureNotice.microphoneNotice(interrupted = false))
    }

    @Test
    fun microphoneInterruptedMessageNamesTheRisk() {
        assertTrue(
            CaptureFailureNotice.MICROPHONE_INTERRUPTED_MESSAGE
                .contains("Microphone interrupted during recording"),
        )
        assertTrue(
            CaptureFailureNotice.MICROPHONE_INTERRUPTED_MESSAGE.contains("incomplete"),
        )
    }

    // --- camera --------------------------------------------------------- //

    @Test
    fun cameraNoticeNullWhenCameraDisabled() {
        assertNull(
            CaptureFailureNotice.cameraNotice(
                cameraEnabled = false, webcamWritten = false, anyCameraFailure = true,
            ),
        )
        assertNull(
            CaptureFailureNotice.cameraNotice(
                cameraEnabled = false, webcamWritten = true, anyCameraFailure = true,
            ),
        )
    }

    @Test
    fun cameraNoticeNullWhenTrackWrittenCleanly() {
        assertNull(
            CaptureFailureNotice.cameraNotice(
                cameraEnabled = true, webcamWritten = true, anyCameraFailure = false,
            ),
        )
    }

    @Test
    fun cameraNoticeInterruptedWhenWrittenDespiteFailure() {
        // Multi-segment: an early part survived, a later segment died.
        assertEquals(
            CaptureFailureNotice.CAMERA_INTERRUPTED_MESSAGE,
            CaptureFailureNotice.cameraNotice(
                cameraEnabled = true, webcamWritten = true, anyCameraFailure = true,
            ),
        )
    }

    @Test
    fun cameraNoticeUnavailableWhenNothingWritten() {
        // Single-segment death, and every-retry-failed multi-segment takes,
        // both land here: enabled camera, no track at all.
        assertEquals(
            CaptureFailureNotice.CAMERA_UNAVAILABLE_MESSAGE,
            CaptureFailureNotice.cameraNotice(
                cameraEnabled = true, webcamWritten = false, anyCameraFailure = true,
            ),
        )
        // Enabled but no track and no recorded failure (every part was
        // unusable at join time) is still a loss the user must hear about.
        assertEquals(
            CaptureFailureNotice.CAMERA_UNAVAILABLE_MESSAGE,
            CaptureFailureNotice.cameraNotice(
                cameraEnabled = true, webcamWritten = false, anyCameraFailure = false,
            ),
        )
    }

    // --- combine / saved notice ----------------------------------------- //

    @Test
    fun combineJoinsDistinctAndSkipsNulls() {
        assertNull(CaptureFailureNotice.combine())
        assertNull(CaptureFailureNotice.combine(null, null))
        assertEquals("Only", CaptureFailureNotice.combine(null, "Only"))
        assertEquals("A B", CaptureFailureNotice.combine("A", null, "B"))
        assertEquals("A", CaptureFailureNotice.combine("A", "A"))
    }

    @Test
    fun savedNoticeCleanTakeIsNull() {
        assertNull(
            CaptureFailureNotice.savedNotice(
                tapNotice = null,
                microphoneInterrupted = false,
                cameraEnabled = true,
                webcamWritten = true,
                cameraFailure = false,
                storageFailed = false,
            ),
        )
        assertNull(
            CaptureFailureNotice.savedNotice(
                tapNotice = null,
                microphoneInterrupted = false,
                cameraEnabled = false,
                webcamWritten = false,
                cameraFailure = false,
                storageFailed = false,
            ),
        )
    }

    @Test
    fun savedNoticeStacksTapMicrophoneAndCamera() {
        val notice = CaptureFailureNotice.savedNotice(
            tapNotice = "No taps detected. You can add zooms in the editor.",
            microphoneInterrupted = true,
            cameraEnabled = true,
            webcamWritten = true,
            cameraFailure = true,
            storageFailed = false,
        )
        assertEquals(
            "No taps detected. You can add zooms in the editor. " +
                CaptureFailureNotice.MICROPHONE_INTERRUPTED_MESSAGE + " " +
                CaptureFailureNotice.CAMERA_INTERRUPTED_MESSAGE,
            notice,
        )
    }

    @Test
    fun savedNoticeStorageFailureReplacesCameraVerdict() {
        // The camera join failed because the disk filled: report storage,
        // not a misleading camera outage. Microphone loss still rides along.
        val notice = CaptureFailureNotice.savedNotice(
            tapNotice = null,
            microphoneInterrupted = true,
            cameraEnabled = true,
            webcamWritten = false,
            cameraFailure = true,
            storageFailed = true,
        )
        assertEquals(
            CaptureStoragePreflight.NO_SPACE_MESSAGE + " " +
                CaptureFailureNotice.MICROPHONE_INTERRUPTED_MESSAGE,
            notice,
        )
    }

    @Test
    fun savedNoticeCameraPermanentlyLostWithoutStorageFailure() {
        assertEquals(
            CaptureFailureNotice.CAMERA_UNAVAILABLE_MESSAGE,
            CaptureFailureNotice.savedNotice(
                tapNotice = null,
                microphoneInterrupted = false,
                cameraEnabled = true,
                webcamWritten = false,
                cameraFailure = true,
                storageFailed = false,
            ),
        )
    }

    // --- microphone read classification --------------------------------- //

    @Test
    fun microphoneReadFailureNamesPlatformCodes() {
        assertEquals(
            "Microphone read failed (ERROR_INVALID_OPERATION, -3)",
            MicrophoneReadFailure.describe(MicrophoneReadFailure.ERROR_INVALID_OPERATION),
        )
        assertEquals(
            "Microphone read failed (ERROR_DEAD_OBJECT, -6)",
            MicrophoneReadFailure.describe(MicrophoneReadFailure.ERROR_DEAD_OBJECT),
        )
        assertEquals(
            "Microphone read failed (ERROR_BAD_VALUE, -2)",
            MicrophoneReadFailure.describe(MicrophoneReadFailure.ERROR_BAD_VALUE),
        )
        assertEquals(
            "Microphone read failed (ERROR, -1)",
            MicrophoneReadFailure.describe(MicrophoneReadFailure.ERROR),
        )
        assertEquals(
            "Microphone read failed (-42)",
            MicrophoneReadFailure.describe(-42),
        )
    }

    @Test
    fun microphoneReadFailureFatalOnlyForNegativeCodes() {
        assertTrue(MicrophoneReadFailure.isFatal(-1))
        assertTrue(MicrophoneReadFailure.isFatal(-3))
        assertTrue(MicrophoneReadFailure.isFatal(-6))
        assertFalse(MicrophoneReadFailure.isFatal(0))
        assertFalse(MicrophoneReadFailure.isFatal(1024))
    }

    @Test
    fun microphoneEmptyReadSpinIsBounded() {
        assertTrue(MicrophoneCapture.MAX_CONSECUTIVE_EMPTY_READS > 0)
    }

    // --- setup camera denial -------------------------------------------- //

    @Test
    fun cameraDeniedMessageWhenCanAskAgain() {
        val message = CameraPermissionNotice.message(shouldShowRationale = true)
        assertTrue(message.contains("Camera permission denied"))
        assertTrue(message.contains("Camera is off"))
        assertTrue(message.contains("allow it again"))
    }

    @Test
    fun cameraDeniedMessageWhenPermanent() {
        val message = CameraPermissionNotice.message(shouldShowRationale = false)
        assertTrue(message.contains("Camera permission denied"))
        assertTrue(message.contains("Camera is off"))
        assertTrue(message.contains("App Settings"))
    }

    @Test
    fun cameraDeniedMessageWithoutActivity() {
        val message = CameraPermissionNotice.message(shouldShowRationale = null)
        assertTrue(message.contains("Camera permission denied"))
        assertTrue(message.contains("App Settings"))
    }

    // --- benign unstarted camera segment on quick stop/pause ------------- //

    @Test
    fun benignUnstartedCameraSegmentIgnoredOnlyOnShortUserStop() {
        assertTrue(
            CaptureFailureNotice.isBenignUnstartedCameraSegment(
                stopped = true,
                failed = false,
                startedMonoUs = -1L,
                segmentDurationMs = 4_200L,
                endedByUser = true,
            ),
        )
        // A real device error always counts.
        assertFalse(
            CaptureFailureNotice.isBenignUnstartedCameraSegment(
                stopped = true,
                failed = true,
                startedMonoUs = -1L,
                segmentDurationMs = 4_200L,
                endedByUser = true,
            ),
        )
        // A camera that never opened across a long segment always counts.
        assertFalse(
            CaptureFailureNotice.isBenignUnstartedCameraSegment(
                stopped = true,
                failed = false,
                startedMonoUs = -1L,
                segmentDurationMs = CaptureFailureNotice.CAMERA_OPEN_GRACE_MS + 1L,
                endedByUser = true,
            ),
        )
        // Non-user boundary or timed-out drain always counts.
        assertFalse(
            CaptureFailureNotice.isBenignUnstartedCameraSegment(
                stopped = true,
                failed = false,
                startedMonoUs = -1L,
                segmentDurationMs = 1_000L,
                endedByUser = false,
            ),
        )
        assertFalse(
            CaptureFailureNotice.isBenignUnstartedCameraSegment(
                stopped = false,
                failed = false,
                startedMonoUs = -1L,
                segmentDurationMs = 1_000L,
                endedByUser = true,
            ),
        )
    }

    // --- Tap focus UI reconnect grace window ----------------------------- //

    @Test
    fun tapFocusUiGraceSmoothsTransientDropAndReportsRealDisconnect() {
        TapFocusUiGrace.reset()
        val dropped = TelemetryStatus(enabled = true, connected = false, activeSession = false)
        // Transient drop within grace window reports connected.
        assertTrue(TapFocusUiGrace.smooth(dropped, nowMs = 10_000L).connected)
        assertTrue(TapFocusUiGrace.smooth(dropped, nowMs = 12_999L).connected)
        // Persistent disconnect past grace window reports disconnected honestly.
        assertFalse(TapFocusUiGrace.smooth(dropped, nowMs = 13_000L).connected)
        // Reconnecting resets the window.
        val healthy = TelemetryStatus(enabled = true, connected = true, activeSession = false)
        assertTrue(TapFocusUiGrace.smooth(healthy, nowMs = 14_000L).connected)
        assertTrue(TapFocusUiGrace.smooth(dropped, nowMs = 15_000L).connected)
        // Disabled is always reported immediately as disabled/disconnected.
        val off = TelemetryStatus(enabled = false, connected = false, activeSession = false)
        val smoothedOff = TapFocusUiGrace.smooth(off, nowMs = 15_100L)
        assertFalse(smoothedOff.enabled)
        assertFalse(smoothedOff.connected)
        TapFocusUiGrace.reset()
    }

    // --- device audio (system playback capture) -------------------------- //

    @Test
    fun systemAudioNoticeOnlyWhenInterrupted() {
        assertNull(CaptureFailureNotice.systemAudioNotice(interrupted = false))
        assertEquals(
            CaptureFailureNotice.SYSTEM_AUDIO_INTERRUPTED_MESSAGE,
            CaptureFailureNotice.systemAudioNotice(interrupted = true),
        )
        assertTrue(
            CaptureFailureNotice.SYSTEM_AUDIO_INTERRUPTED_MESSAGE
                .contains("Device audio interrupted during recording"),
        )
        assertTrue(
            CaptureFailureNotice.SYSTEM_AUDIO_INTERRUPTED_MESSAGE.contains("incomplete"),
        )
    }

    @Test
    fun savedNoticeIncludesSystemAudioInterruption() {
        // Rides along with the other notices.
        val stacked = CaptureFailureNotice.savedNotice(
            tapNotice = null,
            microphoneInterrupted = true,
            cameraEnabled = true,
            webcamWritten = true,
            cameraFailure = false,
            storageFailed = false,
            systemAudioInterrupted = true,
        )
        assertEquals(
            CaptureFailureNotice.MICROPHONE_INTERRUPTED_MESSAGE + " " +
                CaptureFailureNotice.SYSTEM_AUDIO_INTERRUPTED_MESSAGE,
            stacked,
        )
        // Alone, without microphone or camera loss.
        assertEquals(
            CaptureFailureNotice.SYSTEM_AUDIO_INTERRUPTED_MESSAGE,
            CaptureFailureNotice.savedNotice(
                tapNotice = null,
                microphoneInterrupted = false,
                cameraEnabled = false,
                webcamWritten = false,
                cameraFailure = false,
                storageFailed = false,
                systemAudioInterrupted = true,
            ),
        )
        // Default (false) adds nothing.
        assertNull(
            CaptureFailureNotice.savedNotice(
                tapNotice = null,
                microphoneInterrupted = false,
                cameraEnabled = false,
                webcamWritten = false,
                cameraFailure = false,
                storageFailed = false,
            ),
        )
    }
}
