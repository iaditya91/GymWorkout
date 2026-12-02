package com.example.gymworkout.ai

import android.content.Context
import android.util.Log
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.prompt.Candidate
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerativeModel
import com.google.mlkit.genai.prompt.TextPart
import com.google.mlkit.genai.prompt.generateContentRequest

/**
 * On-device coach chat backed by Gemini Nano.
 *
 * Each turn the prompt is rebuilt from: instructions + action schema, a fresh
 * snapshot of the user's data ([AiChatContext]), and recent conversation. The
 * model may append `ACTIONS: [...]`; those are resolved by [AiChatActions] and
 * shown to the user as confirm cards.
 */
object AiChatEngine {

    private const val TAG = "AiChatEngine"

    enum class ActionStatus { PENDING, APPLIED, CANCELLED, FAILED, INVALID }

    data class ActionItem(
        val action: AiChatActions.PreparedAction,
        val status: ActionStatus,
        val result: String? = null
    )

    data class ChatMessage(
        val text: String,
        val isUser: Boolean,
        val timestamp: Long = System.currentTimeMillis(),
        val actions: List<ActionItem> = emptyList(),
        val id: Long = System.nanoTime()
    )

    private var generativeModel: GenerativeModel? = null
    private var modelAvailable: Boolean? = null

    suspend fun isAvailable(): Boolean {
        modelAvailable?.let { return it }
        return try {
            val model = Generation.getClient()
            val status = model.checkStatus()
            Log.d(TAG, "Feature status: $status")
            when (status) {
                FeatureStatus.AVAILABLE -> {
                    generativeModel = model
                    modelAvailable = true
                    true
                }
                FeatureStatus.DOWNLOADABLE -> {
                    Log.d(TAG, "Model downloadable, starting download...")
                    model.download().collect { downloadStatus ->
                        Log.d(TAG, "Download status: $downloadStatus")
                    }
                    generativeModel = model
                    modelAvailable = true
                    true
                }
                else -> {
                    Log.w(TAG, "Gemini Nano status: $status")
                    modelAvailable = false
                    false
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Gemini Nano not available", e)
            modelAvailable = false
            false
        }
    }

    /**
     * Generates the assistant's reply to [userMessage]. [history] is the
     * conversation so far, not including [userMessage].
     */
    suspend fun generateReply(
        context: Context,
        history: List<ChatMessage>,
        userMessage: String
    ): ChatMessage {
        val model = generativeModel
            ?: return ChatMessage("Gemini Nano is not available on this device.", isUser = false)

        return try {
            val dataSnapshot = try {
                AiChatContext.build(context)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to build data context", e)
                "(user data unavailable)"
            }

            val prompt = fitPrompt(model, dataSnapshot, history, userMessage)
            val raw = generateFull(model, prompt)
            Log.d(TAG, "Raw reply: $raw")
            if (raw.isBlank()) return ChatMessage("Sorry, I couldn't generate a response.", isUser = false)

            val parsed = AiChatActions.parse(raw)
            val actions = parsed.actions.take(8).map { json ->
                val prepared = AiChatActions.prepare(context, json)
                ActionItem(prepared, if (prepared.isValid) ActionStatus.PENDING else ActionStatus.INVALID)
            }
            val text = parsed.text.ifBlank {
                if (actions.isNotEmpty()) "Here's what I'll do. Review and confirm below." else raw
            }
            ChatMessage(text, isUser = false, actions = actions)
        } catch (e: Exception) {
            Log.e(TAG, "Error generating response", e)
            ChatMessage("Sorry, something went wrong: ${e.message}", isUser = false)
        }
    }

    /**
     * Gemini Nano caps each response at a small number of output tokens. When a
     * reply stops with MAX_TOKENS, feed the partial answer back and let the model
     * continue, so long answers aren't cut off mid-sentence.
     */
    private suspend fun generateFull(model: GenerativeModel, prompt: String): String {
        val limit = try { model.getTokenLimit() } catch (_: Exception) { 4000 }
        val sb = StringBuilder()
        repeat(MAX_CONTINUATIONS + 1) { round ->
            val fullPrompt = if (round == 0) prompt else prompt + " " + sb.toString()
            if (round > 0) {
                val tokens = try {
                    model.countTokens(generateContentRequest(TextPart(fullPrompt)) {}).totalTokens
                } catch (_: Exception) { fullPrompt.length / 4 }
                if (tokens > limit - OUTPUT_TOKENS) {
                    Log.w(TAG, "No room to continue reply ($tokens tokens)")
                    return sb.toString().trim()
                }
            }
            val response = model.generateContent(
                generateContentRequest(TextPart(fullPrompt)) {
                    temperature = 0.2f
                    topK = 16
                    maxOutputTokens = OUTPUT_TOKENS
                }
            )
            val candidate = response.candidates.firstOrNull() ?: return sb.toString().trim()
            val chunk = candidate.text.orEmpty()
            // Continuations may restart with "Assistant:" or repeat a leading space.
            sb.append(if (round == 0) chunk.trimStart() else chunk.removePrefix("Assistant:"))
            Log.d(TAG, "Round $round finishReason=${candidate.finishReason} len=${chunk.length}")
            if (candidate.finishReason != Candidate.FinishReason.MAX_TOKENS || chunk.isBlank()) {
                return sb.toString().trim()
            }
        }
        return sb.toString().trim()
    }

    private const val OUTPUT_TOKENS = 256
    private const val MAX_CONTINUATIONS = 3

    /** Builds the prompt, dropping old history if it would overflow the model's input limit. */
    private suspend fun fitPrompt(
        model: GenerativeModel,
        data: String,
        history: List<ChatMessage>,
        userMessage: String
    ): String {
        val limit = try { model.getTokenLimit() } catch (_: Exception) { 4000 }
        val budget = limit - 600 // leave room for the reply
        for (turns in listOf(8, 4, 2, 0)) {
            val prompt = buildPrompt(data, history.takeLast(turns), userMessage)
            val tokens = try {
                model.countTokens(generateContentRequest(TextPart(prompt)) {}).totalTokens
            } catch (_: Exception) {
                prompt.length / 4
            }
            if (tokens <= budget) return prompt
            Log.w(TAG, "Prompt too long ($tokens > $budget) with $turns turns, trimming")
        }
        return buildPrompt(data.take(3000), emptyList(), userMessage)
    }

    private fun buildPrompt(data: String, history: List<ChatMessage>, userMessage: String): String {
        val sb = StringBuilder()
        sb.appendLine(SYSTEM_PROMPT)
        sb.appendLine()
        sb.appendLine("=== USER DATA (live from the app) ===")
        sb.appendLine(data)
        sb.appendLine("=== END USER DATA ===")
        sb.appendLine()
        if (history.isNotEmpty()) {
            sb.appendLine("Conversation so far:")
            for (msg in history) {
                if (msg.isUser) {
                    sb.appendLine("User: ${msg.text.take(400)}")
                } else {
                    sb.appendLine("Assistant: ${msg.text.take(400)}")
                    // Let the model know what actually happened to its proposed actions.
                    msg.actions.forEach { a ->
                        sb.appendLine("  [${a.action.title}: ${a.status.name.lowercase()}]")
                    }
                }
            }
            sb.appendLine()
        }
        sb.appendLine("User: $userMessage")
        sb.append("Assistant:")
        return sb.toString()
    }

    private val SYSTEM_PROMPT = """
You are the built-in fitness coach of the GymWorkout app. You can SEE the user's real app data (below) and you can CHANGE it with actions.

RULES:
1. Answer questions using USER DATA. Quote real numbers from it. If something is not in USER DATA, say you don't see it. Never make up the user's data.
2. Keep replies short (under 100 words), friendly and practical.
3. If the user asks to add, replace, remove or edit an exercise, log food, log water/sleep/a habit, log body weight, or change a daily target, write one short sentence, then on the LAST line write ACTIONS: followed by a JSON array.
4. The app asks the user to confirm before applying, so say what you WILL do. Never claim it is already done.
5. Only write ACTIONS when the user asks for a change. For questions or advice, do not write ACTIONS.
6. "day" is one of: today, tomorrow, monday, tuesday, wednesday, thursday, friday, saturday, sunday. If the user doesn't say a day, use the day where the exercise is in WEEKLY PLAN / TODAY'S WORKOUT, otherwise "today".
7. Use exercise names exactly as written in USER DATA when referring to existing exercises.
8. For log_food, "qty" is the number of pieces/servings or grams the user said. Always include your best estimate of TOTAL cal, protein, carbs, fat for that whole amount.

ACTION FORMATS:
{"type":"add_exercise","day":"monday","name":"Barbell Squat","sets":4,"reps":"6-8"}
{"type":"replace_exercise","day":"today","old":"Bench Press","new":"Incline Dumbbell Press"}
{"type":"remove_exercise","day":"friday","name":"Leg Curl"}
{"type":"update_exercise","day":"today","name":"Deadlift","sets":5,"reps":"5"}
{"type":"complete_exercise","day":"today","name":"Pull-up"}
{"type":"log_food","food":"chicken breast","qty":200,"unit":"g","cal":330,"protein":62,"carbs":0,"fat":7}
{"type":"log_nutrition","category":"water","value":0.5}
{"type":"log_nutrition","category":"sleep","value":7.5}
{"type":"set_target","category":"protein","value":160}
{"type":"log_weight","value":78.4}

EXAMPLES:
User: swap bench press for something easier on my shoulders
Assistant: I'll replace Bench Press with Floor Press, which limits shoulder range of motion.
ACTIONS: [{"type":"replace_exercise","day":"today","old":"Bench Press","new":"Floor Press"}]

User: I had 2 eggs and a banana for breakfast
Assistant: I'll log 2 eggs and 1 banana for today.
ACTIONS: [{"type":"log_food","food":"egg","qty":2,"unit":"pc","cal":156,"protein":12.6,"carbs":1.2,"fat":10.6},{"type":"log_food","food":"banana","qty":1,"unit":"pc","cal":105,"protein":1.3,"carbs":27,"fat":0.4}]

User: how much protein do I still need today?
Assistant: You've logged 85g of your 150g protein target, so you need about 65g more. A chicken breast and a cup of Greek yogurt would close the gap.
""".trim()
}
