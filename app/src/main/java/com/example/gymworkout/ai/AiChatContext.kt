package com.example.gymworkout.ai

import android.content.Context
import com.example.gymworkout.data.ExerciseRepository
import com.example.gymworkout.data.NutritionCategory
import com.example.gymworkout.data.WorkoutDatabase
import kotlinx.coroutines.flow.first
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Builds a compact, plain-text snapshot of the user's in-app data for the chat
 * prompt. Gemini Nano has a small context window, so keep this tight: names and
 * numbers only, no prose.
 */
object AiChatContext {

    val DAY_NAMES = listOf("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday")
    private val DATE_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd")
    private const val KG_TO_LB = 2.20462

    fun todayIndex(): Int = LocalDate.now().dayOfWeek.value - 1
    fun todayDate(): String = LocalDate.now().format(DATE_FMT)

    suspend fun build(context: Context): String {
        val db = WorkoutDatabase.getDatabase(context)
        val exerciseDao = db.exerciseDao()
        val nutritionDao = db.nutritionDao()
        val userDao = db.userDao()
        val setLogDao = db.workoutSetLogDao()

        val today = LocalDate.now()
        val todayIdx = todayIndex()
        val todayStr = today.format(DATE_FMT)
        val sb = StringBuilder()

        sb.appendLine("Today: ${DAY_NAMES[todayIdx]} $todayStr")

        // --- Profile ---
        val profile = userDao.getProfileSync()
        val useLb = profile?.weightUnit == "lb"
        val wUnit = if (useLb) "lb" else "kg"
        if (profile != null) {
            val parts = mutableListOf<String>()
            if (profile.name.isNotBlank()) parts += "name ${profile.name}"
            val latest = userDao.getLatestWeightEntry().first()
            val weight = latest?.weight ?: profile.weight
            if (weight > 0) parts += "weight ${fmt(weight)}${profile.weightUnit}"
            if (profile.targetWeight > 0) parts += "target ${fmt(profile.targetWeight)}${profile.weightUnit}"
            if (profile.height > 0) parts += "height ${fmt(profile.height)}${profile.heightUnit}"
            parts += "level ${profile.fitnessLevel}"
            if (profile.requiredShape.isNotBlank()) parts += "goal ${profile.requiredShape}"
            sb.appendLine("Profile: ${parts.joinToString(", ")}")
        }

        // --- Workout plan ---
        val allExercises = exerciseDao.getAllSync().groupBy { it.dayOfWeek }
        val headings = exerciseDao.getAllDayHeadingsSync().associate { it.dayOfWeek to it.heading }

        sb.appendLine()
        val todayHeading = headings[todayIdx]?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""
        sb.appendLine("TODAY'S WORKOUT$todayHeading:")
        val todays = allExercises[todayIdx].orEmpty().sortedBy { it.orderIndex }
        if (todays.isEmpty()) {
            sb.appendLine("- rest day / nothing planned")
        } else {
            for (ex in todays) {
                val status = when {
                    ex.isCompleted -> "done"
                    ex.completedSets > 0 -> "${ex.completedSets}/${ex.sets} sets done"
                    else -> "not started"
                }
                val alts = ExerciseRepository.findByName(ex.name)
                    ?.replacementExercises?.take(2)?.joinToString(", ") { it.name }
                    ?.takeIf { it.isNotBlank() }
                    ?.let { "; alternatives: $it" } ?: ""
                sb.appendLine("- ${ex.name} ${ex.sets}x${ex.reps} [$status]$alts")
            }
        }

        sb.appendLine()
        sb.appendLine("WEEKLY PLAN:")
        for (d in 0..6) {
            if (d == todayIdx) continue
            val list = allExercises[d].orEmpty().sortedBy { it.orderIndex }
            val heading = headings[d]?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""
            val names = if (list.isEmpty()) "rest" else {
                val shown = list.take(8).joinToString(", ") { "${it.name} ${it.sets}x${it.reps}" }
                if (list.size > 8) "$shown, +${list.size - 8} more" else shown
            }
            sb.appendLine("- ${DAY_NAMES[d]}$heading: $names")
        }

        // --- Recent lifting history (best set per exercise, last 14 days) ---
        val now = System.currentTimeMillis()
        val logs = setLogDao.getLogsInRange(now - 14L * 24 * 3600 * 1000, now).first()
        if (logs.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("RECENT LIFTS (best set, last 14 days):")
            logs.groupBy { it.exerciseName }
                .mapValues { (_, l) -> l.maxWith(compareBy({ it.weightKg }, { it.reps })) }
                .entries.sortedByDescending { it.value.loggedAt }
                .take(8)
                .forEach { (name, best) ->
                    val w = if (useLb) best.weightKg * KG_TO_LB else best.weightKg
                    sb.appendLine("- $name: ${fmt(w.toFloat())}$wUnit x ${best.reps}")
                }
        }

        // --- Nutrition / habits today ---
        val targets = nutritionDao.getAllTargetsSync()
        sb.appendLine()
        sb.appendLine("TODAY'S NUTRITION & HABITS (logged / target):")
        val builtIn = NutritionCategory.entries.map { it.name }
        val ordered = builtIn.mapNotNull { c -> targets.find { it.category == c } } +
            targets.filter { it.category !in builtIn }
        if (ordered.isEmpty()) {
            for (cat in NutritionCategory.entries) {
                val v = nutritionDao.getTotalForDateAndCategorySync(todayStr, cat.name)
                sb.appendLine("- ${cat.label}: ${fmt(v)}${cat.unit}")
            }
        } else {
            for (t in ordered) {
                val v = nutritionDao.getTotalForDateAndCategorySync(todayStr, t.category)
                val label = t.label.ifBlank { NutritionCategory.entries.find { it.name == t.category }?.label ?: t.category }
                val unit = t.unit.ifBlank { NutritionCategory.entries.find { it.name == t.category }?.unit ?: "" }
                val target = if (t.targetValue > 0) " / ${fmt(t.targetValue)}$unit" else ""
                sb.appendLine("- $label: ${fmt(v)}$unit$target")
            }
        }

        val foodLog = nutritionDao.getFoodLogForDate(todayStr).first()
        sb.appendLine()
        sb.appendLine("FOOD EATEN TODAY:")
        if (foodLog.isEmpty()) {
            sb.appendLine("- nothing logged yet")
        } else {
            for (f in foodLog.reversed().take(12)) {
                sb.appendLine("- ${f.foodName} ${fmt(f.quantity)}${f.unit}: ${f.calories.toInt()}cal, ${fmt(f.protein)}g protein")
            }
            if (foodLog.size > 12) sb.appendLine("- +${foodLog.size - 12} more")
        }

        // 7-day averages (excluding today) so the model can talk about trends.
        val pastDays = (1..7).map { today.minusDays(it.toLong()).format(DATE_FMT) }
        val pastCals = pastDays.map { nutritionDao.getTotalForDateAndCategorySync(it, NutritionCategory.CALORIES.name) }
        val pastProtein = pastDays.map { nutritionDao.getTotalForDateAndCategorySync(it, NutritionCategory.PROTEIN.name) }
        val loggedDays = pastCals.count { it > 0 }
        if (loggedDays > 0) {
            sb.appendLine()
            sb.appendLine(
                "LAST 7 DAYS: avg ${(pastCals.sum() / loggedDays).toInt()}cal, " +
                    "${(pastProtein.sum() / loggedDays).toInt()}g protein per logged day ($loggedDays days logged)"
            )
        }

        return sb.toString().trimEnd()
    }

    fun fmt(v: Float): String =
        if (v == v.toLong().toFloat()) v.toLong().toString()
        else String.format(Locale.US, "%.1f", v)
}
