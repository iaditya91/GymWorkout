package com.example.gymworkout.ai

import com.example.gymworkout.data.FoodDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AiChatActionsTest {

    @Test
    fun parsesActionsLineAndStripsItFromReply() {
        val raw = """
            I'll replace Bench Press with Floor Press.
            ACTIONS: [{"type":"replace_exercise","day":"today","old":"Bench Press","new":"Floor Press"}]
        """.trimIndent()
        val p = AiChatActions.parse(raw)
        assertEquals("I'll replace Bench Press with Floor Press.", p.text)
        assertEquals(1, p.actions.size)
        assertEquals("replace_exercise", p.actions[0].getString("type"))
        assertEquals("Floor Press", p.actions[0].getString("new"))
    }

    @Test
    fun noActionsForPlainAnswer() {
        val p = AiChatActions.parse("You've had 85g of protein today.")
        assertEquals("You've had 85g of protein today.", p.text)
        assertTrue(p.actions.isEmpty())
    }

    @Test
    fun proseContainingTheWordActionsIsNotTruncated() {
        val raw = "Recovery tips. Key actions: sleep 8 hours, eat 150g protein, and take a rest day.\n" +
            "Next action: deload next week."
        val p = AiChatActions.parse(raw)
        assertEquals(raw, p.text)
        assertTrue(p.actions.isEmpty())
    }

    @Test
    fun toleratesFencesBoldMarkerAndTrailingCommas() {
        val raw = "Logging it now.\n**Actions:**\n```json\n[{\"type\":\"log_nutrition\",\"category\":\"water\",\"value\":0.5,},]\n```"
        val p = AiChatActions.parse(raw)
        assertEquals("Logging it now.", p.text)
        assertEquals(1, p.actions.size)
        assertEquals(0.5, p.actions[0].getDouble("value"), 0.001)
    }

    @Test
    fun fallsBackToScanningObjectsWhenArrayIsBroken() {
        val raw = """Sure. ACTIONS: [{"type":"log_food","food":"egg","qty":2}, {"type":"log_food","food":"banana","qty":1}"""
        val p = AiChatActions.parse(raw)
        assertEquals(2, p.actions.size)
        assertEquals("banana", p.actions[1].getString("food"))
    }

    @Test
    fun parsesFencedJsonWithoutMarker() {
        val raw = "Here you go:\n```json\n[{\"type\":\"add_exercise\",\"name\":\"Squat\"}]\n```"
        val p = AiChatActions.parse(raw)
        assertEquals("Here you go:", p.text)
        assertEquals(1, p.actions.size)
    }

    @Test
    fun parsesDays() {
        assertEquals(0, AiChatActions.parseDay("Monday"))
        assertEquals(3, AiChatActions.parseDay("thurs"))
        assertEquals(6, AiChatActions.parseDay("SUN"))
        assertEquals(AiChatContext.todayIndex(), AiChatActions.parseDay("today"))
        assertEquals((AiChatContext.todayIndex() + 1) % 7, AiChatActions.parseDay("tomorrow"))
        assertNull(AiChatActions.parseDay("someday"))
        assertNull(AiChatActions.parseDay(null))
    }

    @Test
    fun matchesFoodsFuzzily() {
        fun find(q: String) = AiChatActions.bestMatch(FoodDatabase.foods, q) { it.name }?.name
        assertEquals("Egg (whole)", find("eggs"))
        assertEquals("Banana", find("banana"))
        assertEquals("Chicken breast", find("chicken breast"))
        assertTrue(find("white rice")!!.startsWith("Rice (white"))
        assertNull(find("unicorn steak"))
    }

    @Test
    fun matchesExerciseNames() {
        val plan = listOf("Barbell Bench Press", "Incline Dumbbell Press", "Cable Fly", "Tricep Pushdown")
        fun find(q: String) = AiChatActions.bestMatch(plan, q) { it }
        assertEquals("Barbell Bench Press", find("bench press"))
        assertEquals("Cable Fly", find("cable flys"))
        assertEquals("Tricep Pushdown", find("triceps pushdowns"))
        assertFalse(find("squat") != null)
    }
}
