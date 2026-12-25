package app.recordly.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

/**
 * Pure-JVM coverage for the engagement/product analytics added on top of
 * [AppAnalytics]. JSONObject parsing stays thin; the JSON-free aggregation and
 * parsing helpers below carry the actual behavior so local unit tests (where
 * android.jar's org.json stubs are not usable) can exercise every branch.
 */
class AppAnalyticsEngagementTest {

    private val utc = ZoneId.of("UTC")
    private val losAngeles = ZoneId.of("America/Los_Angeles")

    private val ga4Name = Regex("^[A-Za-z][A-Za-z0-9_]{0,39}$")

    private fun epoch(iso: String): Long = Instant.parse(iso).toEpochMilli()

    private fun assertEventWithinGa4Limits(event: AnalyticsEvent) {
        assertTrue("invalid event name: ${event.name}", ga4Name.matches(event.name))
        assertTrue(
            "event ${event.name} has ${event.params.size} params (max 25)",
            event.params.size <= 25,
        )
        for ((key, value) in event.params) {
            assertTrue("invalid param name: $key", ga4Name.matches(key))
            assertTrue("param name too long: $key", key.length <= 40)
            when (value) {
                is String -> assertTrue(
                    "string param $key is ${value.length} chars (max 100)",
                    value.length <= 100,
                )
                is Double -> assertTrue("non-finite double for $key", value.isFinite())
                is Long, is Int -> Unit
                else -> throw AssertionError("unexpected param type for $key: ${value::class}")
            }
        }
    }

    // ------------------------------------------------------------------ //
    // Week / month keys and open counter rollover
    // ------------------------------------------------------------------ //

    @Test
    fun weekKey_usesIsoWeekYearAcrossBoundaries() {
        assertEquals("2025-W01", AppAnalytics.weekKey(epoch("2024-12-30T12:00:00Z"), utc))
        assertEquals("2024-W52", AppAnalytics.weekKey(epoch("2024-12-29T12:00:00Z"), utc))
        assertEquals("2025-W01", AppAnalytics.weekKey(epoch("2025-01-05T12:00:00Z"), utc))
        assertEquals("2025-W02", AppAnalytics.weekKey(epoch("2025-01-06T12:00:00Z"), utc))
        assertEquals("2020-W53", AppAnalytics.weekKey(epoch("2021-01-01T12:00:00Z"), utc))
        assertEquals("2020-W01", AppAnalytics.weekKey(epoch("2019-12-30T12:00:00Z"), utc))
    }

    @Test
    fun weekKey_respectsZone() {
        val instant = epoch("2024-12-30T02:00:00Z")
        assertEquals("2025-W01", AppAnalytics.weekKey(instant, utc))
        assertEquals("2024-W52", AppAnalytics.weekKey(instant, losAngeles))
    }

    @Test
    fun monthKey_formatsAndRespectsZone() {
        val instant = epoch("2025-02-01T02:00:00Z")
        assertEquals("2025-02", AppAnalytics.monthKey(instant, utc))
        assertEquals("2025-01", AppAnalytics.monthKey(instant, losAngeles))
        assertEquals("2024-12", AppAnalytics.monthKey(epoch("2024-12-31T23:59:59Z"), utc))
    }

    @Test
    fun rolloverOpenCounters_incrementsSamePeriodAndResetsOnChange() {
        val incremented = AppAnalytics.rolloverOpenCounters(
            storedWeekId = "2025-W01",
            storedWeekCount = 3,
            storedMonthId = "2025-01",
            storedMonthCount = 7,
            nowMs = epoch("2025-01-02T12:00:00Z"),
            zone = utc,
        )
        assertEquals("2025-W01", incremented.weekId)
        assertEquals(4, incremented.weekCount)
        assertEquals("2025-01", incremented.monthId)
        assertEquals(8, incremented.monthCount)

        val newWeekSameMonth = AppAnalytics.rolloverOpenCounters(
            storedWeekId = "2025-W01",
            storedWeekCount = 3,
            storedMonthId = "2025-01",
            storedMonthCount = 7,
            nowMs = epoch("2025-01-06T12:00:00Z"),
            zone = utc,
        )
        assertEquals("2025-W02", newWeekSameMonth.weekId)
        assertEquals(1, newWeekSameMonth.weekCount)
        assertEquals("2025-01", newWeekSameMonth.monthId)
        assertEquals(8, newWeekSameMonth.monthCount)

        val newMonth = AppAnalytics.rolloverOpenCounters(
            storedWeekId = "2024-W52",
            storedWeekCount = 4,
            storedMonthId = "2025-01",
            storedMonthCount = 9,
            nowMs = epoch("2025-02-03T12:00:00Z"),
            zone = utc,
        )
        assertEquals("2025-W06", newMonth.weekId)
        assertEquals(1, newMonth.weekCount)
        assertEquals("2025-02", newMonth.monthId)
        assertEquals(1, newMonth.monthCount)
    }

    @Test
    fun rolloverOpenCounters_sanitizesNegativeStoredCounts() {
        val result = AppAnalytics.rolloverOpenCounters(
            storedWeekId = "2025-W01",
            storedWeekCount = -5,
            storedMonthId = "2025-01",
            storedMonthCount = -1,
            nowMs = epoch("2025-01-02T12:00:00Z"),
            zone = utc,
        )
        assertEquals(1, result.weekCount)
        assertEquals(1, result.monthCount)
    }

    @Test
    fun rolloverOpenCounters_missingIdsStartAtOne() {
        val result = AppAnalytics.rolloverOpenCounters(
            storedWeekId = null,
            storedWeekCount = 99,
            storedMonthId = null,
            storedMonthCount = 99,
            nowMs = epoch("2025-01-02T12:00:00Z"),
            zone = utc,
        )
        assertEquals("2025-W01", result.weekId)
        assertEquals(1, result.weekCount)
        assertEquals("2025-01", result.monthId)
        assertEquals(1, result.monthCount)
    }

    // ------------------------------------------------------------------ //
    // Install age, recording averages, and buckets
    // ------------------------------------------------------------------ //

    @Test
    fun daysSinceInstall_handlesUnknownAndBoundaries() {
        val base = epoch("2025-01-01T00:00:00Z")
        assertEquals(0, AppAnalytics.daysSinceInstall(0L, base))
        assertEquals(0, AppAnalytics.daysSinceInstall(base, base))
        assertEquals(0, AppAnalytics.daysSinceInstall(base + 1000L, base))
        assertEquals(0, AppAnalytics.daysSinceInstall(base, base + 86_399_999L))
        assertEquals(1, AppAnalytics.daysSinceInstall(base, base + 86_400_000L))
        assertEquals(7, AppAnalytics.daysSinceInstall(base, base + 7L * 86_400_000L))
        assertEquals(91, AppAnalytics.daysSinceInstall(base, base + 91L * 86_400_000L))
    }

    @Test
    fun installAgeBucket_boundaries() {
        assertEquals("0", AppAnalytics.installAgeBucket(-1))
        assertEquals("0", AppAnalytics.installAgeBucket(0))
        assertEquals("1-7", AppAnalytics.installAgeBucket(1))
        assertEquals("1-7", AppAnalytics.installAgeBucket(7))
        assertEquals("8-30", AppAnalytics.installAgeBucket(8))
        assertEquals("8-30", AppAnalytics.installAgeBucket(30))
        assertEquals("31-90", AppAnalytics.installAgeBucket(31))
        assertEquals("31-90", AppAnalytics.installAgeBucket(90))
        assertEquals("91+", AppAnalytics.installAgeBucket(91))
        assertEquals("91+", AppAnalytics.installAgeBucket(3650))
    }

    @Test
    fun avgRecordingBucket_boundaries() {
        assertEquals("under_10s", AppAnalytics.avgRecordingBucket(0.0))
        assertEquals("under_10s", AppAnalytics.avgRecordingBucket(9.999))
        assertEquals("under_10s", AppAnalytics.avgRecordingBucket(Double.NaN))
        assertEquals("10-29s", AppAnalytics.avgRecordingBucket(10.0))
        assertEquals("10-29s", AppAnalytics.avgRecordingBucket(29.99))
        assertEquals("30-59s", AppAnalytics.avgRecordingBucket(30.0))
        assertEquals("30-59s", AppAnalytics.avgRecordingBucket(59.99))
        assertEquals("1-3m", AppAnalytics.avgRecordingBucket(60.0))
        assertEquals("1-3m", AppAnalytics.avgRecordingBucket(179.99))
        assertEquals("3-5m", AppAnalytics.avgRecordingBucket(180.0))
        assertEquals("3-5m", AppAnalytics.avgRecordingBucket(299.99))
        assertEquals("5-10m", AppAnalytics.avgRecordingBucket(300.0))
        assertEquals("5-10m", AppAnalytics.avgRecordingBucket(599.99))
        assertEquals("10m+", AppAnalytics.avgRecordingBucket(600.0))
    }

    @Test
    fun averageRecordingSeconds_handlesEmptyAndRounding() {
        assertEquals(0.0, AppAnalytics.averageRecordingSeconds(0L, 0L), 0.0)
        assertEquals(0.0, AppAnalytics.averageRecordingSeconds(5000L, 0L), 0.0)
        assertEquals(0.0, AppAnalytics.averageRecordingSeconds(0L, 4L), 0.0)
        assertEquals(2.5, AppAnalytics.averageRecordingSeconds(10_000L, 4L), 0.0)
        assertEquals(0.33, AppAnalytics.averageRecordingSeconds(1_000L, 3L), 0.0)
        assertEquals(1.0, AppAnalytics.averageRecordingSeconds(3_000L, 3L), 0.0)
    }

    @Test
    fun countProjectBodies_countsOnlyRecordlyJsonFiles() {
        assertEquals(
            2,
            AppAnalytics.countProjectBodies(
                listOf(
                    "a.recordly.json",
                    "b.recordly.json",
                    "a.recordly.json.bak",
                    "thumb.png",
                    "notes.txt",
                    "project.json",
                ),
            ),
        )
        assertEquals(0, AppAnalytics.countProjectBodies(emptyList()))
        assertEquals(0, AppAnalytics.countProjectBodies(null))
        assertEquals(1, AppAnalytics.countProjectBodies(listOf("only.recordly.json")))
    }

    @Test
    fun bucketValuesFitUserPropertyLimit() {
        val counts = listOf(0L, 1L, 2L, 4L, 5L, 9L, 10L, 24L, 25L, 49L, 50L, 9999L)
        for (n in counts) {
            assertTrue(AppAnalytics.bucketCount(n).length <= 36)
        }
        for (days in listOf(-1, 0, 1, 7, 8, 30, 31, 90, 91, 9999)) {
            assertTrue(AppAnalytics.installAgeBucket(days).length <= 36)
        }
        for (seconds in listOf(0.0, 9.0, 10.0, 30.0, 60.0, 180.0, 300.0, 600.0, 99999.0)) {
            assertTrue(AppAnalytics.avgRecordingBucket(seconds).length <= 36)
        }
    }

    // ------------------------------------------------------------------ //
    // Project stats
    // ------------------------------------------------------------------ //

    @Test
    fun projectStatsFromCounts_clampsCountsAndComputesDuration() {
        val stats = AppAnalytics.projectStatsFromCounts(
            clipCount = 3,
            zoomCount = 2,
            annotationCount = 1,
            captionCount = 4,
            audioRegionCount = 2,
            clipEndsMs = listOf(1000.0, 65_432.0, Double.NaN, -50.0),
        )
        assertEquals(3, stats.clipCount)
        assertEquals(2, stats.zoomCount)
        assertEquals(1, stats.annotationCount)
        assertEquals(4, stats.captionCount)
        assertEquals(2, stats.audioRegionCount)
        assertEquals(65.43, stats.durationSec, 0.0)

        val clamped = AppAnalytics.projectStatsFromCounts(
            clipCount = -2,
            zoomCount = 99_999,
            annotationCount = 0,
            captionCount = 0,
            audioRegionCount = 0,
            clipEndsMs = emptyList(),
        )
        assertEquals(0, clamped.clipCount)
        assertEquals(10_000, clamped.zoomCount)
        assertEquals(0.0, clamped.durationSec, 0.0)
    }

    @Test
    fun projectStatsFromCounts_roundsDurationAndIgnoresNonPositive() {
        val rounded = AppAnalytics.projectStatsFromCounts(
            clipCount = 0,
            zoomCount = 0,
            annotationCount = 0,
            captionCount = 0,
            audioRegionCount = 0,
            clipEndsMs = listOf(1_239.0),
        )
        assertEquals(1.24, rounded.durationSec, 0.0)

        val nonPositive = AppAnalytics.projectStatsFromCounts(
            clipCount = 0,
            zoomCount = 0,
            annotationCount = 0,
            captionCount = 0,
            audioRegionCount = 0,
            clipEndsMs = listOf(-5000.0, 0.0),
        )
        assertEquals(0.0, nonPositive.durationSec, 0.0)
    }

    @Test
    fun projectStatsFromDocument_nullDocumentIsEmpty() {
        val stats = AppAnalytics.projectStatsFromDocument(null)
        assertEquals(ProjectStats(0, 0, 0, 0, 0, 0.0), stats)
    }

    // ------------------------------------------------------------------ //
    // Export metadata parsing
    // ------------------------------------------------------------------ //

    @Test
    fun parseExportMeta_normalizesCanonicalKeys() {
        val meta = AppAnalytics.parseExportMetaFromMap(
            mapOf(
                "export_width" to 1280,
                "export_height" to 720,
                "export_fps" to 60,
                "export_mode" to "Quality",
                "pipeline_model" to "Modern-H264",
                "export_duration_sec" to 12.346,
                "encode_elapsed_ms" to 4321.4,
            ),
        )
        assertEquals(1280, meta.exportWidth)
        assertEquals(720, meta.exportHeight)
        assertEquals(60, meta.exportFps)
        assertEquals("quality", meta.exportMode)
        assertEquals("modern-h264", meta.pipelineModel)
        assertEquals(12.35, meta.exportDurationSec ?: -1.0, 0.0)
        assertEquals(4321L, meta.encodeElapsedMs)
    }

    @Test
    fun parseExportMeta_acceptsRendererAliasesAndNumericStrings() {
        val meta = AppAnalytics.parseExportMetaFromMap(
            mapOf(
                "width" to 1920,
                "height" to 1080,
                "frame_rate" to 30,
                "encoding_mode" to "fast-mode",
                "pipeline_model" to "legacy",
                "duration_sec" to "9.876",
                "elapsed_ms" to "1500",
            ),
        )
        assertEquals(1920, meta.exportWidth)
        assertEquals(1080, meta.exportHeight)
        assertEquals(30, meta.exportFps)
        assertEquals("fast-mode", meta.exportMode)
        assertEquals("legacy", meta.pipelineModel)
        assertEquals(9.88, meta.exportDurationSec ?: -1.0, 0.0)
        assertEquals(1500L, meta.encodeElapsedMs)
    }

    @Test
    fun parseExportMeta_clampsNegativeAndIgnoresInvalidValues() {
        val clamped = AppAnalytics.parseExportMetaFromMap(
            mapOf(
                "export_width" to -5,
                "export_height" to 0,
                "frame_rate" to 0,
                "encoding_mode" to "  ",
                "export_duration_sec" to -3,
                "encode_elapsed_ms" to -1,
            ),
        )
        assertEquals(0, clamped.exportWidth)
        assertEquals(0, clamped.exportHeight)
        assertEquals(0, clamped.exportFps)
        assertNull(clamped.exportMode)
        assertNull(clamped.pipelineModel)
        assertEquals(0.0, clamped.exportDurationSec ?: -1.0, 0.0)
        assertEquals(0L, clamped.encodeElapsedMs)

        val invalid = AppAnalytics.parseExportMetaFromMap(
            mapOf(
                "width" to Double.POSITIVE_INFINITY,
                "height" to "abc",
                "frame_rate" to true,
                "export_fps" to Double.NaN,
                "encoding_mode" to "null",
                "duration_sec" to Double.NEGATIVE_INFINITY,
                "elapsed_ms" to "nope",
            ),
        )
        assertNull(invalid.exportWidth)
        assertNull(invalid.exportHeight)
        assertNull(invalid.exportFps)
        assertNull(invalid.exportMode)
        assertNull(invalid.exportDurationSec)
        assertNull(invalid.encodeElapsedMs)
    }

    @Test
    fun parseExportMeta_nullIsEmpty() {
        assertEquals(ExportMeta(), AppAnalytics.parseExportMeta(null))
    }

    // ------------------------------------------------------------------ //
    // Event builders: parameter names, counts, and GA4 limits
    // ------------------------------------------------------------------ //

    @Test
    fun appOpenEvent_isValidAndWithinParamLimit() {
        val event = AppAnalytics.appOpenEvent(
            opensWeek = 3,
            opensMonth = 8,
            daysSinceInstall = 45,
            projectCount = 2,
            totalOpens = 11,
            totalExports = 4,
            totalRecordings = 6,
            avgRecordingSec = 32.346,
            launchType = "cold",
        )
        assertEquals("app_open", event.name)
        assertEquals(
            setOf(
                "opens_week",
                "opens_month",
                "days_since_install",
                "project_count",
                "total_opens",
                "total_exports",
                "total_recordings",
                "avg_recording_sec",
                "launch_type",
            ),
            event.params.keys,
        )
        assertEquals(9, event.params.size)
        assertEquals(3L, event.params["opens_week"])
        assertEquals(8L, event.params["opens_month"])
        assertEquals(45L, event.params["days_since_install"])
        assertEquals(2L, event.params["project_count"])
        assertEquals(11L, event.params["total_opens"])
        assertEquals(4L, event.params["total_exports"])
        assertEquals(6L, event.params["total_recordings"])
        assertEquals(32.35, event.params["avg_recording_sec"] as Double, 0.0)
        assertEquals("cold", event.params["launch_type"])
        assertEventWithinGa4Limits(event)

        val clamped = AppAnalytics.appOpenEvent(
            opensWeek = -1,
            opensMonth = -2,
            daysSinceInstall = -3,
            projectCount = -4,
            totalOpens = -5,
            totalExports = -6,
            totalRecordings = -7,
            avgRecordingSec = Double.NaN,
            launchType = "unexpected",
        )
        assertEquals(0L, clamped.params["opens_week"])
        assertEquals(0L, clamped.params["opens_month"])
        assertEquals(0L, clamped.params["days_since_install"])
        assertEquals(0L, clamped.params["project_count"])
        assertEquals(0L, clamped.params["total_opens"])
        assertEquals(0L, clamped.params["total_exports"])
        assertEquals(0L, clamped.params["total_recordings"])
        assertEquals(0.0, clamped.params["avg_recording_sec"] as Double, 0.0)
        assertEquals("warm", clamped.params["launch_type"])
        assertEventWithinGa4Limits(clamped)
    }

    @Test
    fun projectEvents_carryCountsAndRespectParamLimits() {
        val stats = ProjectStats(
            clipCount = 3,
            zoomCount = 2,
            annotationCount = 1,
            captionCount = 5,
            audioRegionCount = 2,
            durationSec = 65.43,
        )
        val created = AppAnalytics.projectCreatedEvent(projectCount = 4, stats = stats)
        assertEquals("project_created", created.name)
        assertEquals(
            setOf(
                "project_count",
                "clip_count",
                "zoom_count",
                "annotation_count",
                "caption_count",
                "audio_region_count",
                "duration_sec",
            ),
            created.params.keys,
        )
        assertEquals(7, created.params.size)
        assertEquals(4L, created.params["project_count"])
        assertEquals(3L, created.params["clip_count"])
        assertEquals(2L, created.params["zoom_count"])
        assertEquals(1L, created.params["annotation_count"])
        assertEquals(5L, created.params["caption_count"])
        assertEquals(2L, created.params["audio_region_count"])
        assertEquals(65.43, created.params["duration_sec"] as Double, 0.0)
        assertEventWithinGa4Limits(created)

        val saved = AppAnalytics.projectSavedEvent(4, stats)
        assertEquals("project_saved", saved.name)
        assertEquals(created.params, saved.params)
        assertEventWithinGa4Limits(saved)

        val opened = AppAnalytics.projectOpenedEvent(4, stats)
        assertEquals("project_opened", opened.name)
        assertEquals(
            setOf(
                "project_count",
                "clip_count",
                "zoom_count",
                "annotation_count",
                "caption_count",
                "duration_sec",
            ),
            opened.params.keys,
        )
        assertEquals(6, opened.params.size)
        assertFalse(opened.params.containsKey("audio_region_count"))
        assertEventWithinGa4Limits(opened)

        val deleted = AppAnalytics.projectDeletedEvent(removedCount = 2, projectCount = 1)
        assertEquals("project_deleted", deleted.name)
        assertEquals(mapOf("removed_count" to 2L, "project_count" to 1L), deleted.params)
        assertEventWithinGa4Limits(deleted)
    }

    @Test
    fun recordingStartedEvent_hasAllFunnelParams() {
        val event = AppAnalytics.recordingStartedEvent(
            micRequested = true,
            micActive = false,
            cameraRequested = true,
            cameraMode = "overlay",
            rawWidth = 1080,
            rawHeight = 2400,
            encodeWidth = 1080,
            encodeHeight = 2400,
            fps = 60,
        )
        assertEquals("recording_started", event.name)
        assertEquals(
            setOf(
                "has_mic",
                "mic_active",
                "has_camera",
                "camera_mode",
                "width",
                "height",
                "encode_width",
                "encode_height",
                "fps",
            ),
            event.params.keys,
        )
        assertEquals("true", event.params["has_mic"])
        assertEquals("false", event.params["mic_active"])
        assertEquals("true", event.params["has_camera"])
        assertEquals("overlay", event.params["camera_mode"])
        assertEquals(1080L, event.params["width"])
        assertEquals(2400L, event.params["height"])
        assertEquals(1080L, event.params["encode_width"])
        assertEquals(2400L, event.params["encode_height"])
        assertEquals(60L, event.params["fps"])
        assertEventWithinGa4Limits(event)

        val fallback = AppAnalytics.recordingStartedEvent(
            micRequested = false,
            micActive = false,
            cameraRequested = false,
            cameraMode = "  ",
            rawWidth = -1,
            rawHeight = -1,
            encodeWidth = -1,
            encodeHeight = -1,
            fps = -1,
        )
        assertEquals("none", fallback.params["camera_mode"])
        assertEquals(0L, fallback.params["width"])
        assertEquals(0L, fallback.params["height"])
        assertEquals(0L, fallback.params["encode_width"])
        assertEquals(0L, fallback.params["encode_height"])
        assertEquals(0L, fallback.params["fps"])
        assertEventWithinGa4Limits(fallback)
    }

    @Test
    fun recordingCompletedEvent_includesAverageSeconds() {
        val event = AppAnalytics.recordingCompletedEvent(
            durationMs = 12_500L,
            totalRecordingMs = 50_000L,
            totalRecordings = 4L,
            sizeBytes = 5L * 1024 * 1024,
            hasMic = true,
            hasCamera = false,
        )
        assertEquals("recording_completed", event.name)
        assertEquals(8, event.params.size)
        assertEquals(12.5, event.params["duration_sec"] as Double, 0.0)
        assertEquals(0.21, event.params["duration_min"] as Double, 0.0)
        assertEquals(0.21, event.params["avg_recording_min"] as Double, 0.0)
        assertEquals(12.5, event.params["avg_recording_sec"] as Double, 0.0)
        assertEquals(5.0, event.params["size_mb"] as Double, 0.0)
        assertEquals("true", event.params["has_mic"])
        assertEquals("false", event.params["has_camera"])
        assertEquals(4L, event.params["recording_count"])
        assertEventWithinGa4Limits(event)
    }

    @Test
    fun recordingCanceledEvent_sanitizesStage() {
        val event = AppAnalytics.recordingCanceledEvent("consent")
        assertEquals("recording_canceled", event.name)
        assertEquals(mapOf("stage" to "consent"), event.params)

        val blank = AppAnalytics.recordingCanceledEvent("   ")
        assertEquals("unknown", blank.params["stage"])
        assertEventWithinGa4Limits(blank)

        val longStage = AppAnalytics.recordingCanceledEvent("x".repeat(80))
        assertTrue((longStage.params["stage"] as String).length <= 32)
        assertEventWithinGa4Limits(longStage)
    }

    @Test
    fun exportCompletedEvent_mergesMetaWithinParamLimit() {
        val base = AppAnalytics.exportCompletedEvent(
            totalExports = 3,
            sizeBytes = 2L * 1024 * 1024,
            hasCaptions = true,
            captionSidecarOk = false,
            meta = ExportMeta(),
        )
        assertEquals("export_completed", base.name)
        assertEquals(
            setOf("export_count", "size_mb", "has_captions", "caption_sidecar_ok"),
            base.params.keys,
        )
        assertEquals(3L, base.params["export_count"])
        assertEquals(2.0, base.params["size_mb"] as Double, 0.0)
        assertEquals("true", base.params["has_captions"])
        assertEquals("false", base.params["caption_sidecar_ok"])
        assertEventWithinGa4Limits(base)

        val enriched = AppAnalytics.exportCompletedEvent(
            totalExports = 3,
            sizeBytes = 2L * 1024 * 1024,
            hasCaptions = true,
            captionSidecarOk = true,
            meta = ExportMeta(
                exportWidth = 1280,
                exportHeight = 720,
                exportFps = 60,
                exportMode = "quality",
                pipelineModel = "modern",
                exportDurationSec = 12.34,
                encodeElapsedMs = 4321,
            ),
        )
        assertEquals(11, enriched.params.size)
        assertTrue(enriched.params.size <= 25)
        assertEquals(1280L, enriched.params["export_width"])
        assertEquals(720L, enriched.params["export_height"])
        assertEquals(60L, enriched.params["export_fps"])
        assertEquals("quality", enriched.params["export_mode"])
        assertEquals("modern", enriched.params["pipeline_model"])
        assertEquals(12.34, enriched.params["export_duration_sec"] as Double, 0.0)
        assertEquals(4321L, enriched.params["encode_elapsed_ms"])
        assertEventWithinGa4Limits(enriched)
    }

    @Test
    fun recordingAppendedEvent_reportsDuration() {
        val event = AppAnalytics.recordingAppendedEvent(12_346L)
        assertEquals("recording_appended", event.name)
        assertEquals(12.35, event.params["duration_sec"] as Double, 0.0)
        assertEventWithinGa4Limits(event)

        val negative = AppAnalytics.recordingAppendedEvent(-5L)
        assertEquals(0.0, negative.params["duration_sec"] as Double, 0.0)
        assertEventWithinGa4Limits(negative)
    }

    @Test
    fun captionsStartedEvent_reportsModelLanguageAndWebcam() {
        val event = AppAnalytics.captionsStartedEvent("whisper-base", "", hasWebcam = true)
        assertEquals("auto_captions_started", event.name)
        assertEquals(setOf("model_id", "language", "has_webcam"), event.params.keys)
        assertEquals("whisper-base", event.params["model_id"])
        assertEquals("auto", event.params["language"])
        assertEquals("true", event.params["has_webcam"])
        assertEventWithinGa4Limits(event)

        val withLocale = AppAnalytics.captionsStartedEvent("whisper-small", "EN-US", hasWebcam = false)
        assertEquals("en-us", withLocale.params["language"])
        assertEquals("false", withLocale.params["has_webcam"])
        assertEventWithinGa4Limits(withLocale)
    }

    @Test
    fun signedOutEvent_hasNoParams() {
        val event = AppAnalytics.signedOutEvent()
        assertEquals("auth_signed_out", event.name)
        assertTrue(event.params.isEmpty())
        assertEventWithinGa4Limits(event)
    }

    @Test
    fun normalizeToken_stripsSeparatorsAndLowercases() {
        assertEquals("quality", AppAnalytics.normalizeToken(" Quality "))
        assertEquals("quality_control", AppAnalytics.normalizeToken("Quality Control"))
        assertEquals("fast-mode", AppAnalytics.normalizeToken("__Fast-Mode__"))
        assertEquals("qu", AppAnalytics.normalizeToken("Quality", 2))
    }
}
