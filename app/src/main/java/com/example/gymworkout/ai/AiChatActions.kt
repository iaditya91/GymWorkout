package com.example.gymworkout.ai

import android.content.Context
import android.util.Log
import com.example.gymworkout.data.Exercise
import com.example.gymworkout.data.ExerciseRepository
import com.example.gymworkout.data.FoodDatabase
import com.example.gymworkout.data.FoodItem
import com.example.gymworkout.data.FoodLogger
import com.example.gymworkout.data.NutritionCategory
import com.example.gymworkout.data.NutritionDao
import com.example.gymworkout.data.NutritionEntry
import com.example.gymworkout.data.NutritionTarget
import com.example.gymworkout.data.ServingUnit
import com.example.gymworkout.data.UserProfile
import com.example.gymworkout.data.WeightEntry
import com.example.gymworkout.data.WorkoutDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * Turns the model's `ACTIONS: [...]` output into validated operations against the
 * app's Room database.
 *
 * Gemini Nano has no native function calling, so the model is prompted to append
 * a JSON array of actions. Each one is resolved against real data (matching
 * exercise and food names) before the user sees it. Nothing is written until
 * the user taps Confirm.
 */
object AiChatActions {

    private const val TAG = "AiChatActions"
    private val DATE_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd")

    data class ParsedReply(val text: String, val actions: List<JSONObject>)

    /** A validated action, ready to show as a confirm card. */
    data class PreparedAction(
        val id: String = UUID.randomUUID().toString(),
        val title: String,
        val detail: String,
        val error: String? = null,
        val execute: (suspend () -> String)? = null
    ) {
        val isValid: Boolean get() = error == null && execute != null
    }

    // ---------------------------------------------------------------------
    // Parsing
    // ---------------------------------------------------------------------

    // Must be followed by JSON (optionally fenced), so prose like
    // "Key actions: rest more" is never mistaken for the marker and cut off.
    private val MARKER = Regex("""(?i)\**[ \t]*ACTIONS?[ \t]*\**[ \t]*:[ \t]*\**(?=\s*(?:```|\[|\{))""")

    fun parse(raw: String): ParsedReply {
        var text = raw.trim().removePrefix("Assistant:").trim()
        val match = MARKER.find(text)
        val jsonRegion: String?
        if (match != null) {
            jsonRegion = text.substring(match.range.last + 1)
            text = text.substring(0, match.range.first)
        } else {
            // Fallback: a fenced JSON block containing a "type" field.
            val fence = Regex("""```(?:json)?\s*([\[{][\s\S]*?[\]}])\s*```""").find(text)
            if (fence != null && fence.groupValues[1].contains("\"type\"")) {
                jsonRegion = fence.groupValues[1]
                text = text.removeRange(fence.range)
            } else {
                jsonRegion = null
            }
        }
        text = text.replace("```json", "").replace("```", "").trim()

        val actions = jsonRegion?.let { extractJsonObjects(it) }.orEmpty()
        return ParsedReply(text, actions)
    }

    /** Extracts every top-level JSON object in [s], tolerating fences and trailing junk. */
    private fun extractJsonObjects(s: String): List<JSONObject> {
        val cleaned = s.replace("```json", "").replace("```", "").trim()
        // Try a well-formed array first.
        val arrStart = cleaned.indexOf('[')
        if (arrStart >= 0) {
            val end = matchingBracket(cleaned, arrStart)
            if (end > arrStart) {
                try {
                    val arr = JSONArray(cleaned.substring(arrStart, end + 1).fixTrailingCommas())
                    return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                } catch (e: Exception) {
                    Log.w(TAG, "Array parse failed, falling back to object scan", e)
                }
            }
        }
        // Fallback: scan for individual {...} objects.
        val out = mutableListOf<JSONObject>()
        var i = 0
        while (i < cleaned.length) {
            if (cleaned[i] == '{') {
                val end = matchingBracket(cleaned, i)
                if (end < 0) break
                try {
                    out += JSONObject(cleaned.substring(i, end + 1).fixTrailingCommas())
                } catch (_: Exception) { }
                i = end + 1
            } else i++
        }
        return out
    }

    private fun matchingBracket(s: String, start: Int): Int {
        val open = s[start]
        val close = if (open == '[') ']' else '}'
        var depth = 0
        var inStr = false
        var i = start
        while (i < s.length) {
            val c = s[i]
            if (inStr) {
                if (c == '\\') i++ else if (c == '"') inStr = false
            } else when (c) {
                '"' -> inStr = true
                open -> depth++
                close -> { depth--; if (depth == 0) return i }
            }
            i++
        }
        return -1
    }

    private fun String.fixTrailingCommas() = replace(Regex(""",\s*([\]}])"""), "$1")

    // ---------------------------------------------------------------------
    // Preparation (validation + resolution against real data)
    // ---------------------------------------------------------------------

    suspend fun prepare(context: Context, json: JSONObject): PreparedAction {
        val db = WorkoutDatabase.getDatabase(context)
        val type = json.optString("type").lowercase().trim()
        return try {
            when (type) {
                "add_exercise" -> prepareAddExercise(db, json)
                "replace_exercise" -> prepareReplaceExercise(db, json)
                "remove_exercise", "delete_exercise" -> prepareRemoveExercise(db, json)
                "update_exercise", "edit_exercise" -> prepareUpdateExercise(db, json)
                "complete_exercise" -> prepareCompleteExercise(db, json)
                "log_food" -> prepareLogFood(db.nutritionDao(), json)
                "log_nutrition", "log_habit", "log_water", "log_sleep" -> prepareLogNutrition(db.nutritionDao(), json, type)
                "set_target" -> prepareSetTarget(db.nutritionDao(), json)
                "log_weight" -> prepareLogWeight(db, json)
                else -> invalid("Unknown action", "The assistant suggested an action the app doesn't support ($type).")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to prepare $json", e)
            invalid("Couldn't prepare action", e.message ?: "Unexpected error")
        }
    }

    private fun invalid(title: String, reason: String) =
        PreparedAction(title = title, detail = "", error = reason)

    // --- Exercises ---------------------------------------------------------

    private suspend fun prepareAddExercise(db: WorkoutDatabase, json: JSONObject): PreparedAction {
        val dao = db.exerciseDao()
        val rawName = json.str("name") ?: return invalid("Add exercise", "No exercise name given.")
        val name = canonicalExerciseName(rawName)
        val day = parseDay(json.opt("day")) ?: AiChatContext.todayIndex()
        val sets = json.int("sets") ?: 3
        val reps = json.repsStr("reps") ?: "10-12"
        val rest = json.int("rest") ?: json.int("rest_seconds") ?: 0
        val dayName = AiChatContext.DAY_NAMES[day]

        val existing = dao.getAllSync().filter { it.dayOfWeek == day }
        if (existing.any { it.name.equals(name, ignoreCase = true) }) {
            return invalid("Add $name", "$name is already in your $dayName plan.")
        }
        return PreparedAction(
            title = "Add $name",
            detail = "$dayName · $sets × $reps" + if (rest > 0) " · ${rest}s rest" else "",
            execute = {
                val order = dao.getMaxOrderIndexForDay(day) + 1
                dao.insert(
                    Exercise(dayOfWeek = day, name = name, sets = sets, reps = reps,
                        restTimeSeconds = rest, orderIndex = order)
                )
                "Added $name to $dayName ($sets × $reps)."
            }
        )
    }

    private suspend fun prepareReplaceExercise(db: WorkoutDatabase, json: JSONObject): PreparedAction {
        val dao = db.exerciseDao()
        val oldName = json.str("old") ?: json.str("name") ?: json.str("from")
            ?: return invalid("Replace exercise", "Which exercise should be replaced?")
        val (ex, _) = findExercise(dao.getAllSync(), oldName, parseDay(json.opt("day")))
            ?: return invalid("Replace $oldName", "Couldn't find \"$oldName\" in your plan.")

        val newRaw = json.str("new") ?: json.str("to") ?: json.str("with")
            ?: ExerciseRepository.findByName(ex.name)?.replacementExercises?.firstOrNull()?.name
            ?: return invalid("Replace ${ex.name}", "No replacement exercise was given.")
        val newName = canonicalExerciseName(newRaw)
        if (newName.equals(ex.name, ignoreCase = true)) {
            return invalid("Replace ${ex.name}", "The replacement is the same exercise.")
        }
        val sets = json.int("sets") ?: ex.sets
        val reps = json.repsStr("reps") ?: ex.reps
        val dayName = AiChatContext.DAY_NAMES[ex.dayOfWeek]
        return PreparedAction(
            title = "Replace ${ex.name} → $newName",
            detail = "$dayName · $sets × $reps",
            execute = {
                dao.update(
                    ex.copy(name = newName, sets = sets, reps = reps, completedSets = 0,
                        isCompleted = false, youtubeUrl = "", notes = "")
                )
                "Replaced ${ex.name} with $newName on $dayName."
            }
        )
    }

    private suspend fun prepareRemoveExercise(db: WorkoutDatabase, json: JSONObject): PreparedAction {
        val dao = db.exerciseDao()
        val name = json.str("name") ?: json.str("old")
            ?: return invalid("Remove exercise", "Which exercise should be removed?")
        val (ex, _) = findExercise(dao.getAllSync(), name, parseDay(json.opt("day")))
            ?: return invalid("Remove $name", "Couldn't find \"$name\" in your plan.")
        val dayName = AiChatContext.DAY_NAMES[ex.dayOfWeek]
        return PreparedAction(
            title = "Remove ${ex.name}",
            detail = "$dayName · ${ex.sets} × ${ex.reps}",
            execute = {
                dao.delete(ex)
                if (ex.supersetGroupId.isNotBlank()) {
                    val remaining = dao.getExercisesByGroupId(ex.supersetGroupId)
                    if (remaining.size == 1) dao.clearSupersetGroupId(remaining[0].id)
                }
                "Removed ${ex.name} from $dayName."
            }
        )
    }

    private suspend fun prepareUpdateExercise(db: WorkoutDatabase, json: JSONObject): PreparedAction {
        val dao = db.exerciseDao()
        val name = json.str("name") ?: return invalid("Edit exercise", "Which exercise should be edited?")
        val (ex, _) = findExercise(dao.getAllSync(), name, parseDay(json.opt("day")))
            ?: return invalid("Edit $name", "Couldn't find \"$name\" in your plan.")
        val sets = json.int("sets")
        val reps = json.repsStr("reps")
        val rest = json.int("rest") ?: json.int("rest_seconds")
        if (sets == null && reps == null && rest == null) {
            return invalid("Edit ${ex.name}", "Nothing to change (sets, reps or rest).")
        }
        val newSets = sets ?: ex.sets
        val newReps = reps ?: ex.reps
        val newRest = rest ?: ex.restTimeSeconds
        val changes = buildList {
            if (sets != null) add("sets ${ex.sets} → $newSets")
            if (reps != null) add("reps ${ex.reps} → $newReps")
            if (rest != null) add("rest ${ex.restTimeSeconds}s → ${newRest}s")
        }.joinToString(" · ")
        return PreparedAction(
            title = "Edit ${ex.name}",
            detail = "${AiChatContext.DAY_NAMES[ex.dayOfWeek]} · $changes",
            execute = {
                val completed = ex.completedSets.coerceAtMost(newSets)
                dao.update(ex.copy(sets = newSets, reps = newReps, restTimeSeconds = newRest,
                    completedSets = completed, isCompleted = completed >= newSets && completed > 0))
                "Updated ${ex.name}: $changes."
            }
        )
    }

    private suspend fun prepareCompleteExercise(db: WorkoutDatabase, json: JSONObject): PreparedAction {
        val dao = db.exerciseDao()
        val name = json.str("name") ?: return invalid("Complete exercise", "Which exercise?")
        val day = parseDay(json.opt("day")) ?: AiChatContext.todayIndex()
        val (ex, _) = findExercise(dao.getAllSync(), name, day)
            ?: return invalid("Complete $name", "Couldn't find \"$name\" in your plan.")
        return PreparedAction(
            title = "Mark ${ex.name} done",
            detail = "${AiChatContext.DAY_NAMES[ex.dayOfWeek]} · all ${ex.sets} sets",
            execute = {
                dao.updateCompletedSets(ex.id, ex.sets, true)
                "Marked ${ex.name} as done."
            }
        )
    }

    /**
     * Finds an exercise by fuzzy name. When [day] is given, only that day is
     * searched. Otherwise today is preferred, then the rest of the week.
     */
    private fun findExercise(all: List<Exercise>, query: String, day: Int?): Pair<Exercise, Int>? {
        val pools = if (day != null) listOf(all.filter { it.dayOfWeek == day })
        else {
            val today = AiChatContext.todayIndex()
            listOf(all.filter { it.dayOfWeek == today }, all.filter { it.dayOfWeek != today })
        }
        for (pool in pools) {
            bestMatch(pool, query) { it.name }?.let { return it to it.dayOfWeek }
        }
        return null
    }

    private fun canonicalExerciseName(raw: String): String {
        val trimmed = raw.trim()
        ExerciseRepository.findByName(trimmed)?.let { return it.name }
        return trimmed.split(" ").joinToString(" ") { w -> w.replaceFirstChar { it.uppercase() } }
    }

    // --- Food & nutrition --------------------------------------------------

    private suspend fun prepareLogFood(dao: NutritionDao, json: JSONObject): PreparedAction {
        val query = json.str("food") ?: json.str("name") ?: return invalid("Log food", "No food name given.")
        val date = parseDate(json.opt("date"))
        val qty = json.float("qty") ?: json.float("quantity") ?: json.float("amount")
        val unit = (json.str("unit") ?: "").lowercase()
        val estCal = json.float("cal") ?: json.float("calories")
        val estProtein = json.float("protein") ?: 0f
        val estCarbs = json.float("carbs") ?: 0f
        val estFat = json.float("fat") ?: 0f

        val customFoods = dao.getAllCustomFoodsSync().map { it.toFoodItem() }
        val match = bestMatch(customFoods + FoodDatabase.foods, query) { it.name }

        val massUnits = setOf("g", "gram", "grams", "ml", "milliliter", "millilitre")
        val (food, quantity) = when {
            match != null && match.servingUnit == ServingUnit.PIECE && unit in massUnits && estCal != null ->
                estimateFood(query, qty, unit, estCal, estProtein, estCarbs, estFat)
            match != null && match.servingUnit == ServingUnit.PIECE ->
                match to (qty ?: match.defaultServing)
            match != null -> {
                val q = when {
                    qty == null -> match.defaultServing
                    unit in massUnits -> qty
                    // "2 servings", "1 bowl", or a bare small number → servings
                    unit.isNotBlank() || qty <= 10f -> qty * match.defaultServing
                    else -> qty
                }
                match to q
            }
            estCal != null -> estimateFood(query, qty, unit, estCal, estProtein, estCarbs, estFat)
            else -> return invalid("Log $query",
                "\"$query\" isn't in the food database. Ask again with calories and macros, or add it as a custom food.")
        }

        val m = quantity / food.baseAmount
        val cal = (food.caloriesPerBase * m).toInt()
        val protein = food.proteinPerBase * m
        val dateLabel = if (date == AiChatContext.todayDate()) "today" else date
        val source = if (food.category == "AI estimate") " · estimated" else ""
        return PreparedAction(
            title = "Log ${AiChatContext.fmt(quantity)}${food.servingUnit.label} ${food.name}",
            detail = "$cal cal · ${AiChatContext.fmt(protein)}g protein · $dateLabel$source",
            execute = {
                FoodLogger.log(dao, date, food, quantity)
                "Logged ${food.name} ($cal cal) for $dateLabel."
            }
        )
    }

    /** Builds a one-off food from the model's estimated totals for the whole portion. */
    private fun estimateFood(
        query: String, qty: Float?, unit: String,
        cal: Float, protein: Float, carbs: Float, fat: Float
    ): Pair<FoodItem, Float> {
        val portion = if (qty != null) " (${AiChatContext.fmt(qty)}${if (unit.isNotBlank()) " $unit" else ""})" else ""
        val name = query.trim().replaceFirstChar { it.uppercase() } + portion
        return FoodItem(
            name = name, category = "AI estimate", servingUnit = ServingUnit.PIECE, defaultServing = 1f,
            caloriesPerBase = cal, proteinPerBase = protein, carbsPerBase = carbs, fatPerBase = fat
        ) to 1f
    }

    private suspend fun resolveCategory(dao: NutritionDao, raw: String): Triple<String, String, String>? {
        val key = raw.lowercase().trim()
        val builtIn = when (key) {
            "water", "hydration" -> NutritionCategory.WATER
            "sleep" -> NutritionCategory.SLEEP
            "protein" -> NutritionCategory.PROTEIN
            "carbs", "carb", "carbohydrates" -> NutritionCategory.CARBS
            "calories", "calorie", "cal", "kcal" -> NutritionCategory.CALORIES
            else -> null
        }
        if (builtIn != null) return Triple(builtIn.name, builtIn.label, builtIn.unit)
        val targets = dao.getAllTargetsSync()
        val t = dao.getCustomTargetByLabel(raw) ?: bestMatch(targets, raw) { it.label }
        return t?.let { Triple(it.category, it.label, it.unit) }
    }

    private suspend fun prepareLogNutrition(dao: NutritionDao, json: JSONObject, type: String): PreparedAction {
        val rawCat = json.str("category") ?: json.str("habit") ?: json.str("name")
            ?: type.removePrefix("log_").takeIf { it == "water" || it == "sleep" }
            ?: return invalid("Log entry", "No category given (e.g. water, sleep, or a habit name).")
        var value = json.float("value") ?: json.float("amount") ?: json.float("qty")
            ?: return invalid("Log $rawCat", "No amount given.")
        val (category, label, unit) = resolveCategory(dao, rawCat)
            ?: return invalid("Log $rawCat", "\"$rawCat\" isn't one of your tracked habits.")
        if (category == NutritionCategory.WATER.name) {
            val u = (json.str("unit") ?: "").lowercase()
            if (u == "ml" || value > 15f) value /= 1000f
        }
        val date = parseDate(json.opt("date"))
        val dateLabel = if (date == AiChatContext.todayDate()) "today" else date
        val v = value
        return PreparedAction(
            title = "Log ${AiChatContext.fmt(v)}$unit $label",
            detail = dateLabel,
            execute = {
                dao.insertEntry(NutritionEntry(date = date, category = category, value = v))
                "Logged ${AiChatContext.fmt(v)}$unit $label for $dateLabel."
            }
        )
    }

    private suspend fun prepareSetTarget(dao: NutritionDao, json: JSONObject): PreparedAction {
        val rawCat = json.str("category") ?: json.str("name")
            ?: return invalid("Set target", "Which target? (e.g. protein, water)")
        val value = json.float("value") ?: json.float("target")
            ?: return invalid("Set $rawCat target", "No target value given.")
        val (category, label, unit) = resolveCategory(dao, rawCat)
            ?: return invalid("Set $rawCat target", "\"$rawCat\" isn't one of your tracked items.")
        val existing = dao.getTargetSync(category)
        val old = existing?.targetValue?.takeIf { it > 0 }?.let { "${AiChatContext.fmt(it)}$unit → " } ?: ""
        return PreparedAction(
            title = "Set $label target",
            detail = "$old${AiChatContext.fmt(value)}$unit per day",
            execute = {
                dao.insertTarget(
                    existing?.copy(targetValue = value)
                        ?: NutritionTarget(category = category, targetValue = value, label = label, unit = unit)
                )
                "$label target set to ${AiChatContext.fmt(value)}$unit."
            }
        )
    }

    private suspend fun prepareLogWeight(db: WorkoutDatabase, json: JSONObject): PreparedAction {
        val userDao = db.userDao()
        val weight = json.float("value") ?: json.float("weight")
            ?: return invalid("Log weight", "No weight given.")
        val profile = userDao.getProfileSync()
        val unit = json.str("unit")?.lowercase()?.let { if (it.startsWith("lb") || it.startsWith("pound")) "lb" else "kg" }
            ?: profile?.weightUnit ?: "kg"
        val date = parseDate(json.opt("date"))
        return PreparedAction(
            title = "Log body weight ${AiChatContext.fmt(weight)}$unit",
            detail = if (date == AiChatContext.todayDate()) "today" else date,
            execute = {
                userDao.upsertWeightEntry(WeightEntry(date = date, weight = weight, unit = unit))
                val latest = userDao.getAllWeightEntriesSync().maxByOrNull { it.date }
                if (latest != null) {
                    val existing = userDao.getAllProfilesSync().firstOrNull() ?: UserProfile()
                    userDao.upsertProfile(existing.copy(weight = latest.weight, weightUnit = latest.unit))
                }
                "Logged body weight ${AiChatContext.fmt(weight)}$unit."
            }
        )
    }

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    private fun tokens(s: String): List<String> =
        s.lowercase().replace(Regex("[^a-z0-9 ]"), " ").split(Regex("\\s+"))
            .filter { it.isNotBlank() }
            .map { if (it.length > 3) it.removeSuffix("s") else it }

    private fun tokenEq(a: String, b: String): Boolean =
        a == b || (a.length >= 4 && b.length >= 4 && (a.startsWith(b) || b.startsWith(a)))

    /**
     * Fuzzy name match: exact → all query words present → best word overlap
     * (at least half). Ties prefer the shorter, more generic name.
     */
    internal fun <T> bestMatch(items: List<T>, query: String, name: (T) -> String): T? {
        if (items.isEmpty() || query.isBlank()) return null
        items.firstOrNull { name(it).equals(query.trim(), ignoreCase = true) }?.let { return it }
        val q = tokens(query)
        if (q.isEmpty()) return null
        var best: T? = null
        var bestScore = 0.0
        var bestLen = Int.MAX_VALUE
        for (item in items) {
            val n = tokens(name(item))
            if (n.isEmpty()) continue
            val hits = q.count { qt -> n.any { tokenEq(qt, it) } }
            val reverse = n.count { nt -> q.any { tokenEq(nt, it) } }
            // Weight query coverage most, but reward names that are mostly matched too.
            val score = hits.toDouble() / q.size * 0.75 + reverse.toDouble() / n.size * 0.25
            if (score > bestScore || (score == bestScore && n.size < bestLen)) {
                best = item; bestScore = score; bestLen = n.size
            }
        }
        return if (bestScore >= 0.5) best else null
    }

    fun parseDay(v: Any?): Int? {
        if (v == null || v == JSONObject.NULL) return null
        if (v is Number) return v.toInt().takeIf { it in 0..6 }
        val s = v.toString().lowercase().trim()
        if (s.isBlank()) return null
        if (s == "today") return AiChatContext.todayIndex()
        if (s == "tomorrow") return (AiChatContext.todayIndex() + 1) % 7
        if (s == "yesterday") return (AiChatContext.todayIndex() + 6) % 7
        val idx = AiChatContext.DAY_NAMES.indexOfFirst { s.startsWith(it.lowercase().take(3)) }
        return idx.takeIf { it >= 0 }
    }

    private fun parseDate(v: Any?): String {
        val today = LocalDate.now()
        val s = v?.takeIf { it != JSONObject.NULL }?.toString()?.lowercase()?.trim().orEmpty()
        return when {
            s.isBlank() || s == "today" -> today.format(DATE_FMT)
            s == "yesterday" -> today.minusDays(1).format(DATE_FMT)
            else -> try {
                LocalDate.parse(s, DATE_FMT).takeIf { !it.isAfter(today) }?.format(DATE_FMT)
                    ?: today.format(DATE_FMT)
            } catch (_: Exception) { today.format(DATE_FMT) }
        }
    }

    private fun JSONObject.str(key: String): String? =
        opt(key)?.takeIf { it != JSONObject.NULL }?.toString()?.trim()?.takeIf { it.isNotBlank() }

    private fun JSONObject.float(key: String): Float? {
        val v = opt(key) ?: return null
        if (v == JSONObject.NULL) return null
        if (v is Number) return v.toFloat()
        return Regex("""-?\d+(\.\d+)?""").find(v.toString())?.value?.toFloatOrNull()
    }

    private fun JSONObject.int(key: String): Int? = float(key)?.toInt()?.takeIf { it > 0 }

    private fun JSONObject.repsStr(key: String): String? {
        val v = opt(key) ?: return null
        if (v == JSONObject.NULL) return null
        return when (v) {
            is Number -> v.toInt().toString()
            else -> v.toString().trim().replace(" ", "").takeIf { it.isNotBlank() }
        }
    }
}
