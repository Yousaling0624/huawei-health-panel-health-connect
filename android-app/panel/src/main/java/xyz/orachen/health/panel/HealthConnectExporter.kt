package xyz.orachen.health.panel

import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.BodyFatRecord
import androidx.health.connect.client.records.BodyTemperatureMeasurementLocation
import androidx.health.connect.client.records.BodyTemperatureRecord
import androidx.health.connect.client.records.BodyWaterMassRecord
import androidx.health.connect.client.records.BoneMassRecord
import androidx.health.connect.client.records.BasalMetabolicRateRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ElevationGainedRecord
import androidx.health.connect.client.records.ExerciseRoute
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.HeartRateVariabilityRmssdRecord
import androidx.health.connect.client.records.HeightRecord
import androidx.health.connect.client.records.LeanBodyMassRecord
import androidx.health.connect.client.records.OxygenSaturationRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.RespiratoryRateRecord
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.Vo2MaxRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.records.metadata.Device
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.Energy
import androidx.health.connect.client.units.Length
import androidx.health.connect.client.units.Mass
import androidx.health.connect.client.units.Percentage
import androidx.health.connect.client.units.Power
import androidx.health.connect.client.units.Temperature
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.Executors
import java.util.zip.GZIPInputStream
import kotlin.math.roundToLong
import kotlin.reflect.KClass

/**
 * Writes the locally unpacked Huawei Health data (panel.sqlite) into Android Health Connect.
 * Runs entirely on-device; nothing leaves the phone.
 */
internal object HealthConnectExporter {
    private const val PREFS = "panel_prefs"
    private const val KEY_AUTO = "health_connect_auto_export"
    private const val KEY_WATERMARK = "health_connect_watermark_ms"
    private const val KEY_LAST_RESULT = "health_connect_last_result"
    private const val KEY_LAST_EXPORT_MS = "health_connect_last_export_ms"

    private const val BATCH_SIZE = 500
    private const val MAX_ROUTE_POINTS = 4000
    private const val ROLLING_WINDOW_MS = 3L * 86_400_000L
    private const val ROUTE_PERMISSION = "android.permission.health.WRITE_EXERCISE_ROUTE"

    private val stepsPermission = HealthPermission.getWritePermission(StepsRecord::class)
    private val distancePermission = HealthPermission.getWritePermission(DistanceRecord::class)
    private val activeCaloriesPermission = HealthPermission.getWritePermission(ActiveCaloriesBurnedRecord::class)
    private val basalPermission = HealthPermission.getWritePermission(BasalMetabolicRateRecord::class)
    private val heartRatePermission = HealthPermission.getWritePermission(HeartRateRecord::class)
    private val restingHeartRatePermission = HealthPermission.getWritePermission(RestingHeartRateRecord::class)
    private val hrvPermission = HealthPermission.getWritePermission(HeartRateVariabilityRmssdRecord::class)
    private val oxygenPermission = HealthPermission.getWritePermission(OxygenSaturationRecord::class)
    private val respiratoryPermission = HealthPermission.getWritePermission(RespiratoryRateRecord::class)
    private val sleepPermission = HealthPermission.getWritePermission(SleepSessionRecord::class)
    private val exercisePermission = HealthPermission.getWritePermission(ExerciseSessionRecord::class)
    private val weightPermission = HealthPermission.getWritePermission(WeightRecord::class)
    private val bodyFatPermission = HealthPermission.getWritePermission(BodyFatRecord::class)
    private val waterMassPermission = HealthPermission.getWritePermission(BodyWaterMassRecord::class)
    private val leanMassPermission = HealthPermission.getWritePermission(LeanBodyMassRecord::class)
    private val boneMassPermission = HealthPermission.getWritePermission(BoneMassRecord::class)
    private val heightPermission = HealthPermission.getWritePermission(HeightRecord::class)
    private val vo2Permission = HealthPermission.getWritePermission(Vo2MaxRecord::class)
    private val bodyTemperaturePermission = HealthPermission.getWritePermission(BodyTemperatureRecord::class)
    private val elevationPermission = HealthPermission.getWritePermission(ElevationGainedRecord::class)

    private val corePermissions = setOf(
        stepsPermission, distancePermission, activeCaloriesPermission, basalPermission,
        heartRatePermission, restingHeartRatePermission, hrvPermission, oxygenPermission,
        respiratoryPermission, sleepPermission, exercisePermission, weightPermission,
        bodyFatPermission, waterMassPermission, leanMassPermission, boneMassPermission,
        heightPermission, vo2Permission, bodyTemperaturePermission, elevationPermission,
    )

    private val watchDevice = Device(type = Device.TYPE_WATCH, manufacturer = "Huawei")
    private val scaleDevice = Device(type = Device.TYPE_SCALE, manufacturer = "Huawei")

    private val executor = Executors.newSingleThreadExecutor()

    data class ExportState(
        val busy: Boolean = false,
        val message: String? = null,
        val error: Boolean = false,
        val autoExport: Boolean = false,
        val permissionGranted: Int = 0,
        val permissionTotal: Int = 0,
        val lastExportMs: Long = 0,
        val watermarkMs: Long = 0,
        val lastResult: String? = null,
        val eventSeq: Int = 0,
    )

    @Volatile
    private var state = ExportState()

    private var listener: ((ExportState) -> Unit)? = null

    @Synchronized
    fun setListener(callback: ((ExportState) -> Unit)?) {
        listener = callback
        if (callback != null) callback(state)
    }

    fun requiredPermissions(): Set<String> = corePermissions

    fun permissionsToRequest(): Set<String> = corePermissions + ROUTE_PERMISSION

    fun availability(context: Context): Int = runCatching {
        HealthConnectClient.getSdkStatus(context.applicationContext)
    }.getOrDefault(HealthConnectClient.SDK_UNAVAILABLE)

    fun statusLabel(context: Context): String = when (availability(context)) {
        HealthConnectClient.SDK_AVAILABLE -> "可用"
        HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED -> "需要更新 Health Connect"
        HealthConnectClient.SDK_UNAVAILABLE -> "需要安装 Health Connect"
        else -> "无法检测 Health Connect 状态"
    }

    fun statusJson(context: Context): String {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val availability = availability(app)
        val current = synchronized(this) { state }
        val lastResult = prefs.getString(KEY_LAST_RESULT, null)
            ?.let { runCatching { JSONObject(it) }.getOrNull() }
        return JSONObject()
            .put("available", availability == HealthConnectClient.SDK_AVAILABLE)
            .put("availability", availability)
            .put("status_label", statusLabel(app))
            .put("busy", current.busy)
            .put("message", current.message ?: JSONObject.NULL)
            .put("error", current.error)
            .put("auto_export", prefs.getBoolean(KEY_AUTO, false))
            .put("permission_granted", current.permissionGranted)
            .put("permission_total", permissionsToRequest().size)
            .put("last_export_ms", prefs.getLong(KEY_LAST_EXPORT_MS, 0L))
            .put("watermark_ms", prefs.getLong(KEY_WATERMARK, 0L))
            .put("last_result", lastResult ?: JSONObject.NULL)
            .put("event_seq", current.eventSeq)
            .toString()
    }

    fun refresh(context: Context) {
        val app = context.applicationContext
        executor.execute {
            val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val granted = runCatching { runBlocking { queryGranted(app) } }.getOrDefault(emptySet())
            synchronized(this) {
                state = state.copy(
                    autoExport = prefs.getBoolean(KEY_AUTO, false),
                    permissionGranted = granted.count { it in permissionsToRequest() },
                    permissionTotal = permissionsToRequest().size,
                    lastExportMs = prefs.getLong(KEY_LAST_EXPORT_MS, 0L),
                    watermarkMs = prefs.getLong(KEY_WATERMARK, 0L),
                    lastResult = prefs.getString(KEY_LAST_RESULT, null),
                )
            }
            updateState(state)
        }
    }

    fun checkPermissions(context: Context, callback: (Set<String>) -> Unit) {
        val app = context.applicationContext
        executor.execute {
            val granted = runCatching { runBlocking { queryGranted(app) } }.getOrDefault(emptySet())
            synchronized(this) {
                state = state.copy(
                    permissionGranted = granted.count { it in permissionsToRequest() },
                    permissionTotal = permissionsToRequest().size,
                )
            }
            updateState(state)
            callback(granted)
        }
    }

    fun setAutoExport(context: Context, enabled: Boolean) {
        val app = context.applicationContext
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_AUTO, enabled)
            .apply()
        synchronized(this) { state = state.copy(autoExport = enabled) }
        updateState(state)
    }

    /** Called after a successful Huawei sync/import; writes only when the user opted in. */
    fun onSyncCompleted(context: Context) {
        val app = context.applicationContext
        executor.execute {
            val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (!prefs.getBoolean(KEY_AUTO, false)) return@execute
            if (availability(app) != HealthConnectClient.SDK_AVAILABLE) return@execute
            val granted = runCatching { runBlocking { queryGranted(app) } }.getOrDefault(emptySet())
            if (granted.none { it in corePermissions }) return@execute
            runExport(app, full = false)
        }
    }

    fun startExport(context: Context, full: Boolean) {
        val app = context.applicationContext
        executor.execute { runExport(app, full) }
    }

    fun openSettingsIntent(context: Context): Intent {
        val app = context.applicationContext
        return if (availability(app) == HealthConnectClient.SDK_AVAILABLE) {
            Intent(HealthConnectClient.ACTION_HEALTH_CONNECT_SETTINGS)
        } else {
            Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=com.google.android.apps.healthdata"))
                .setPackage("com.android.vending")
        }
    }

    private fun runExport(app: Context, full: Boolean) {
        synchronized(this) {
            if (state.busy) return
            state = state.copy(
                busy = true,
                message = "正在准备写入 Health Connect…",
                error = false,
                eventSeq = state.eventSeq + 1,
            )
        }
        updateState(state)

        try {
            val availability = availability(app)
            if (availability != HealthConnectClient.SDK_AVAILABLE) {
                finishWithError(statusLabel(app))
                return
            }
            val granted = runBlocking { queryGranted(app) }
            if (granted.none { it in corePermissions }) {
                finishWithError("请先授权 Health Connect 写入权限")
                return
            }
            val database = File(app.noBackupFilesDir, "panel.sqlite")
            if (!database.isFile) {
                finishWithError("本机还没有已解密的健康数据，请先同步华为运动健康")
                return
            }
            val result = runBlocking {
                exportDatabase(app, database, granted, full) { message, _ ->
                    publishProgress(message)
                }
            }
            if (result.total == 0) {
                val message = if (result.skipped > 0) {
                    buildString {
                        append("Health Connect 拒绝了 ${result.skipped} 条记录")
                        result.failures.firstOrNull()?.let { append("（$it）") }
                    }
                } else {
                    result.message ?: "没有可写入的新数据"
                }
                finishWithMessage(message, error = result.skipped > 0)
                return
            }
            val now = System.currentTimeMillis()
            val missing = corePermissions - granted
            val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            prefs.edit()
                .putLong(KEY_WATERMARK, now)
                .putLong(KEY_LAST_EXPORT_MS, now)
                .putString(KEY_LAST_RESULT, result.toJson(now).toString())
                .apply()
            val message = buildString {
                append("已写入 ${result.total} 条记录")
                if (result.skipped > 0) append("，跳过 ${result.skipped} 条")
                if (missing.isNotEmpty()) append("；部分数据类型未授权")
                result.failures.firstOrNull()?.let { append("（$it）") }
            }
            synchronized(this) {
                state = state.copy(
                    busy = false,
                    message = message,
                    error = false,
                    permissionGranted = granted.count { it in permissionsToRequest() },
                    permissionTotal = permissionsToRequest().size,
                    lastExportMs = now,
                    watermarkMs = now,
                    lastResult = prefs.getString(KEY_LAST_RESULT, null),
                    eventSeq = state.eventSeq + 1,
                )
            }
            updateState(state)
        } catch (error: SecurityException) {
            finishWithError("Health Connect 权限不足，请重新授权")
        } catch (error: Exception) {
            val detail = error.message?.lineSequence()?.firstOrNull()?.take(140)
                ?: error.javaClass.simpleName
            finishWithError("写入 Health Connect 失败：$detail")
        }
    }

    private fun publishProgress(message: String) {
        synchronized(this) {
            state = state.copy(
                busy = true,
                message = message,
                error = false,
                eventSeq = state.eventSeq + 1,
            )
        }
        updateState(state)
    }

    private fun finishWithError(message: String) {
        synchronized(this) {
            state = state.copy(
                busy = false,
                message = message,
                error = true,
                eventSeq = state.eventSeq + 1,
            )
        }
        updateState(state)
    }

    private fun finishWithMessage(message: String, error: Boolean) {
        synchronized(this) {
            state = state.copy(
                busy = false,
                message = message,
                error = error,
                eventSeq = state.eventSeq + 1,
            )
        }
        updateState(state)
    }

    @Synchronized
    private fun updateState(next: ExportState) {
        state = next
        listener?.invoke(next)
    }

    private suspend fun queryGranted(app: Context): Set<String> {
        if (availability(app) != HealthConnectClient.SDK_AVAILABLE) return emptySet()
        return HealthConnectClient.getOrCreate(app).permissionController.getGrantedPermissions()
    }

    private suspend fun exportDatabase(
        app: Context,
        database: File,
        granted: Set<String>,
        full: Boolean,
        progress: (String, Double) -> Unit,
    ): ExportResult {
        val client = HealthConnectClient.getOrCreate(app)
        val zone = ZoneId.systemDefault()
        val nowMs = System.currentTimeMillis()
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val watermark = prefs.getLong(KEY_WATERMARK, 0L)
        val db = SQLiteDatabase.openDatabase(database.path, null, SQLiteDatabase.OPEN_READONLY)
        try {
            val minMs = minDataTime(db, zone) ?: return ExportResult(emptyMap(), 0, emptyList(), "没有可写入的健康数据")
            val rawStartMs = if (full || watermark <= 0L) minMs else maxOf(minMs, watermark - ROLLING_WINDOW_MS)
            // Align to local midnight so the first day of an incremental window is read in full.
            val startMs = HealthConnectMapping.dateStart(HealthConnectMapping.dateOf(rawStartMs, zone), zone)
                ?.toEpochMilli() ?: rawStartMs
            val chunks = HealthConnectMapping.chunkBounds(startMs, nowMs, zone)
            if (chunks.isEmpty()) return ExportResult(emptyMap(), 0, emptyList(), "没有可写入的健康数据")
            val counts = mutableMapOf<String, Int>()
            val failures = mutableListOf<String>()
            val writer = RecordWriter(client, granted, counts, failures)
            chunks.forEachIndexed { index, (chunkStart, chunkEnd) ->
                progress(
                    "正在写入 ${HealthConnectMapping.dateOf(chunkStart, zone)} 起的数据…",
                    index.toDouble() / chunks.size,
                )
                writeChunk(writer, db, zone, chunkStart, chunkEnd, nowMs)
                writer.flush()
                progress("已写入 ${writer.total} 条记录…", (index + 1).toDouble() / chunks.size)
            }
            return ExportResult(counts.toMap(), writer.skipped, failures, null)
        } finally {
            db.close()
        }
    }

    private fun minDataTime(db: SQLiteDatabase, zone: ZoneId): Long? {
        var min: Long? = null
        fun consider(value: Long?) {
            if (value != null && value > 0L) min = min?.let { minOf(it, value) } ?: value
        }
        runCatching {
            db.rawQuery("SELECT MIN(ts_ms) FROM vitals_points", null).use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) consider(cursor.getLong(0))
            }
        }
        runCatching {
            db.rawQuery("SELECT MIN(start_ms) FROM sleep_sessions", null).use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) consider(cursor.getLong(0))
            }
        }
        runCatching {
            db.rawQuery("SELECT MIN(start_ms) FROM workouts", null).use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) consider(cursor.getLong(0))
            }
        }
        runCatching {
            db.rawQuery("SELECT MIN(start_ms) FROM body_composition", null).use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) consider(cursor.getLong(0))
            }
        }
        runCatching {
            db.rawQuery("SELECT MIN(date) FROM daily_summary", null).use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) {
                    HealthConnectMapping.dateStart(cursor.getString(0), zone)?.toEpochMilli()?.let(::consider)
                }
            }
        }
        return min
    }

    private suspend fun writeChunk(
        writer: RecordWriter,
        db: SQLiteDatabase,
        zone: ZoneId,
        chunkStart: Long,
        chunkEnd: Long,
        nowMs: Long,
    ) {
        val startDate = HealthConnectMapping.dateOf(chunkStart, zone)
        val endDate = HealthConnectMapping.dateOf(chunkEnd - 1, zone)
        val daily = readDaily(db, startDate, endDate)
        val vitals = readVitals(db, chunkStart, chunkEnd)
        val sleeps = readSleeps(db, chunkStart, chunkEnd)
        val workouts = readWorkouts(db, chunkStart, chunkEnd)
        val bodies = readBodies(db, chunkStart, chunkEnd)
        val now = Instant.ofEpochMilli(nowMs)
        val byMetric = vitals.groupBy { it.metric }

        writeSteps(writer, daily, byMetric["steps_hourly"].orEmpty(), zone, now)
        writeActiveCalories(writer, daily, byMetric["calories_hourly"].orEmpty(), zone, now)
        writeDistance(writer, daily, zone, now)
        writeBasalMetabolicRate(writer, daily, bodies, zone, now)
        writeHeartRate(writer, byMetric["heart_rate"].orEmpty(), zone, now, nowMs)
        writeRestingHeartRate(writer, daily, byMetric["resting_hr"].orEmpty(), zone, now, nowMs)
        writeHeartRateVariability(writer, daily, byMetric["hrv_rmssd"].orEmpty(), zone, now, nowMs)
        writeOxygenSaturation(writer, daily, byMetric["spo2"].orEmpty(), zone, now, nowMs)
        writeBodyTemperature(writer, byMetric["body_temperature"].orEmpty(), zone, now, nowMs)
        writeRespiratoryRate(writer, daily, zone, now)
        writeSleep(writer, sleeps, zone, now, nowMs)
        val vo2Dates = writeWorkouts(writer, workouts, zone, now, nowMs)
        writeVo2Max(writer, daily, vo2Dates, zone, now)
        writeBodyComposition(writer, bodies, zone, now, nowMs)
    }

    private suspend fun writeSteps(
        writer: RecordWriter,
        daily: List<DailyRow>,
        hourly: List<VitalRow>,
        zone: ZoneId,
        now: Instant,
    ) {
        if (!writer.has(stepsPermission)) return
        val nowMs = now.toEpochMilli()
        val dailyByDate = daily.associateBy { it.date }
        val pointsByDate = hourly
            .filter { it.value >= 1.0 && it.ts < nowMs }
            .groupBy { HealthConnectMapping.dateOf(it.ts, zone) }
        val handledDates = mutableSetOf<String>()

        for ((date, points) in pointsByDate.toSortedMap()) {
            val row = dailyByDate[date]
            val dailySteps = row?.steps
            if (dailySteps == null || dailySteps <= 0L) {
                writeHourlySteps(
                    writer,
                    points,
                    points.map { it.value.roundToLong().coerceAtLeast(1L) },
                    zone,
                    now,
                    0L,
                )
                writer.scheduleDelete(
                    StepsRecord::class,
                    listOf(HealthConnectMapping.recordId("steps-d", date)),
                )
            } else {
                val hourlySum = points.sumOf { it.value }
                val ratio = if (hourlySum > 0.0) dailySteps.toDouble() / hourlySum else Double.POSITIVE_INFINITY
                if (ratio in 0.25..4.0) {
                    // The daily summary is authoritative; scale hourly values so their sum matches it.
                    writeHourlySteps(
                        writer,
                        points,
                        HealthConnectMapping.scaleSteps(points.map { it.value }, dailySteps),
                        zone,
                        now,
                        row.updated,
                    )
                    writer.scheduleDelete(
                        StepsRecord::class,
                        listOf(HealthConnectMapping.recordId("steps-d", date)),
                    )
                } else {
                    writeDailySteps(writer, row, zone, now)
                    writer.scheduleDelete(
                        StepsRecord::class,
                        points.map { HealthConnectMapping.recordId("steps-h", it.ts) },
                    )
                }
            }
            handledDates += date
        }

        for (row in daily) {
            if (row.date in handledDates) continue
            writeDailySteps(writer, row, zone, now)
        }
    }

    private suspend fun writeHourlySteps(
        writer: RecordWriter,
        points: List<VitalRow>,
        counts: List<Long>,
        zone: ZoneId,
        now: Instant,
        dailyUpdated: Long,
    ) {
        for ((index, point) in points.withIndex()) {
            val count = counts.getOrElse(index) { 0L }
            if (count <= 0L) {
                // Scaling may round an hour down to zero; drop any record written for it earlier.
                writer.scheduleDelete(
                    StepsRecord::class,
                    listOf(HealthConnectMapping.recordId("steps-h", point.ts)),
                )
                continue
            }
            val start = Instant.ofEpochMilli(point.ts)
            val end = minOf(start.plusSeconds(3600), now)
            if (end <= start) continue
            writer.add(
                "steps",
                StepsRecord(
                    startTime = start,
                    startZoneOffset = offset(zone, start),
                    endTime = end,
                    endZoneOffset = offset(zone, end),
                    count = count,
                    metadata = autoMetadata(
                        HealthConnectMapping.recordId("steps-h", point.ts),
                        hourlyVersion(point, dailyUpdated),
                    ),
                ),
            )
        }
    }

    private suspend fun writeDailySteps(
        writer: RecordWriter,
        row: DailyRow,
        zone: ZoneId,
        now: Instant,
    ) {
        val steps = row.steps ?: return
        if (steps <= 0L) return
        val (start, end) = dailyInterval(row.date, zone, now) ?: return
        writer.add(
            "steps",
            StepsRecord(
                startTime = start,
                startZoneOffset = offset(zone, start),
                endTime = end,
                endZoneOffset = offset(zone, end),
                count = steps,
                metadata = autoMetadata(HealthConnectMapping.recordId("steps-d", row.date), row.updated),
            ),
        )
    }

    private suspend fun writeActiveCalories(
        writer: RecordWriter,
        daily: List<DailyRow>,
        hourly: List<VitalRow>,
        zone: ZoneId,
        now: Instant,
    ) {
        if (!writer.has(activeCaloriesPermission)) return
        val nowMs = now.toEpochMilli()
        val dailyByDate = daily.associateBy { it.date }
        val pointsByDate = hourly
            .filter { it.value > 0.0 && it.ts < nowMs }
            .groupBy { HealthConnectMapping.dateOf(it.ts, zone) }
        val handledDates = mutableSetOf<String>()

        for ((date, points) in pointsByDate.toSortedMap()) {
            val row = dailyByDate[date]
            val dailyKcal = row?.caloriesKcal
            if (dailyKcal == null || dailyKcal <= 0.0) {
                writeHourlyCalories(writer, points, points.map { it.value }, zone, now, 0L)
                writer.scheduleDelete(
                    ActiveCaloriesBurnedRecord::class,
                    listOf(HealthConnectMapping.recordId("cal-d", date)),
                )
            } else {
                val hourlySum = points.sumOf { it.value }
                val ratio = if (hourlySum > 0.0) dailyKcal / hourlySum else Double.POSITIVE_INFINITY
                if (ratio in 0.25..4.0) {
                    // The daily summary is authoritative; scale hourly values so their sum matches it.
                    writeHourlyCalories(
                        writer,
                        points,
                        HealthConnectMapping.scaleCalories(points.map { it.value }, dailyKcal),
                        zone,
                        now,
                        row.updated,
                    )
                    writer.scheduleDelete(
                        ActiveCaloriesBurnedRecord::class,
                        listOf(HealthConnectMapping.recordId("cal-d", date)),
                    )
                } else {
                    writeDailyCalories(writer, row, zone, now)
                    writer.scheduleDelete(
                        ActiveCaloriesBurnedRecord::class,
                        points.map { HealthConnectMapping.recordId("cal-h", it.ts) },
                    )
                }
            }
            handledDates += date
        }

        for (row in daily) {
            if (row.date in handledDates) continue
            writeDailyCalories(writer, row, zone, now)
        }
    }

    private suspend fun writeHourlyCalories(
        writer: RecordWriter,
        points: List<VitalRow>,
        values: List<Double>,
        zone: ZoneId,
        now: Instant,
        dailyUpdated: Long,
    ) {
        for ((index, point) in points.withIndex()) {
            val kcal = values.getOrElse(index) { 0.0 }
            if (kcal <= 0.0) continue
            val start = Instant.ofEpochMilli(point.ts)
            val end = minOf(start.plusSeconds(3600), now)
            if (end <= start) continue
            writer.add(
                "active_calories",
                ActiveCaloriesBurnedRecord(
                    startTime = start,
                    startZoneOffset = offset(zone, start),
                    endTime = end,
                    endZoneOffset = offset(zone, end),
                    energy = Energy.kilocalories(kcal),
                    metadata = autoMetadata(
                        HealthConnectMapping.recordId("cal-h", point.ts),
                        hourlyVersion(point, dailyUpdated),
                    ),
                ),
            )
        }
    }

    private suspend fun writeDailyCalories(
        writer: RecordWriter,
        row: DailyRow,
        zone: ZoneId,
        now: Instant,
    ) {
        val kcal = row.caloriesKcal ?: return
        if (kcal <= 0.0) return
        val (start, end) = dailyInterval(row.date, zone, now) ?: return
        writer.add(
            "active_calories",
            ActiveCaloriesBurnedRecord(
                startTime = start,
                startZoneOffset = offset(zone, start),
                endTime = end,
                endZoneOffset = offset(zone, end),
                energy = Energy.kilocalories(kcal),
                metadata = autoMetadata(HealthConnectMapping.recordId("cal-d", row.date), row.updated),
            ),
        )
    }

    private fun hourlyVersion(point: VitalRow, dailyUpdated: Long): Long =
        maxOf(point.updated, dailyUpdated) + 2L

    private suspend fun writeDistance(
        writer: RecordWriter,
        daily: List<DailyRow>,
        zone: ZoneId,
        now: Instant,
    ) {
        if (!writer.has(distancePermission)) return
        for (row in daily) {
            val meters = row.distanceM ?: continue
            if (meters <= 0.0 || meters > 1_000_000.0) continue
            val (start, end) = dailyInterval(row.date, zone, now) ?: continue
            writer.add(
                "distance",
                DistanceRecord(
                    startTime = start,
                    startZoneOffset = offset(zone, start),
                    endTime = end,
                    endZoneOffset = offset(zone, end),
                    distance = Length.meters(meters),
                    metadata = autoMetadata(HealthConnectMapping.recordId("distance-d", row.date), row.updated),
                ),
            )
        }
    }

    private suspend fun writeBasalMetabolicRate(
        writer: RecordWriter,
        daily: List<DailyRow>,
        bodies: List<BodyRow>,
        zone: ZoneId,
        now: Instant,
    ) {
        if (!writer.has(basalPermission)) return
        val bodyDates = mutableSetOf<String>()
        for (body in bodies) {
            val kcal = body.bmrKcal ?: continue
            if (kcal !in 300.0..10_000.0) continue
            val time = Instant.ofEpochMilli(body.startMs)
            if (time >= now) continue
            bodyDates += HealthConnectMapping.dateOf(body.startMs, zone)
            writer.add(
                "basal_metabolic_rate",
                BasalMetabolicRateRecord(
                    time = time,
                    zoneOffset = offset(zone, time),
                    basalMetabolicRate = Power.kilocaloriesPerDay(kcal),
                    metadata = activeMetadata(HealthConnectMapping.recordId("bmr-scale", body.startMs), body.updated),
                ),
            )
        }
        for (row in daily) {
            if (row.date in bodyDates) continue
            val kcal = row.basalKcal ?: continue
            if (kcal !in 300.0..10_000.0) continue
            val dayStart = HealthConnectMapping.dateStart(row.date, zone) ?: continue
            val noon = dayStart.plusSeconds(12 * 3600)
            val time = minOf(noon, now.minusMillis(1))
            if (time <= dayStart) continue
            writer.add(
                "basal_metabolic_rate",
                BasalMetabolicRateRecord(
                    time = time,
                    zoneOffset = offset(zone, time),
                    basalMetabolicRate = Power.kilocaloriesPerDay(kcal),
                    metadata = autoMetadata(HealthConnectMapping.recordId("bmr-d", row.date), row.updated),
                ),
            )
        }
    }

    private suspend fun writeHeartRate(
        writer: RecordWriter,
        points: List<VitalRow>,
        zone: ZoneId,
        now: Instant,
        nowMs: Long,
    ) {
        if (!writer.has(heartRatePermission)) return
        val buckets = points
            .filter { it.value in 20.0..250.0 && it.ts < nowMs }
            .groupBy { it.ts / 3_600_000L * 3_600_000L }
        for ((bucket, rawSamples) in buckets.toSortedMap()) {
            val samples = rawSamples.sortedBy { it.ts }
            if (samples.isEmpty()) continue
            val start = Instant.ofEpochMilli(bucket)
            val last = Instant.ofEpochMilli(samples.last().ts)
            var end = minOf(start.plusSeconds(3600), now)
            if (end <= last) end = last.plusMillis(1)
            if (end <= start) continue
            writer.add(
                "heart_rate",
                HeartRateRecord(
                    startTime = start,
                    startZoneOffset = offset(zone, start),
                    endTime = end,
                    endZoneOffset = offset(zone, end),
                    samples = samples.map {
                        HeartRateRecord.Sample(
                            time = Instant.ofEpochMilli(it.ts),
                            beatsPerMinute = it.value.roundToLong(),
                        )
                    },
                    metadata = autoMetadata(
                        HealthConnectMapping.recordId("hr", bucket),
                        samples.maxOf { it.updated },
                    ),
                ),
            )
        }
    }

    private suspend fun writeRestingHeartRate(
        writer: RecordWriter,
        daily: List<DailyRow>,
        points: List<VitalRow>,
        zone: ZoneId,
        now: Instant,
        nowMs: Long,
    ) {
        if (!writer.has(restingHeartRatePermission)) return
        val validPoints = points.filter { it.value in 20.0..250.0 && it.ts < nowMs }
        val dates = validPoints.map { HealthConnectMapping.dateOf(it.ts, zone) }.toSet()
        for (point in validPoints) {
            val time = Instant.ofEpochMilli(point.ts)
            writer.add(
                "resting_heart_rate",
                RestingHeartRateRecord(
                    time = time,
                    zoneOffset = offset(zone, time),
                    beatsPerMinute = point.value.roundToLong(),
                    metadata = autoMetadata(HealthConnectMapping.recordId("rhr", point.ts), point.updated),
                ),
            )
        }
        for (row in daily) {
            if (row.date in dates) continue
            val value = row.hrRest ?: continue
            if (value !in 20.0..250.0) continue
            val time = dailyPointInstant(row, zone, now) ?: continue
            writer.add(
                "resting_heart_rate",
                RestingHeartRateRecord(
                    time = time,
                    zoneOffset = offset(zone, time),
                    beatsPerMinute = value.roundToLong(),
                    metadata = autoMetadata(HealthConnectMapping.recordId("rhr-d", row.date), row.updated),
                ),
            )
        }
    }

    private suspend fun writeHeartRateVariability(
        writer: RecordWriter,
        daily: List<DailyRow>,
        points: List<VitalRow>,
        zone: ZoneId,
        now: Instant,
        nowMs: Long,
    ) {
        if (!writer.has(hrvPermission)) return
        val validPoints = points.filter { it.value in 1.0..300.0 && it.ts < nowMs }
        val dates = validPoints.map { HealthConnectMapping.dateOf(it.ts, zone) }.toSet()
        for (point in validPoints) {
            val time = Instant.ofEpochMilli(point.ts)
            writer.add(
                "heart_rate_variability",
                HeartRateVariabilityRmssdRecord(
                    time = time,
                    zoneOffset = offset(zone, time),
                    heartRateVariabilityMillis = point.value,
                    metadata = autoMetadata(HealthConnectMapping.recordId("hrv", point.ts), point.updated),
                ),
            )
        }
        for (row in daily) {
            if (row.date in dates) continue
            val value = row.hrvAvg ?: continue
            if (value !in 1.0..300.0) continue
            val time = dailyPointInstant(row, zone, now) ?: continue
            writer.add(
                "heart_rate_variability",
                HeartRateVariabilityRmssdRecord(
                    time = time,
                    zoneOffset = offset(zone, time),
                    heartRateVariabilityMillis = value,
                    metadata = autoMetadata(HealthConnectMapping.recordId("hrv-d", row.date), row.updated),
                ),
            )
        }
    }

    private suspend fun writeOxygenSaturation(
        writer: RecordWriter,
        daily: List<DailyRow>,
        points: List<VitalRow>,
        zone: ZoneId,
        now: Instant,
        nowMs: Long,
    ) {
        if (!writer.has(oxygenPermission)) return
        val validPoints = points.filter { it.value in 50.0..100.0 && it.ts < nowMs }
        val dates = validPoints.map { HealthConnectMapping.dateOf(it.ts, zone) }.toSet()
        for (point in validPoints) {
            val time = Instant.ofEpochMilli(point.ts)
            writer.add(
                "oxygen_saturation",
                OxygenSaturationRecord(
                    time = time,
                    zoneOffset = offset(zone, time),
                    percentage = Percentage(point.value),
                    metadata = autoMetadata(HealthConnectMapping.recordId("spo2", point.ts), point.updated),
                ),
            )
        }
        for (row in daily) {
            if (row.date in dates) continue
            val value = row.spo2Avg ?: continue
            if (value !in 50.0..100.0) continue
            val time = dailyPointInstant(row, zone, now) ?: continue
            writer.add(
                "oxygen_saturation",
                OxygenSaturationRecord(
                    time = time,
                    zoneOffset = offset(zone, time),
                    percentage = Percentage(value),
                    metadata = autoMetadata(HealthConnectMapping.recordId("spo2-d", row.date), row.updated),
                ),
            )
        }
    }

    private suspend fun writeBodyTemperature(
        writer: RecordWriter,
        points: List<VitalRow>,
        zone: ZoneId,
        now: Instant,
        nowMs: Long,
    ) {
        if (!writer.has(bodyTemperaturePermission)) return
        for (point in points) {
            if (point.value !in 25.0..45.0 || point.ts >= nowMs) continue
            val time = Instant.ofEpochMilli(point.ts)
            writer.add(
                "body_temperature",
                BodyTemperatureRecord(
                    time = time,
                    zoneOffset = offset(zone, time),
                    temperature = Temperature.celsius(point.value),
                    measurementLocation = BodyTemperatureMeasurementLocation.MEASUREMENT_LOCATION_WRIST,
                    metadata = autoMetadata(HealthConnectMapping.recordId("temp", point.ts), point.updated),
                ),
            )
        }
    }

    private suspend fun writeRespiratoryRate(
        writer: RecordWriter,
        daily: List<DailyRow>,
        zone: ZoneId,
        now: Instant,
    ) {
        if (!writer.has(respiratoryPermission)) return
        for (row in daily) {
            val value = row.sleepAvgBreath ?: continue
            if (value !in 4.0..60.0) continue
            val time = dailyPointInstant(row, zone, now) ?: continue
            writer.add(
                "respiratory_rate",
                RespiratoryRateRecord(
                    time = time,
                    zoneOffset = offset(zone, time),
                    rate = value,
                    metadata = autoMetadata(HealthConnectMapping.recordId("rr-d", row.date), row.updated),
                ),
            )
        }
    }

    private suspend fun writeSleep(
        writer: RecordWriter,
        rows: List<SleepRow>,
        zone: ZoneId,
        now: Instant,
        nowMs: Long,
    ) {
        if (!writer.has(sleepPermission)) return
        for (row in rows) {
            if (row.startMs >= nowMs || row.endMs <= row.startMs) continue
            val start = Instant.ofEpochMilli(row.startMs)
            val end = minOf(Instant.ofEpochMilli(row.endMs), now)
            if (end <= start) continue
            val parsed = HealthConnectMapping.parseSleepStages(row.stagesJson, row.startMs, end.toEpochMilli())
            val spans = parsed.ifEmpty {
                listOf(SleepStageSpan(row.startMs, end.toEpochMilli(), SleepSessionRecord.STAGE_TYPE_SLEEPING))
            }
            val stages = spans.map { span ->
                val stageStart = Instant.ofEpochMilli(span.startMs)
                val stageEnd = Instant.ofEpochMilli(span.endMs)
                SleepSessionRecord.Stage(
                    startTime = stageStart,
                    endTime = stageEnd,
                    stage = span.type,
                )
            }
            writer.add(
                "sleep",
                SleepSessionRecord(
                    startTime = start,
                    startZoneOffset = offset(zone, start),
                    endTime = end,
                    endZoneOffset = offset(zone, end),
                    metadata = autoMetadata(HealthConnectMapping.recordId("sleep", row.startMs), row.updated),
                    title = if (row.sessionType == "nap") "小睡" else "睡眠",
                    stages = stages,
                ),
            )
        }
    }

    /** Returns the dates that already received a workout-level VO2 max record. */
    private suspend fun writeWorkouts(
        writer: RecordWriter,
        rows: List<WorkoutRow>,
        zone: ZoneId,
        now: Instant,
        nowMs: Long,
    ): Set<String> {
        val vo2Dates = mutableSetOf<String>()
        val canExercise = writer.has(exercisePermission)
        val canRoute = writer.has(ROUTE_PERMISSION)
        val canElevation = writer.has(elevationPermission)
        val canVo2 = writer.has(vo2Permission)
        val routed = mutableListOf<WorkoutRow>()
        for (row in rows) {
            if (row.startMs >= nowMs || row.endMs <= row.startMs) continue
            val start = Instant.ofEpochMilli(row.startMs)
            val end = minOf(Instant.ofEpochMilli(row.endMs), now)
            if (end <= start) continue
            val date = HealthConnectMapping.dateOf(row.startMs, zone)
            if (canExercise) {
                writer.add(
                    "exercise",
                    ExerciseSessionRecord(
                        startTime = start,
                        startZoneOffset = offset(zone, start),
                        endTime = end,
                        endZoneOffset = offset(zone, end),
                        metadata = activeMetadata(HealthConnectMapping.recordId("exercise", row.startMs), row.updated),
                        exerciseType = HealthConnectMapping.exerciseTypeForSport(row.sportId),
                        title = row.sportName.ifBlank { "运动" },
                    ),
                )
                if (canRoute && row.hasGps && row.trackGz != null) routed += row
            }
            if (canElevation) {
                val gain = row.elevationGainM
                if (gain != null && gain > 0.0 && gain <= 30_000.0) {
                    writer.add(
                        "elevation",
                        ElevationGainedRecord(
                            startTime = start,
                            startZoneOffset = offset(zone, start),
                            endTime = end,
                            endZoneOffset = offset(zone, end),
                            elevation = Length.meters(gain),
                            metadata = autoMetadata(HealthConnectMapping.recordId("elevation", row.startMs), row.updated),
                        ),
                    )
                }
            }
            if (canVo2) {
                val vo2 = row.dynamicsJson?.let { parseVo2Max(it) }
                if (vo2 != null && vo2 in 5.0..100.0) {
                    vo2Dates += date
                    writer.add(
                        "vo2max",
                        Vo2MaxRecord(
                            time = end,
                            zoneOffset = offset(zone, end),
                            metadata = activeMetadata(HealthConnectMapping.recordId("vo2-workout", row.startMs), row.updated),
                            vo2MillilitersPerMinuteKilogram = vo2,
                            measurementMethod = Vo2MaxRecord.MEASUREMENT_METHOD_OTHER,
                        ),
                    )
                }
            }
        }
        // Attach GPS routes as an upsert of the already written exercise session. If Health
        // Connect rejects a route, the base session (without the route) is kept.
        if (routed.isNotEmpty()) {
            writer.flush()
            for (row in routed) {
                if (row.startMs >= nowMs || row.endMs <= row.startMs) continue
                val start = Instant.ofEpochMilli(row.startMs)
                val end = minOf(Instant.ofEpochMilli(row.endMs), now)
                if (end <= start) continue
                val route = decodeRoute(row.trackGz ?: continue, row.startMs, end.toEpochMilli()) ?: continue
                // Constructing a session with a route validates the route's timestamps. Never let
                // one bad route abort the export; the base session without the route is kept.
                val session = runCatching {
                    ExerciseSessionRecord(
                        startTime = start,
                        startZoneOffset = offset(zone, start),
                        endTime = end,
                        endZoneOffset = offset(zone, end),
                        metadata = activeMetadata(
                            HealthConnectMapping.recordId("exercise", row.startMs),
                            (row.updated + 1L).coerceAtLeast(2L),
                        ),
                        exerciseType = HealthConnectMapping.exerciseTypeForSport(row.sportId),
                        title = row.sportName.ifBlank { "运动" },
                        exerciseRoute = route,
                    )
                }.getOrNull() ?: continue
                writer.addUpdate(session)
            }
        }
        return vo2Dates
    }

    private suspend fun writeVo2Max(
        writer: RecordWriter,
        daily: List<DailyRow>,
        vo2Dates: Set<String>,
        zone: ZoneId,
        now: Instant,
    ) {
        if (!writer.has(vo2Permission)) return
        for (row in daily) {
            if (row.date in vo2Dates) continue
            val value = row.vo2max ?: continue
            if (value !in 5.0..100.0) continue
            val dayStart = HealthConnectMapping.dateStart(row.date, zone) ?: continue
            val time = minOf(dayStart.plusSeconds(12 * 3600), now.minusMillis(1))
            if (time <= dayStart) continue
            writer.add(
                "vo2max",
                Vo2MaxRecord(
                    time = time,
                    zoneOffset = offset(zone, time),
                    metadata = autoMetadata(HealthConnectMapping.recordId("vo2-d", row.date), row.updated),
                    vo2MillilitersPerMinuteKilogram = value,
                    measurementMethod = Vo2MaxRecord.MEASUREMENT_METHOD_OTHER,
                ),
            )
        }
    }

    private suspend fun writeBodyComposition(
        writer: RecordWriter,
        rows: List<BodyRow>,
        zone: ZoneId,
        now: Instant,
        nowMs: Long,
    ) {
        for (row in rows) {
            if (row.startMs >= nowMs) continue
            val time = Instant.ofEpochMilli(row.startMs)
            val offset = offset(zone, time)
            if (writer.has(weightPermission) && row.weightKg in 10.0..400.0) {
                writer.add(
                    "weight",
                    WeightRecord(
                        time = time,
                        zoneOffset = offset,
                        weight = Mass.kilograms(row.weightKg),
                        metadata = scaleMetadata(HealthConnectMapping.recordId("weight", row.startMs), row.updated),
                    ),
                )
            }
            if (writer.has(bodyFatPermission)) {
                val fat = row.bodyFatPct
                if (fat != null && fat in 1.0..75.0) {
                    writer.add(
                        "body_fat",
                        BodyFatRecord(
                            time = time,
                            zoneOffset = offset,
                            percentage = Percentage(fat),
                            metadata = scaleMetadata(HealthConnectMapping.recordId("body-fat", row.startMs), row.updated),
                        ),
                    )
                }
            }
            if (writer.has(waterMassPermission)) {
                val water = row.waterMassKg
                if (water != null && water in 0.5..300.0) {
                    writer.add(
                        "body_water_mass",
                        BodyWaterMassRecord(
                            time = time,
                            zoneOffset = offset,
                            mass = Mass.kilograms(water),
                            metadata = scaleMetadata(HealthConnectMapping.recordId("water", row.startMs), row.updated),
                        ),
                    )
                }
            }
            if (writer.has(leanMassPermission)) {
                val lean = HealthConnectMapping.leanBodyMassKg(row.weightKg, row.bodyFatPct)
                if (lean != null) {
                    writer.add(
                        "lean_body_mass",
                        LeanBodyMassRecord(
                            time = time,
                            zoneOffset = offset,
                            mass = Mass.kilograms(lean),
                            metadata = scaleMetadata(HealthConnectMapping.recordId("lean", row.startMs), row.updated),
                        ),
                    )
                }
            }
            if (writer.has(boneMassPermission)) {
                val bone = row.boneSaltKg
                if (bone != null && bone in 0.1..20.0) {
                    writer.add(
                        "bone_mass",
                        BoneMassRecord(
                            time = time,
                            zoneOffset = offset,
                            mass = Mass.kilograms(bone),
                            metadata = scaleMetadata(HealthConnectMapping.recordId("bone", row.startMs), row.updated),
                        ),
                    )
                }
            }
            if (writer.has(heightPermission)) {
                val height = row.heightCm
                if (height != null && height in 50.0..260.0) {
                    writer.add(
                        "height",
                        HeightRecord(
                            time = time,
                            zoneOffset = offset,
                            height = Length.meters(height / 100.0),
                            metadata = scaleMetadata(HealthConnectMapping.recordId("height", row.startMs), row.updated),
                        ),
                    )
                }
            }
        }
    }

    private fun dailyInterval(date: String, zone: ZoneId, now: Instant): Pair<Instant, Instant>? {
        val start = HealthConnectMapping.dateStart(date, zone) ?: return null
        val end = HealthConnectMapping.dateEnd(date, zone) ?: return null
        val clamped = minOf(end, now)
        if (clamped <= start) return null
        return start to clamped
    }

    private fun dailyPointInstant(row: DailyRow, zone: ZoneId, now: Instant): Instant? {
        val dayStart = HealthConnectMapping.dateStart(row.date, zone) ?: return null
        val wake = HealthConnectMapping.parseIsoInstant(row.sleepWakeIso)
            ?.takeIf { HealthConnectMapping.dateOf(it.toEpochMilli(), zone) == row.date }
        val candidate = wake ?: dayStart.plusSeconds(8 * 3600)
        return candidate.takeIf { it < now }
    }

    private fun offset(zone: ZoneId, instant: Instant) = zone.rules.getOffset(instant)

    private fun autoMetadata(id: String, version: Long) =
        Metadata.autoRecorded(device = watchDevice, clientRecordId = id, clientRecordVersion = version.coerceAtLeast(1L))

    private fun activeMetadata(id: String, version: Long) =
        Metadata.activelyRecorded(device = watchDevice, clientRecordId = id, clientRecordVersion = version.coerceAtLeast(1L))

    private fun scaleMetadata(id: String, version: Long) =
        Metadata.activelyRecorded(device = scaleDevice, clientRecordId = id, clientRecordVersion = version.coerceAtLeast(1L))

    private fun parseVo2Max(json: String): Double? {
        val value = runCatching { JSONObject(json).optDouble("vo2max", Double.NaN) }.getOrDefault(Double.NaN)
        return value.takeIf { it.isFinite() }
    }

    private fun decodeRoute(blob: ByteArray, startMs: Long, endMs: Long): ExerciseRoute? {
        val json = runCatching {
            GZIPInputStream(ByteArrayInputStream(blob)).use { stream ->
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val read = stream.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > 32L * 1024 * 1024) throw IllegalStateException("route too large")
                    output.write(buffer, 0, read)
                }
                output.toString(Charsets.UTF_8.name())
            }
        }.getOrNull() ?: return null
        val array = runCatching { JSONArray(json) }.getOrNull() ?: return null
        val points = ArrayList<RoutePoint>(minOf(array.length(), MAX_ROUTE_POINTS))
        for (index in 0 until array.length()) {
            val item = array.optJSONArray(index) ?: continue
            if (item.length() < 3) continue
            val timeMs = item.optLong(0, 0L)
            val latitude = item.optDouble(1, Double.NaN)
            val longitude = item.optDouble(2, Double.NaN)
            // The parent session's end is exclusive; a point at exactly endMs would make
            // ExerciseSessionRecord's constructor reject the whole route.
            if (!HealthConnectMapping.routePointInSession(timeMs, startMs, endMs)) continue
            if (!latitude.isFinite() || latitude !in -90.0..90.0) continue
            if (!longitude.isFinite() || longitude !in -180.0..180.0) continue
            val altitude = if (item.length() > 3 && !item.isNull(3)) {
                item.optDouble(3, Double.NaN).takeIf { it.isFinite() && it in -500.0..10_000.0 }
            } else {
                null
            }
            points += RoutePoint(timeMs, latitude, longitude, altitude)
        }
        if (points.isEmpty()) return null
        points.sortBy { it.timeMs }
        val sampled = HealthConnectMapping.downsampleRoute(points, MAX_ROUTE_POINTS)
        val locations = sampled.mapNotNull { point ->
            runCatching {
                ExerciseRoute.Location(
                    time = Instant.ofEpochMilli(point.timeMs),
                    latitude = point.latitude,
                    longitude = point.longitude,
                    altitude = point.altitudeM?.let { Length.meters(it) },
                )
            }.getOrNull()
        }
        if (locations.isEmpty()) return null
        return runCatching { ExerciseRoute(locations) }.getOrNull()
    }

    // A route is not a Record; it is carried by an ExerciseSessionRecord upsert.
    private class RecordWriter(
        private val client: HealthConnectClient,
        private val granted: Set<String>,
        private val counts: MutableMap<String, Int>,
        private val failures: MutableList<String>,
    ) {
        private val buffer = mutableListOf<Pair<String, Record>>()
        private val pending = mutableMapOf<String, Int>()
        private val deletions = mutableMapOf<KClass<out Record>, MutableSet<String>>()

        var skipped = 0
            private set

        val total: Int get() = counts.values.sum()

        fun has(permission: String): Boolean = permission in granted

        suspend fun add(label: String, record: Record) {
            buffer += label to record
            pending.merge(label, 1, Int::plus)
            if (buffer.size >= BATCH_SIZE) flush()
        }

        /** Upserts an existing record (same clientRecordId) without counting it as a new one. */
        suspend fun addUpdate(record: Record) {
            buffer += "" to record
            if (buffer.size >= BATCH_SIZE) flush()
        }

        /** Deletes stale records after the current buffer has been written. */
        fun scheduleDelete(recordType: KClass<out Record>, ids: Collection<String>) {
            if (ids.isEmpty()) return
            deletions.getOrPut(recordType) { mutableSetOf() }.addAll(ids)
        }

        suspend fun flush() {
            if (buffer.isNotEmpty()) {
                val batch = buffer.toList()
                val batchPending = pending.toMap()
                buffer.clear()
                pending.clear()
                try {
                    client.insertRecords(batch.map { it.second })
                    batchPending.forEach { (label, count) ->
                        if (label.isNotEmpty()) counts.merge(label, count, Int::plus)
                    }
                } catch (error: SecurityException) {
                    throw error
                } catch (_: Exception) {
                    for ((label, record) in batch) {
                        try {
                            client.insertRecords(listOf(record))
                            if (label.isNotEmpty()) counts.merge(label, 1, Int::plus)
                        } catch (inner: SecurityException) {
                            throw inner
                        } catch (inner: Exception) {
                            skipped++
                            if (failures.size < 5) {
                                failures += "${record::class.simpleName}: ${inner.message ?: inner.javaClass.simpleName}"
                            }
                        }
                    }
                }
            }
            applyDeletions()
        }

        private suspend fun applyDeletions() {
            if (deletions.isEmpty()) return
            val pendingDeletes = deletions.mapValues { it.value.toList() }
            deletions.clear()
            // Health Connect rejects the whole batch if one ID does not exist, so delete one by one.
            for ((recordType, ids) in pendingDeletes) {
                for (id in ids) {
                    runCatching {
                        client.deleteRecords(recordType, emptyList(), listOf(id))
                    }
                }
            }
        }
    }

    private data class ExportResult(
        val counts: Map<String, Int>,
        val skipped: Int,
        val failures: List<String>,
        val message: String?,
    ) {
        val total: Int get() = counts.values.sum()

        fun toJson(atMs: Long): JSONObject = JSONObject()
            .put("at_ms", atMs)
            .put("total", total)
            .put("skipped", skipped)
            .put("counts", JSONObject(counts))
    }

    private data class DailyRow(
        val date: String,
        val steps: Long?,
        val caloriesKcal: Double?,
        val distanceM: Double?,
        val basalKcal: Double?,
        val hrRest: Double?,
        val hrvAvg: Double?,
        val spo2Avg: Double?,
        val sleepAvgBreath: Double?,
        val sleepWakeIso: String?,
        val vo2max: Double?,
        val updated: Long,
    )

    private data class VitalRow(
        val metric: String,
        val ts: Long,
        val value: Double,
        val updated: Long,
    )

    private data class SleepRow(
        val startMs: Long,
        val endMs: Long,
        val sessionType: String,
        val stagesJson: String?,
        val updated: Long,
    )

    private data class WorkoutRow(
        val startMs: Long,
        val endMs: Long,
        val sportId: Int,
        val sportName: String,
        val elevationGainM: Double?,
        val dynamicsJson: String?,
        val trackGz: ByteArray?,
        val hasGps: Boolean,
        val updated: Long,
    )

    private data class BodyRow(
        val startMs: Long,
        val weightKg: Double,
        val bodyFatPct: Double?,
        val waterMassKg: Double?,
        val boneSaltKg: Double?,
        val heightCm: Double?,
        val bmrKcal: Double?,
        val updated: Long,
    )

    private fun readDaily(db: SQLiteDatabase, startDate: String, endDate: String): List<DailyRow> = runCatching {
        db.rawQuery(
            "SELECT * FROM daily_summary WHERE date >= ? AND date <= ? ORDER BY date",
            arrayOf(startDate, endDate),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val date = cursor.stringOrNull("date") ?: continue
                    add(
                        DailyRow(
                            date = date,
                            steps = cursor.longOrNull("steps"),
                            caloriesKcal = cursor.doubleOrNull("calories_kcal"),
                            distanceM = cursor.doubleOrNull("distance_m"),
                            basalKcal = cursor.doubleOrNull("basal_metabolism_kcal"),
                            hrRest = cursor.doubleOrNull("hr_rest"),
                            hrvAvg = cursor.doubleOrNull("hrv_avg"),
                            spo2Avg = cursor.doubleOrNull("spo2_avg"),
                            sleepAvgBreath = cursor.doubleOrNull("sleep_avg_breath_rate"),
                            sleepWakeIso = cursor.stringOrNull("sleep_wakeup_iso"),
                            vo2max = cursor.doubleOrNull("vo2max"),
                            updated = cursor.longOrNull("updated_at_ms") ?: 0L,
                        ),
                    )
                }
            }
        }
    }.getOrDefault(emptyList())

    private fun readVitals(db: SQLiteDatabase, startMs: Long, endMs: Long): List<VitalRow> = runCatching {
        db.rawQuery(
            """
            SELECT metric, ts_ms, value, updated_at_ms FROM vitals_points
            WHERE metric IN ('heart_rate','resting_hr','hrv_rmssd','spo2','body_temperature',
                             'steps_hourly','calories_hourly')
              AND ts_ms >= ? AND ts_ms < ?
            ORDER BY ts_ms
            """.trimIndent(),
            arrayOf(startMs.toString(), endMs.toString()),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        VitalRow(
                            metric = cursor.getString(0),
                            ts = cursor.getLong(1),
                            value = cursor.getDouble(2),
                            updated = if (cursor.isNull(3)) 0L else cursor.getLong(3),
                        ),
                    )
                }
            }
        }
    }.getOrDefault(emptyList())

    private fun readSleeps(db: SQLiteDatabase, startMs: Long, endMs: Long): List<SleepRow> = runCatching {
        db.rawQuery(
            "SELECT start_ms, end_ms, session_type, stages_json, updated_at_ms FROM sleep_sessions " +
                "WHERE start_ms >= ? AND start_ms < ? ORDER BY start_ms",
            arrayOf(startMs.toString(), endMs.toString()),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        SleepRow(
                            startMs = cursor.getLong(0),
                            endMs = cursor.getLong(1),
                            sessionType = if (cursor.isNull(2)) "night" else cursor.getString(2),
                            stagesJson = if (cursor.isNull(3)) null else cursor.getString(3),
                            updated = if (cursor.isNull(4)) 0L else cursor.getLong(4),
                        ),
                    )
                }
            }
        }
    }.getOrDefault(emptyList())

    private fun readWorkouts(db: SQLiteDatabase, startMs: Long, endMs: Long): List<WorkoutRow> = runCatching {
        db.rawQuery(
            "SELECT start_ms, end_ms, sport_type_id, sport_name, elevation_gain_m, " +
                "running_dynamics_json, track_points_gz, has_gps, updated_at_ms FROM workouts " +
                "WHERE start_ms >= ? AND start_ms < ? ORDER BY start_ms",
            arrayOf(startMs.toString(), endMs.toString()),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        WorkoutRow(
                            startMs = cursor.getLong(0),
                            endMs = cursor.getLong(1),
                            sportId = if (cursor.isNull(2)) 0 else cursor.getInt(2),
                            sportName = if (cursor.isNull(3)) "" else cursor.getString(3),
                            elevationGainM = if (cursor.isNull(4)) null else cursor.getDouble(4),
                            dynamicsJson = if (cursor.isNull(5)) null else cursor.getString(5),
                            trackGz = if (cursor.isNull(6)) null else cursor.getBlob(6),
                            hasGps = !cursor.isNull(7) && cursor.getInt(7) != 0,
                            updated = if (cursor.isNull(8)) 0L else cursor.getLong(8),
                        ),
                    )
                }
            }
        }
    }.getOrDefault(emptyList())

    private fun readBodies(db: SQLiteDatabase, startMs: Long, endMs: Long): List<BodyRow> = runCatching {
        db.rawQuery(
            "SELECT start_ms, weight_kg, body_fat_pct, water_mass_kg, bone_salt_kg, height_cm, " +
                "bmr_kcal, updated_at_ms FROM body_composition " +
                "WHERE start_ms >= ? AND start_ms < ? ORDER BY start_ms",
            arrayOf(startMs.toString(), endMs.toString()),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val weight = if (cursor.isNull(1)) Double.NaN else cursor.getDouble(1)
                    if (!weight.isFinite()) continue
                    add(
                        BodyRow(
                            startMs = cursor.getLong(0),
                            weightKg = weight,
                            bodyFatPct = if (cursor.isNull(2)) null else cursor.getDouble(2),
                            waterMassKg = if (cursor.isNull(3)) null else cursor.getDouble(3),
                            boneSaltKg = if (cursor.isNull(4)) null else cursor.getDouble(4),
                            heightCm = if (cursor.isNull(5)) null else cursor.getDouble(5),
                            bmrKcal = if (cursor.isNull(6)) null else cursor.getDouble(6),
                            updated = if (cursor.isNull(7)) 0L else cursor.getLong(7),
                        ),
                    )
                }
            }
        }
    }.getOrDefault(emptyList())
}

private fun Cursor.longOrNull(name: String): Long? {
    val index = getColumnIndex(name)
    return if (index >= 0 && !isNull(index)) getLong(index) else null
}

private fun Cursor.doubleOrNull(name: String): Double? {
    val index = getColumnIndex(name)
    return if (index >= 0 && !isNull(index)) getDouble(index) else null
}

private fun Cursor.stringOrNull(name: String): String? {
    val index = getColumnIndex(name)
    return if (index >= 0 && !isNull(index)) getString(index) else null
}
