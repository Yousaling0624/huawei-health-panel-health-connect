package xyz.orachen.health.panel

import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.SleepSessionRecord
import org.json.JSONArray
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId

internal data class RoutePoint(
    val timeMs: Long,
    val latitude: Double,
    val longitude: Double,
    val altitudeM: Double?,
)

internal data class SleepStageSpan(
    val startMs: Long,
    val endMs: Long,
    val type: Int,
)

/** Pure, JVM-testable helpers used by [HealthConnectExporter]. */
internal object HealthConnectMapping {
    fun exerciseTypeForSport(sportId: Int): Int = when (sportId) {
        140 -> ExerciseSessionRecord.EXERCISE_TYPE_STRENGTH_TRAINING
        210 -> ExerciseSessionRecord.EXERCISE_TYPE_ROCK_CLIMBING
        257 -> ExerciseSessionRecord.EXERCISE_TYPE_WALKING
        258 -> ExerciseSessionRecord.EXERCISE_TYPE_RUNNING
        259 -> ExerciseSessionRecord.EXERCISE_TYPE_BIKING
        260 -> ExerciseSessionRecord.EXERCISE_TYPE_BIKING_STATIONARY
        262 -> ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_POOL
        264 -> ExerciseSessionRecord.EXERCISE_TYPE_RUNNING_TREADMILL
        265 -> ExerciseSessionRecord.EXERCISE_TYPE_ELLIPTICAL
        266 -> ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_OPEN_WATER
        273 -> ExerciseSessionRecord.EXERCISE_TYPE_HIKING
        274 -> ExerciseSessionRecord.EXERCISE_TYPE_HIKING
        280 -> ExerciseSessionRecord.EXERCISE_TYPE_RUNNING
        281 -> ExerciseSessionRecord.EXERCISE_TYPE_ROWING_MACHINE
        283 -> ExerciseSessionRecord.EXERCISE_TYPE_OTHER_WORKOUT
        10001 -> ExerciseSessionRecord.EXERCISE_TYPE_HIGH_INTENSITY_INTERVAL_TRAINING
        else -> ExerciseSessionRecord.EXERCISE_TYPE_OTHER_WORKOUT
    }

    fun sleepStageType(stage: String): Int = when (stage.lowercase()) {
        "light" -> SleepSessionRecord.STAGE_TYPE_LIGHT
        "deep" -> SleepSessionRecord.STAGE_TYPE_DEEP
        "rem" -> SleepSessionRecord.STAGE_TYPE_REM
        "awake" -> SleepSessionRecord.STAGE_TYPE_AWAKE
        "nap" -> SleepSessionRecord.STAGE_TYPE_SLEEPING
        else -> SleepSessionRecord.STAGE_TYPE_UNKNOWN
    }

    /** Parses the panel's stages_json and clamps every stage into the session interval. */
    fun parseSleepStages(json: String?, sessionStartMs: Long, sessionEndMs: Long): List<SleepStageSpan> {
        if (json.isNullOrBlank() || sessionEndMs <= sessionStartMs) return emptyList()
        val raw = runCatching {
            val array = JSONArray(json)
            (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                val start = item.optLong("start_ms", 0L)
                val end = item.optLong("end_ms", 0L)
                if (end <= start) return@mapNotNull null
                SleepStageSpan(start, end, sleepStageType(item.optString("stage", "")))
            }
        }.getOrDefault(emptyList())
        if (raw.isEmpty()) return emptyList()

        val result = mutableListOf<SleepStageSpan>()
        for (span in raw.sortedBy { it.startMs }) {
            var start = maxOf(span.startMs, sessionStartMs)
            val end = minOf(span.endMs, sessionEndMs)
            if (result.isNotEmpty() && start < result.last().endMs) start = result.last().endMs
            if (end > start) result += SleepStageSpan(start, end, span.type)
        }
        return result
    }

    /**
     * Health Connect requires an exercise route's locations to fall inside the parent
     * session's `[startTime, endTime)` range: the start is inclusive, the end is exclusive.
     * A point at the exact end timestamp makes [ExerciseSessionRecord]'s constructor throw
     * "route can not be out of parent time range."
     */
    fun routePointInSession(timeMs: Long, startMs: Long, endMs: Long): Boolean =
        timeMs >= startMs && timeMs < endMs

    /**
     * Parses Huawei's decompressed track JSON into route points that are valid for the
     * parent workout's `[startMs, endMs)` interval.
     */
    fun parseRoutePoints(
        json: String,
        startMs: Long,
        endMs: Long,
        maxPoints: Int = 4000,
    ): List<RoutePoint> {
        if (endMs <= startMs || maxPoints <= 0) return emptyList()
        val array = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
        val points = ArrayList<RoutePoint>(minOf(array.length(), maxPoints))
        for (index in 0 until array.length()) {
            val item = array.optJSONArray(index) ?: continue
            if (item.length() < 3) continue
            val timeMs = item.optLong(0, 0L)
            val latitude = item.optDouble(1, Double.NaN)
            val longitude = item.optDouble(2, Double.NaN)
            if (!routePointInSession(timeMs, startMs, endMs)) continue
            if (!latitude.isFinite() || latitude !in -90.0..90.0) continue
            if (!longitude.isFinite() || longitude !in -180.0..180.0) continue
            val altitude = if (item.length() > 3 && !item.isNull(3)) {
                item.optDouble(3, Double.NaN).takeIf { it.isFinite() && it in -500.0..10_000.0 }
            } else {
                null
            }
            points += RoutePoint(timeMs, latitude, longitude, altitude)
        }
        if (points.isEmpty()) return emptyList()
        points.sortBy { it.timeMs }
        return downsampleRoute(points, maxPoints)
    }

    /** Keeps at most [maxPoints] route points, always including the first and last. */
    fun downsampleRoute(points: List<RoutePoint>, maxPoints: Int = 4000): List<RoutePoint> {
        if (maxPoints <= 0) return emptyList()
        if (points.size <= maxPoints) return points
        if (maxPoints == 1) return listOf(points.first())
        val result = ArrayList<RoutePoint>(maxPoints)
        val step = (points.size - 1).toDouble() / (maxPoints - 1).toDouble()
        for (index in 0 until maxPoints) {
            val source = if (index == maxPoints - 1) {
                points.lastIndex
            } else {
                (index * step).toInt().coerceIn(0, points.size - 1)
            }
            result += points[source]
        }
        return result
    }

    /** Splits [startMs, endMs) into chunks of at most [chunkDays] local calendar days. */
    fun chunkBounds(
        startMs: Long,
        endMs: Long,
        zone: ZoneId,
        chunkDays: Long = 31,
    ): List<Pair<Long, Long>> {
        if (endMs <= startMs) return emptyList()
        val chunks = mutableListOf<Pair<Long, Long>>()
        var cursor = startMs
        while (cursor < endMs) {
            val startDate = Instant.ofEpochMilli(cursor).atZone(zone).toLocalDate()
            var next = startDate.plusDays(chunkDays).atStartOfDay(zone).toInstant().toEpochMilli()
            if (next <= cursor) next = cursor + chunkDays * 86_400_000L
            val chunkEnd = minOf(next, endMs)
            chunks += cursor to chunkEnd
            cursor = chunkEnd
        }
        return chunks
    }

    fun recordId(kind: String, key: Any): String = "huawei-$kind-$key"

    fun leanBodyMassKg(weightKg: Double, bodyFatPct: Double?): Double? {
        if (weightKg <= 0.0 || bodyFatPct == null || bodyFatPct !in 1.0..75.0) return null
        val lean = weightKg * (1.0 - bodyFatPct / 100.0)
        return lean.takeIf { it in 5.0..300.0 }
    }

    fun parseIsoInstant(value: String?): Instant? {
        if (value.isNullOrBlank()) return null
        return runCatching { OffsetDateTime.parse(value).toInstant() }
            .recoverCatching { Instant.parse(value) }
            .getOrNull()
    }

    fun dateStart(date: String, zone: ZoneId): Instant? =
        runCatching { LocalDate.parse(date).atStartOfDay(zone).toInstant() }.getOrNull()

    fun dateEnd(date: String, zone: ZoneId): Instant? =
        runCatching { LocalDate.parse(date).plusDays(1).atStartOfDay(zone).toInstant() }.getOrNull()

    fun dateOf(epochMs: Long, zone: ZoneId): String =
        Instant.ofEpochMilli(epochMs).atZone(zone).toLocalDate().toString()

    fun clamp(value: Double, min: Double, max: Double): Double = value.coerceIn(min, max)

    /** Distributes [total] integer steps across [values], preserving their proportions. */
    fun scaleSteps(values: List<Double>, total: Long): List<Long> {
        if (values.isEmpty()) return emptyList()
        val sum = values.sum()
        if (sum <= 0.0 || total <= 0L) return values.map { 0L }
        val exact = values.map { it * total / sum }
        val counts = exact.map { kotlin.math.floor(it).toLong() }.toMutableList()
        var remainder = total - counts.sum()
        if (remainder > 0) {
            val order = exact.indices.sortedByDescending { exact[it] - counts[it] }
            var index = 0
            while (remainder > 0) {
                counts[order[index % order.size]] += 1
                remainder -= 1
                index += 1
            }
        } else if (remainder < 0) {
            val order = exact.indices.sortedByDescending { counts[it] }
            for (index in order) {
                if (remainder == 0L) break
                if (counts[index] > 0L) {
                    val delta = minOf(counts[index], -remainder)
                    counts[index] -= delta
                    remainder += delta
                }
            }
        }
        return counts
    }

    /** Scales calorie values so their sum equals [total] (the authoritative daily total). */
    fun scaleCalories(values: List<Double>, total: Double): List<Double> {
        if (values.isEmpty()) return emptyList()
        val sum = values.sum()
        if (sum <= 0.0 || total <= 0.0) return values
        val scaled = values.map { it * total / sum }.toMutableList()
        val residual = total - scaled.sum()
        if (scaled.isNotEmpty() && residual != 0.0) {
            val largest = scaled.indices.maxBy { scaled[it] }
            scaled[largest] += residual
        }
        return scaled
    }
}
