package xyz.orachen.health.panel

import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.SleepSessionRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class HealthConnectMappingTest {

    private fun routePoints(count: Int): List<RoutePoint> = (0 until count).map { index ->
        RoutePoint(
            timeMs = index.toLong(),
            latitude = 30.0 + index * 1e-6,
            longitude = 120.0 + index * 1e-6,
            altitudeM = null,
        )
    }

    @Test
    fun exerciseTypeForSportMapsKnownIds() {
        assertEquals(
            ExerciseSessionRecord.EXERCISE_TYPE_RUNNING,
            HealthConnectMapping.exerciseTypeForSport(258),
        )
        assertEquals(
            ExerciseSessionRecord.EXERCISE_TYPE_WALKING,
            HealthConnectMapping.exerciseTypeForSport(257),
        )
        assertEquals(
            ExerciseSessionRecord.EXERCISE_TYPE_BIKING,
            HealthConnectMapping.exerciseTypeForSport(259),
        )
        assertEquals(
            ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_POOL,
            HealthConnectMapping.exerciseTypeForSport(262),
        )
        assertEquals(
            ExerciseSessionRecord.EXERCISE_TYPE_HIKING,
            HealthConnectMapping.exerciseTypeForSport(273),
        )
        assertEquals(
            ExerciseSessionRecord.EXERCISE_TYPE_HIKING,
            HealthConnectMapping.exerciseTypeForSport(274),
        )
        assertEquals(
            ExerciseSessionRecord.EXERCISE_TYPE_HIGH_INTENSITY_INTERVAL_TRAINING,
            HealthConnectMapping.exerciseTypeForSport(10001),
        )
    }

    @Test
    fun exerciseTypeForSportFallsBackToOtherWorkout() {
        assertEquals(
            ExerciseSessionRecord.EXERCISE_TYPE_OTHER_WORKOUT,
            HealthConnectMapping.exerciseTypeForSport(283),
        )
        assertEquals(
            ExerciseSessionRecord.EXERCISE_TYPE_OTHER_WORKOUT,
            HealthConnectMapping.exerciseTypeForSport(-1),
        )
        assertEquals(
            ExerciseSessionRecord.EXERCISE_TYPE_OTHER_WORKOUT,
            HealthConnectMapping.exerciseTypeForSport(999_999),
        )
    }

    @Test
    fun sleepStageTypeIsCaseInsensitive() {
        assertEquals(
            SleepSessionRecord.STAGE_TYPE_LIGHT,
            HealthConnectMapping.sleepStageType("light"),
        )
        assertEquals(
            SleepSessionRecord.STAGE_TYPE_DEEP,
            HealthConnectMapping.sleepStageType("DEEP"),
        )
        assertEquals(
            SleepSessionRecord.STAGE_TYPE_REM,
            HealthConnectMapping.sleepStageType("Rem"),
        )
        assertEquals(
            SleepSessionRecord.STAGE_TYPE_AWAKE,
            HealthConnectMapping.sleepStageType("awake"),
        )
        assertEquals(
            SleepSessionRecord.STAGE_TYPE_SLEEPING,
            HealthConnectMapping.sleepStageType("nap"),
        )
        assertEquals(
            SleepSessionRecord.STAGE_TYPE_UNKNOWN,
            HealthConnectMapping.sleepStageType("unknown"),
        )
    }

    @Test
    fun parseSleepStagesSortsClampsAndRemovesOverlaps() {
        val json = """
            [
              {"start_ms": 2000, "end_ms": 5000, "stage": "light"},
              {"start_ms": 4000, "end_ms": 8000, "stage": "deep"},
              {"start_ms": 9000, "end_ms": 20000, "stage": "rem"},
              {"start_ms": 15000, "end_ms": 15000, "stage": "awake"}
            ]
        """.trimIndent()

        val spans = HealthConnectMapping.parseSleepStages(json, 1000, 12000)

        assertEquals(3, spans.size)
        assertEquals(SleepStageSpan(2000, 5000, SleepSessionRecord.STAGE_TYPE_LIGHT), spans[0])
        assertEquals(SleepStageSpan(5000, 8000, SleepSessionRecord.STAGE_TYPE_DEEP), spans[1])
        assertEquals(SleepStageSpan(9000, 12000, SleepSessionRecord.STAGE_TYPE_REM), spans[2])
    }

    @Test
    fun parseSleepStagesRejectsInvalidInput() {
        assertTrue(HealthConnectMapping.parseSleepStages(null, 0, 1000).isEmpty())
        assertTrue(HealthConnectMapping.parseSleepStages("", 0, 1000).isEmpty())
        assertTrue(HealthConnectMapping.parseSleepStages("not-json", 0, 1000).isEmpty())
        assertTrue(HealthConnectMapping.parseSleepStages("[]", 0, 1000).isEmpty())
        assertTrue(
            HealthConnectMapping.parseSleepStages(
                """[{"start_ms": 10, "end_ms": 20, "stage": "light"}]""",
                1000,
                1000,
            ).isEmpty(),
        )
    }

    @Test
    fun routePointInSessionUsesExclusiveEnd() {
        val start = 1_000L
        val end = 2_000L

        // The start is inclusive, the end is exclusive (Health Connect's [start, end) rule).
        assertTrue(HealthConnectMapping.routePointInSession(start, start, end))
        assertTrue(HealthConnectMapping.routePointInSession(end - 1, start, end))
        assertFalse(HealthConnectMapping.routePointInSession(end, start, end))
        assertFalse(HealthConnectMapping.routePointInSession(end + 1, start, end))
        assertFalse(HealthConnectMapping.routePointInSession(start - 1, start, end))
    }

    @Test
    fun parseRoutePointsDropsPointsOutsideExclusiveSessionRange() {
        val json = """
            [
              [1500, 30.000003, 120.000003],
              [1000, 30.000001, 120.000001, 10.5],
              [2000, 30.000002, 120.000002],
              [999, 30.0, 120.0],
              [1999, 30.000004, 120.000004],
              [2100, 30.000005, 120.000005]
            ]
        """.trimIndent()

        val points = HealthConnectMapping.parseRoutePoints(json, 1_000L, 2_000L)

        assertEquals(listOf(1_000L, 1_500L, 1_999L), points.map { it.timeMs })
        assertEquals(10.5, points.first().altitudeM!!, 0.0)
    }

    @Test
    fun parseRoutePointsRejectsInvalidCoordinatesAndMalformedJson() {
        val json = """
            [
              [1000, 95.0, 120.0],
              [1100, 30.0, 200.0],
              [1200, 30.0, 120.0, 500.0],
              [1300, 30.0, 120.0, 99999.0]
            ]
        """.trimIndent()

        val points = HealthConnectMapping.parseRoutePoints(json, 1_000L, 2_000L)

        assertEquals(listOf(1_200L, 1_300L), points.map { it.timeMs })
        assertEquals(500.0, points[0].altitudeM!!, 0.0)
        assertNull(points[1].altitudeM)
        assertTrue(HealthConnectMapping.parseRoutePoints("not-json", 1_000L, 2_000L).isEmpty())
        assertTrue(HealthConnectMapping.parseRoutePoints("[]", 1_000L, 2_000L).isEmpty())
        assertTrue(HealthConnectMapping.parseRoutePoints(json, 2_000L, 1_000L).isEmpty())
    }

    @Test
    fun downsampleRouteKeepsSmallRoutesUntouched() {
        val points = routePoints(100)
        assertEquals(points, HealthConnectMapping.downsampleRoute(points, 4000))
    }

    @Test
    fun downsampleRouteAlwaysKeepsFirstAndLastPoint() {
        val points = routePoints(4002)
        val sampled = HealthConnectMapping.downsampleRoute(points, 4000)

        assertEquals(4000, sampled.size)
        assertEquals(points.first(), sampled.first())
        assertEquals(points.last(), sampled.last())
    }

    @Test
    fun downsampleRouteHandlesDegenerateLimits() {
        val points = routePoints(10)
        assertTrue(HealthConnectMapping.downsampleRoute(points, 0).isEmpty())
        assertEquals(
            listOf(points.first()),
            HealthConnectMapping.downsampleRoute(points, 1),
        )
    }

    @Test
    fun chunkBoundsCoversRangeContiguously() {
        val zone = ZoneId.of("Asia/Shanghai")
        val start = Instant.parse("2024-01-15T03:00:00Z").toEpochMilli()
        val end = Instant.parse("2024-04-20T03:00:00Z").toEpochMilli()

        val chunks = HealthConnectMapping.chunkBounds(start, end, zone)

        assertTrue(chunks.size >= 4)
        assertEquals(start, chunks.first().first)
        assertEquals(end, chunks.last().second)
        for ((chunkStart, chunkEnd) in chunks) {
            assertTrue(chunkEnd > chunkStart)
            assertTrue(chunkEnd - chunkStart <= 31L * 86_400_000L)
        }
        for (index in 1 until chunks.size) {
            assertEquals(chunks[index - 1].second, chunks[index].first)
        }
    }

    @Test
    fun chunkBoundsReturnsEmptyForInvalidRange() {
        val zone = ZoneId.of("Asia/Shanghai")
        assertTrue(HealthConnectMapping.chunkBounds(1000, 1000, zone).isEmpty())
        assertTrue(HealthConnectMapping.chunkBounds(2000, 1000, zone).isEmpty())
    }

    @Test
    fun leanBodyMassComputesFromBodyFat() {
        assertEquals(
            56.0,
            HealthConnectMapping.leanBodyMassKg(70.0, 20.0)!!,
            1e-9,
        )
    }

    @Test
    fun leanBodyMassRejectsImplausibleValues() {
        assertNull(HealthConnectMapping.leanBodyMassKg(70.0, null))
        assertNull(HealthConnectMapping.leanBodyMassKg(0.0, 20.0))
        assertNull(HealthConnectMapping.leanBodyMassKg(70.0, 0.0))
        assertNull(HealthConnectMapping.leanBodyMassKg(70.0, 80.0))
        assertNull(HealthConnectMapping.leanBodyMassKg(400.0, 1.0))
    }

    @Test
    fun parseIsoInstantAcceptsOffsetsAndZulu() {
        val expected = Instant.parse("2024-05-01T00:00:00Z")
        assertEquals(expected, HealthConnectMapping.parseIsoInstant("2024-05-01T08:00:00+08:00"))
        assertEquals(expected, HealthConnectMapping.parseIsoInstant("2024-05-01T00:00:00Z"))
        assertNull(HealthConnectMapping.parseIsoInstant(null))
        assertNull(HealthConnectMapping.parseIsoInstant(""))
        assertNull(HealthConnectMapping.parseIsoInstant("2024-05-01"))
    }

    @Test
    fun localDateHelpersRespectZone() {
        val zone = ZoneId.of("Asia/Shanghai")
        val localMidnight = Instant.parse("2024-04-30T16:00:00Z")

        assertEquals(localMidnight, HealthConnectMapping.dateStart("2024-05-01", zone))
        assertEquals(
            Instant.parse("2024-05-01T16:00:00Z"),
            HealthConnectMapping.dateEnd("2024-05-01", zone),
        )
        assertEquals("2024-05-01", HealthConnectMapping.dateOf(localMidnight.toEpochMilli(), zone))
        assertNull(HealthConnectMapping.dateStart("not-a-date", zone))
        assertNull(HealthConnectMapping.dateEnd("not-a-date", zone))
    }

    @Test
    fun scaleStepsSumsExactlyToDailyTotal() {
        val hourly = listOf(100.0, 250.0, 0.0, 333.0, 47.0)
        val scaled = HealthConnectMapping.scaleSteps(hourly, 935L)

        assertEquals(935L, scaled.sum())
        assertEquals(5, scaled.size)
        assertEquals(0L, scaled[2])
        // 100/730 of 935 ≈ 128, 250/730 ≈ 320, 333/730 ≈ 427, 47/730 ≈ 60
        assertEquals(128L, scaled[0])
        assertEquals(320L, scaled[1])
        assertEquals(427L, scaled[3])
        assertEquals(60L, scaled[4])
    }

    @Test
    fun scaleStepsPreservesProportionsAndHandlesRemainder() {
        val scaled = HealthConnectMapping.scaleSteps(listOf(1.0, 1.0, 1.0), 10L)

        assertEquals(10L, scaled.sum())
        assertEquals(listOf(4L, 3L, 3L), scaled)
    }

    @Test
    fun scaleStepsHandlesDegenerateInputs() {
        assertTrue(HealthConnectMapping.scaleSteps(emptyList(), 100L).isEmpty())
        assertEquals(listOf(0L, 0L), HealthConnectMapping.scaleSteps(listOf(5.0, 5.0), 0L))
        assertEquals(listOf(0L, 0L), HealthConnectMapping.scaleSteps(listOf(0.0, 0.0), 100L))
    }

    @Test
    fun scaleCaloriesSumsExactlyToDailyTotal() {
        val hourly = listOf(120.0, 80.0, 0.0, 300.0, 180.0)
        val scaled = HealthConnectMapping.scaleCalories(hourly, 935.0)

        assertEquals(935.0, scaled.sum(), 1e-9)
        assertEquals(0.0, scaled[2], 1e-9)
        // Proportions are preserved: 120/680 of 935 ≈ 165
        assertEquals(165.0, scaled[0], 0.5)
        assertEquals(412.5, scaled[3], 0.5)
    }

    @Test
    fun scaleCaloriesHandlesDegenerateInputs() {
        assertTrue(HealthConnectMapping.scaleCalories(emptyList(), 100.0).isEmpty())
        assertEquals(
            listOf(5.0, 5.0),
            HealthConnectMapping.scaleCalories(listOf(5.0, 5.0), 0.0),
        )
        assertEquals(
            listOf(0.0, 0.0),
            HealthConnectMapping.scaleCalories(listOf(0.0, 0.0), 100.0),
        )
    }

    @Test
    fun recordIdsAreStableAndKindSpecific() {
        assertEquals(
            HealthConnectMapping.recordId("steps", 42),
            HealthConnectMapping.recordId("steps", 42),
        )
        assertNotEquals(
            HealthConnectMapping.recordId("steps", 42),
            HealthConnectMapping.recordId("steps", 43),
        )
        assertNotEquals(
            HealthConnectMapping.recordId("steps", 42),
            HealthConnectMapping.recordId("sleep", 42),
        )
    }
}
