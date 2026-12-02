package com.example.gymworkout.data

/**
 * Shared food-logging logic used by the Nutrition screen and the AI chat, so both
 * write identical food_log rows and auto-update the Calories/Protein/Carbs totals.
 */
object FoodLogger {

    suspend fun log(dao: NutritionDao, date: String, food: FoodItem, quantity: Float): FoodLogEntry {
        val m = quantity / food.baseAmount
        val entry = FoodLogEntry(
            date = date,
            foodName = food.name,
            quantity = quantity,
            unit = food.servingUnit.label,
            calories = food.caloriesPerBase * m,
            protein = food.proteinPerBase * m,
            carbs = food.carbsPerBase * m,
            fat = food.fatPerBase * m,
            fiber = food.fiberPerBase * m,
            vitaminA = food.vitAPerBase * m,
            vitaminB1 = food.vitB1PerBase * m,
            vitaminB2 = food.vitB2PerBase * m,
            vitaminB3 = food.vitB3PerBase * m,
            vitaminB6 = food.vitB6PerBase * m,
            vitaminB12 = food.vitB12PerBase * m,
            vitaminC = food.vitCPerBase * m,
            vitaminD = food.vitDPerBase * m,
            vitaminE = food.vitEPerBase * m,
            vitaminK = food.vitKPerBase * m,
            folate = food.folatePerBase * m,
            iron = food.ironPerBase * m,
            calcium = food.calciumPerBase * m,
            magnesium = food.magnesiumPerBase * m,
            potassium = food.potassiumPerBase * m,
            zinc = food.zincPerBase * m,
            copper = food.copperPerBase * m,
            selenium = food.seleniumPerBase * m
        )
        dao.insertFoodLog(entry)

        // Auto-add to nutrition categories
        dao.insertEntry(NutritionEntry(date = date, category = NutritionCategory.CALORIES.name, value = entry.calories))
        dao.insertEntry(NutritionEntry(date = date, category = NutritionCategory.PROTEIN.name, value = entry.protein))
        dao.insertEntry(NutritionEntry(date = date, category = NutritionCategory.CARBS.name, value = entry.carbs))
        return entry
    }
}
