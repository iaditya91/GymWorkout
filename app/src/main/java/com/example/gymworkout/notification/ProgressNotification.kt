package com.example.gymworkout.notification

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.room.InvalidationTracker
import com.example.gymworkout.MainActivity
import com.example.gymworkout.R
import com.example.gymworkout.data.DailyFocusPreference
import com.example.gymworkout.data.ProgressNotificationPreference
import com.example.gymworkout.data.WorkoutDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Persistent "daily progress" card, posted as a plain ongoing notification.
 *
 * This deliberately does NOT use a foreground service. Android 15 caps `dataSync` foreground
 * services at ~6h per 24h and crashes the app when the cap is hit. A posted notification is owned
 * by the system and stays visible even after our process dies, so no service is needed:
 *  - In-process DB / daily-focus observers re-render instantly while the app is in use (the only
 *    time the underlying data changes).
 *  - An alarm at local midnight re-renders for the new day.
 *  - An inexact ~15-min alarm re-posts as a safety net.
 *  - Swipe-to-dismiss (Android 14+), boot and app updates re-post via [ProgressNotificationRestartReceiver].
 */
object ProgressNotification {

    const val CHANNEL_ID = "progress_notification"
    const val NOTIFICATION_ID = 9903
    const val ACTION_RESTART = "com.example.gymworkout.PROGRESS_NOTIF_RESTART"
    const val ACTION_MIDNIGHT = "com.example.gymworkout.PROGRESS_NOTIF_MIDNIGHT"
    const val ACTION_PERIODIC = "com.example.gymworkout.PROGRESS_NOTIF_PERIODIC"

    private const val TAG = "ProgressNotification"
    private const val REQ_DELETE = 1
    private const val REQ_MIDNIGHT = 2
    private const val REQ_PERIODIC = 3
    private const val PERIODIC_INTERVAL_MS = AlarmManager.INTERVAL_FIFTEEN_MINUTES
    // Short coalesce window so multi-row DB writes (e.g. logFood inserts 4 rows) map to one re-render.
    private const val DB_CHANGE_DEBOUNCE_MS = 250L

    // Metric ring colors — matched to progress_*.xml drawable fills.
    private val METRIC_COLOR_WORKOUT = Color.parseColor("#6C9FFF")  // blue
    private val METRIC_COLOR_PROTEIN = Color.parseColor("#66DE93")  // green
    private val METRIC_COLOR_CALORIES = Color.parseColor("#FFB74D") // amber
    private val METRIC_COLOR_SLEEP = Color.parseColor("#AB47BC")    // purple
    private val METRIC_COLOR_WATER = Color.parseColor("#56D6C2")    // teal

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // Serializes renders so a slow, older snapshot can never overwrite a newer one.
    private val postMutex = Mutex()

    private var dbObserver: InvalidationTracker.Observer? = null
    private var pendingDbUpdate: Job? = null
    private var focusObserverJob: Job? = null

    /** Shows the card (if enabled), wires up live observers and schedules the refresh alarms. */
    fun start(context: Context) {
        val app = context.applicationContext
        if (!ProgressNotificationPreference.getEnabled(app)) return
        registerObservers(app)
        scheduleAlarms(app)
        refresh(app)
    }

    /** Removes the card and tears down observers and alarms. */
    fun stop(context: Context) {
        val app = context.applicationContext
        unregisterObservers(app)
        cancelAlarms(app)
        app.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
    }

    /** Re-renders the card now (e.g., after a workout check-off). No-op when the feature is off. */
    fun refresh(context: Context): Job? {
        val app = context.applicationContext
        if (!ProgressNotificationPreference.getEnabled(app)) return null
        return scope.launch { post(app) }
    }

    /**
     * Entry point for [ProgressNotificationRestartReceiver]: re-arms observers/alarms and re-posts.
     * Suspends until the notification has been posted so the receiver can finish its goAsync().
     */
    internal suspend fun handleBroadcast(context: Context, action: String?) {
        val app = context.applicationContext
        if (!ProgressNotificationPreference.getEnabled(app)) {
            cancelAlarms(app)
            return
        }
        registerObservers(app)
        if (action == ACTION_MIDNIGHT) scheduleMidnightAlarm(app) else scheduleAlarms(app)
        post(app)
    }

    private suspend fun post(context: Context) {
        postMutex.withLock {
            // The user may have turned the feature off while this render was queued.
            if (!ProgressNotificationPreference.getEnabled(context)) return
            try {
                NotificationHelper.createProgressNotificationChannel(context)
                val notification = buildNotification(context, loadTodaySnapshot(context))
                context.getSystemService(NotificationManager::class.java)
                    ?.notify(NOTIFICATION_ID, notification)
            } catch (e: Exception) {
                // Never crash the app over the status card (e.g., notification permission revoked).
                Log.w(TAG, "Could not post progress notification", e)
            }
        }
    }

    // ---- Observers -----------------------------------------------------------------------------

    @Synchronized
    private fun registerObservers(context: Context) {
        if (dbObserver == null) {
            val observer = object : InvalidationTracker.Observer(
                arrayOf("exercises", "nutrition_entries", "nutrition_targets", "food_log")
            ) {
                override fun onInvalidated(tables: Set<String>) {
                    pendingDbUpdate?.cancel()
                    pendingDbUpdate = scope.launch {
                        delay(DB_CHANGE_DEBOUNCE_MS)
                        post(context)
                    }
                }
            }
            WorkoutDatabase.getDatabase(context).invalidationTracker.addObserver(observer)
            dbObserver = observer
        }
        if (focusObserverJob == null) {
            focusObserverJob = scope.launch {
                // StateFlow emits current value on subscribe — skip it; start() already renders.
                var first = true
                DailyFocusPreference.focus.collect {
                    if (first) { first = false; return@collect }
                    post(context)
                }
            }
        }
    }

    @Synchronized
    private fun unregisterObservers(context: Context) {
        dbObserver?.let {
            WorkoutDatabase.getDatabase(context).invalidationTracker.removeObserver(it)
        }
        dbObserver = null
        pendingDbUpdate?.cancel()
        pendingDbUpdate = null
        focusObserverJob?.cancel()
        focusObserverJob = null
    }

    // ---- Alarms --------------------------------------------------------------------------------

    private fun broadcastIntent(context: Context, action: String, requestCode: Int): PendingIntent {
        val intent = Intent(context, ProgressNotificationRestartReceiver::class.java).apply {
            this.action = action
            setPackage(context.packageName)
        }
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun scheduleAlarms(context: Context) {
        scheduleMidnightAlarm(context)
        schedulePeriodicAlarm(context)
    }

    private fun scheduleMidnightAlarm(context: Context) {
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
        val zone = ZoneId.systemDefault()
        // A few seconds past midnight so LocalDate.now() is definitely the new day.
        val triggerAt = LocalDate.now(zone).plusDays(1).atStartOfDay(zone)
            .toInstant().toEpochMilli() + 5_000L
        val pi = broadcastIntent(context, ACTION_MIDNIGHT, REQ_MIDNIGHT)
        try {
            val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                    alarmManager.canScheduleExactAlarms()
            when {
                canExact && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ->
                    alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ->
                    alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                else -> alarmManager.set(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "Exact alarm not permitted; falling back to inexact", e)
            alarmManager.set(AlarmManager.RTC_WAKEUP, triggerAt, pi)
        }
    }

    private fun schedulePeriodicAlarm(context: Context) {
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
        // Non-wakeup: only fires while the device is awake, so it costs essentially no battery.
        alarmManager.setInexactRepeating(
            AlarmManager.ELAPSED_REALTIME,
            SystemClock.elapsedRealtime() + PERIODIC_INTERVAL_MS,
            PERIODIC_INTERVAL_MS,
            broadcastIntent(context, ACTION_PERIODIC, REQ_PERIODIC)
        )
    }

    private fun cancelAlarms(context: Context) {
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
        alarmManager.cancel(broadcastIntent(context, ACTION_MIDNIGHT, REQ_MIDNIGHT))
        alarmManager.cancel(broadcastIntent(context, ACTION_PERIODIC, REQ_PERIODIC))
    }

    // ---- Battery optimization ------------------------------------------------------------------

    /** How freely the OS lets this app run in the background (drives the settings prompt). */
    enum class BackgroundStatus {
        /** Unrestricted: alarms fire on time. */
        OK,
        /** "Optimized" (default): alarms may be deferred while idle. Fixable via the direct prompt. */
        OPTIMIZED,
        /**
         * "Allow background usage" is OFF (Restricted). Alarms are largely blocked, so the card stops
         * refreshing. The whitelist prompt cannot undo this — only the app's settings page can.
         */
        RESTRICTED
    }

    fun backgroundStatus(context: Context): BackgroundStatus {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val am = context.getSystemService(ActivityManager::class.java)
            if (am?.isBackgroundRestricted == true) return BackgroundStatus.RESTRICTED
        }
        return if (isIgnoringBatteryOptimizations(context)) BackgroundStatus.OK
        else BackgroundStatus.OPTIMIZED
    }

    /** Takes the user to the screen that fixes [status]. */
    fun openBackgroundSettings(context: Context, status: BackgroundStatus) {
        when (status) {
            BackgroundStatus.OK -> Unit
            BackgroundStatus.OPTIMIZED -> requestIgnoreBatteryOptimizations(context)
            BackgroundStatus.RESTRICTED -> openAppDetailsSettings(context)
        }
    }

    /** App info screen → "App battery usage" → "Allow background usage" / "Unrestricted". */
    private fun openAppDetailsSettings(context: Context) {
        try {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                    .setData(Uri.parse("package:${context.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            Log.w(TAG, "Could not open app details settings", e)
        }
    }

    /**
     * True if the app is already exempt from battery optimizations (or running on pre-M where
     * the concept does not apply). When false, some OEMs delay our alarms, so the midnight
     * rollover of the card may happen late.
     */
    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    /**
     * Opens the system dialog to request that this app be exempted from battery optimizations.
     * Uses the direct-prompt intent (allowed by the REQUEST_IGNORE_BATTERY_OPTIMIZATIONS
     * permission); falls back to the general settings list if the direct prompt is unavailable.
     */
    @SuppressLint("BatteryLife")
    fun requestIgnoreBatteryOptimizations(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val pkg = context.packageName
        val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:$pkg")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(direct)
        } catch (e: Exception) {
            try {
                context.startActivity(
                    Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (e2: Exception) {
                Log.w(TAG, "Could not open battery optimization settings", e2)
            }
        }
    }

    // ---- Data ----------------------------------------------------------------------------------

    private suspend fun loadTodaySnapshot(context: Context): ProgressSnapshot {
        val db = WorkoutDatabase.getDatabase(context)
        val exerciseDao = db.exerciseDao()
        val nutritionDao = db.nutritionDao()

        val today = LocalDate.now()
        val todayStr = today.format(DateTimeFormatter.ofPattern("yyyy-MM-dd"))
        // Exercise uses 0=Mon ... 6=Sun
        val dayIndex = today.dayOfWeek.value - 1

        val totalExercises = exerciseDao.getExerciseCountForDaySync(dayIndex)
        val completedExercises = exerciseDao.getCompletedCountForDaySync(dayIndex)

        val proteinActual = nutritionDao.getTotalForDateAndCategorySync(todayStr, "PROTEIN")
        val caloriesActual = nutritionDao.getTotalForDateAndCategorySync(todayStr, "CALORIES")
        val sleepActual = nutritionDao.getTotalForDateAndCategorySync(todayStr, "SLEEP")
        val waterActual = nutritionDao.getTotalForDateAndCategorySync(todayStr, "WATER")

        val proteinTarget = nutritionDao.getTargetSync("PROTEIN")?.targetValue ?: 0f
        val caloriesTarget = nutritionDao.getTargetSync("CALORIES")?.targetValue ?: 0f
        val sleepTarget = nutritionDao.getTargetSync("SLEEP")?.targetValue ?: 0f
        val waterTarget = nutritionDao.getTargetSync("WATER")?.targetValue ?: 0f

        val focus = DailyFocusPreference.get(context)
        val (focusLabel, focusText) = when (focus.mode) {
            DailyFocusPreference.MODE_GOAL -> {
                val text = focus.goalText.trim()
                if (text.isNotEmpty()) "Goal for today" to text else null to null
            }
            DailyFocusPreference.MODE_HABIT -> {
                val habit = if (focus.habitCategory.isNotEmpty()) {
                    nutritionDao.getTargetSync(focus.habitCategory)
                } else null
                if (habit != null) "Habit for today" to habit.label else null to null
            }
            else -> null to null
        }

        val workoutScore = if (totalExercises > 0) {
            min(completedExercises.toFloat() / totalExercises, 1f)
        } else 0f
        val proteinScore = if (proteinTarget > 0f) min(proteinActual / proteinTarget, 1f) else 0f
        val caloriesScore = if (caloriesTarget > 0f) min(caloriesActual / caloriesTarget, 1f) else 0f
        val sleepScore = if (sleepTarget > 0f) min(sleepActual / sleepTarget, 1f) else 0f
        val hydrationScore = if (waterTarget > 0f) min(waterActual / waterTarget, 1f) else 0f

        // DMGS = weighted sum (matches StatsViewModel.computeDailyScore)
        val dmgs = (proteinScore * 0.35f) +
                (caloriesScore * 0.20f) +
                (workoutScore * 0.20f) +
                (sleepScore * 0.15f) +
                (hydrationScore * 0.10f)

        return ProgressSnapshot(
            totalExercises = totalExercises,
            completedExercises = completedExercises,
            proteinActual = proteinActual,
            proteinTarget = proteinTarget,
            caloriesActual = caloriesActual,
            caloriesTarget = caloriesTarget,
            sleepActual = sleepActual,
            sleepTarget = sleepTarget,
            waterActual = waterActual,
            waterTarget = waterTarget,
            dmgs = dmgs,
            focusLabel = focusLabel,
            focusText = focusText
        )
    }

    // ---- Rendering -----------------------------------------------------------------------------

    private fun buildNotification(context: Context, s: ProgressSnapshot): Notification {
        val packageName = context.packageName
        val openIntent = PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(MainActivity.EXTRA_DESTINATION, "nutrition")
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val overallPct = (s.dmgs * 100).roundToInt()
        val headline = motivationalHeadline(overallPct)
        val accentColor = accentForProgress(overallPct)

        val isDark = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
        val primaryTextColor = if (isDark) 0xFFECECEC.toInt() else 0xFF1C1B1F.toInt()
        val secondaryTextColor = if (isDark) 0xFFB0B0B0.toInt() else 0xFF5A5A5A.toInt()

        val workoutPct = if (s.totalExercises > 0) {
            ((s.completedExercises.toFloat() / s.totalExercises) * 100f).roundToInt().coerceIn(0, 100)
        } else 0
        val proteinPct = pctOf(s.proteinActual, s.proteinTarget)
        val caloriesPct = pctOf(s.caloriesActual, s.caloriesTarget)
        val sleepPct = pctOf(s.sleepActual, s.sleepTarget)
        val waterPct = pctOf(s.waterActual, s.waterTarget)

        // Fallback summary text (shown by system UIs that ignore custom views)
        val summary = "W ${s.completedExercises}/${s.totalExercises} · " +
                "P ${formatNum(s.proteinActual)}g · " +
                "S ${formatNum(s.sleepActual)}h · " +
                "H ${formatNum(s.waterActual)}L"

        // Collapsed view: headline + percent on top, row of lettered progress rings below
        val collapsed = RemoteViews(packageName, R.layout.notification_progress_collapsed).apply {
            setTextViewText(R.id.notif_collapsed_headline, headline)
            setTextColor(R.id.notif_collapsed_headline, primaryTextColor)
            setTextViewText(R.id.notif_collapsed_subline, summary)
            setTextColor(R.id.notif_collapsed_subline, secondaryTextColor)
            setTextViewText(R.id.notif_collapsed_percent, "$overallPct%")
            setTextColor(R.id.notif_collapsed_percent, accentColor)

            setImageViewBitmap(
                R.id.notif_ring_workout,
                renderMetricRing(context, "G", workoutPct, METRIC_COLOR_WORKOUT, isDark, primaryTextColor)
            )
            setImageViewBitmap(
                R.id.notif_ring_protein,
                renderMetricRing(context, "P", proteinPct, METRIC_COLOR_PROTEIN, isDark, primaryTextColor)
            )
            setImageViewBitmap(
                R.id.notif_ring_calories,
                renderMetricRing(context, "C", caloriesPct, METRIC_COLOR_CALORIES, isDark, primaryTextColor)
            )
            setImageViewBitmap(
                R.id.notif_ring_sleep,
                renderMetricRing(context, "S", sleepPct, METRIC_COLOR_SLEEP, isDark, primaryTextColor)
            )
            setImageViewBitmap(
                R.id.notif_ring_water,
                renderMetricRing(context, "W", waterPct, METRIC_COLOR_WATER, isDark, primaryTextColor)
            )
        }

        // Expanded view: headline, big percent, overall bar, optional focus chip, 5 metric rows
        val expanded = RemoteViews(packageName, R.layout.notification_progress_expanded).apply {
            setTextViewText(R.id.notif_headline, headline)
            setTextColor(R.id.notif_headline, primaryTextColor)
            setTextViewText(R.id.notif_subline, subline(s, overallPct))
            setTextColor(R.id.notif_subline, secondaryTextColor)
            setTextViewText(R.id.notif_percent, "$overallPct%")
            setTextColor(R.id.notif_percent, accentColor)
            setProgressBar(R.id.notif_overall_bar, 100, overallPct, false)

            if (s.focusLabel != null && s.focusText != null) {
                val icon = if (s.focusLabel.startsWith("Goal", ignoreCase = true)) "🎯" else "⚡"
                setTextViewText(R.id.notif_focus, "$icon  ${s.focusLabel} · ${s.focusText}")
                setTextColor(R.id.notif_focus, primaryTextColor)
                setViewVisibility(R.id.notif_focus, View.VISIBLE)
            } else {
                setViewVisibility(R.id.notif_focus, View.GONE)
            }

            // Workout
            setProgressBar(R.id.notif_bar_workout, 100, workoutPct, false)
            setTextColor(R.id.notif_lbl_workout, primaryTextColor)
            setTextViewText(
                R.id.notif_val_workout,
                if (s.totalExercises > 0) "${s.completedExercises}/${s.totalExercises}" else "—"
            )
            setTextColor(R.id.notif_val_workout, secondaryTextColor)

            // Protein
            setProgressBar(R.id.notif_bar_protein, 100, proteinPct, false)
            setTextColor(R.id.notif_lbl_protein, primaryTextColor)
            setTextViewText(R.id.notif_val_protein, metricValue(s.proteinActual, s.proteinTarget, "g"))
            setTextColor(R.id.notif_val_protein, secondaryTextColor)

            // Calories
            setProgressBar(R.id.notif_bar_calories, 100, caloriesPct, false)
            setTextColor(R.id.notif_lbl_calories, primaryTextColor)
            setTextViewText(
                R.id.notif_val_calories,
                metricValue(s.caloriesActual, s.caloriesTarget, " kcal")
            )
            setTextColor(R.id.notif_val_calories, secondaryTextColor)

            // Sleep
            setProgressBar(R.id.notif_bar_sleep, 100, sleepPct, false)
            setTextColor(R.id.notif_lbl_sleep, primaryTextColor)
            setTextViewText(R.id.notif_val_sleep, metricValue(s.sleepActual, s.sleepTarget, "h"))
            setTextColor(R.id.notif_val_sleep, secondaryTextColor)

            // Water
            setProgressBar(R.id.notif_bar_water, 100, waterPct, false)
            setTextColor(R.id.notif_lbl_water, primaryTextColor)
            setTextViewText(R.id.notif_val_water, metricValue(s.waterActual, s.waterTarget, "L"))
            setTextColor(R.id.notif_val_water, secondaryTextColor)
        }

        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("$headline — $overallPct%")
            .setContentText(summary)
            .setCustomContentView(collapsed)
            .setCustomBigContentView(expanded)
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setColor(accentColor)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setContentIntent(openIntent)
            // Android 14+ lets users swipe away ongoing notifications; re-post when that happens.
            .setDeleteIntent(broadcastIntent(context, ACTION_RESTART, REQ_DELETE))
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .build()
    }

    private fun motivationalHeadline(pct: Int): String = when {
        pct >= 100 -> "Day complete 🏆"
        pct >= 80 -> "Almost there 🎯"
        pct >= 50 -> "Strong day 🚀"
        pct >= 20 -> "Momentum building 🔥"
        else -> "Let's start 💪"
    }

    private fun subline(s: ProgressSnapshot, pct: Int): String {
        // Psychology: highlight the nearest gap to completion (goal-gradient effect)
        if (pct >= 100) return "Every target hit today"
        val candidates = listOfNotNull(
            gapText("workout", s.completedExercises.toFloat(), s.totalExercises.toFloat()),
            gapText("protein", s.proteinActual, s.proteinTarget),
            gapText("sleep", s.sleepActual, s.sleepTarget),
            gapText("water", s.waterActual, s.waterTarget),
            gapText("calories", s.caloriesActual, s.caloriesTarget)
        ).filter { it.first in 0.01f..0.99f }
        val closest = candidates.maxByOrNull { it.first }
        return if (closest != null) "Closest to goal · ${closest.second}" else "Tap to see details"
    }

    private fun gapText(label: String, actual: Float, target: Float): Pair<Float, String>? {
        if (target <= 0f) return null
        val ratio = (actual / target).coerceIn(0f, 1f)
        return ratio to "$label ${(ratio * 100).roundToInt()}%"
    }

    private fun pctOf(actual: Float, target: Float): Int {
        if (target <= 0f) return 0
        return min((actual / target) * 100f, 100f).roundToInt()
    }

    private fun metricValue(actual: Float, target: Float, unit: String): String {
        if (target <= 0f) return "${formatNum(actual)}$unit"
        return "${formatNum(actual)}/${formatNum(target)}$unit"
    }

    private fun renderMetricRing(
        context: Context,
        letter: String,
        pct: Int,
        accentColor: Int,
        isDark: Boolean,
        letterColor: Int
    ): Bitmap {
        val density = context.resources.displayMetrics.density
        val size = (44 * density).toInt().coerceAtLeast(44)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        val stroke = size * 0.14f
        val half = stroke / 2f
        val rect = RectF(half, half, size - half, size - half)

        val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (isDark) Color.argb(70, 255, 255, 255) else Color.argb(45, 0, 0, 0)
            style = Paint.Style.STROKE
            strokeWidth = stroke
        }
        canvas.drawArc(rect, 0f, 360f, false, trackPaint)

        val sweep = (pct.coerceIn(0, 100) / 100f) * 360f
        if (sweep > 0f) {
            val progPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = accentColor
                style = Paint.Style.STROKE
                strokeWidth = stroke
                strokeCap = Paint.Cap.ROUND
            }
            canvas.drawArc(rect, -90f, sweep, false, progPaint)
        }

        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = letterColor
            textAlign = Paint.Align.CENTER
            textSize = size * 0.42f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val fm = textPaint.fontMetrics
        val textY = size / 2f - (fm.ascent + fm.descent) / 2f
        canvas.drawText(letter, size / 2f, textY, textPaint)

        return bitmap
    }

    private fun accentForProgress(pct: Int): Int = when {
        pct >= 80 -> Color.parseColor("#66DE93") // green — reward
        pct >= 50 -> Color.parseColor("#56D6C2") // teal — on-track
        pct >= 20 -> Color.parseColor("#FFB74D") // amber — momentum
        else -> Color.parseColor("#FF8A80")      // soft red — nudge, not alarm
    }

    private fun formatNum(value: Float): String {
        val rounded = (value * 10).roundToInt() / 10f
        return if (rounded % 1f == 0f) rounded.toInt().toString() else rounded.toString()
    }

    private data class ProgressSnapshot(
        val totalExercises: Int = 0,
        val completedExercises: Int = 0,
        val proteinActual: Float = 0f,
        val proteinTarget: Float = 0f,
        val caloriesActual: Float = 0f,
        val caloriesTarget: Float = 0f,
        val sleepActual: Float = 0f,
        val sleepTarget: Float = 0f,
        val waterActual: Float = 0f,
        val waterTarget: Float = 0f,
        val dmgs: Float = 0f,
        val focusLabel: String? = null,
        val focusText: String? = null
    )
}
