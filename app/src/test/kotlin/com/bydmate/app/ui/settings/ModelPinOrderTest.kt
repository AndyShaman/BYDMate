package com.bydmate.app.ui.settings

import com.bydmate.app.data.remote.OpenRouterModel
import org.junit.Assert.assertEquals
import org.junit.Test

class ModelPinOrderTest {

    private fun model(id: String) = OpenRouterModel(id = id, name = id, pricingPrompt = 0.0)

    @Test
    fun `pins recommended models first in fixed order without duplicates`() {
        val input = listOf(
            model("a"),
            model("google/gemini-4-hydrogen"),
            model("b"),
            model("google/gemini-3.5-flash-lite"),
            model("c"),
        )
        val result = pinRecommendedModels(input)
        assertEquals(
            listOf(
                "google/gemini-3.5-flash-lite",
                "google/gemini-4-hydrogen",
                "a",
                "b",
                "c",
            ),
            result.map { it.id },
        )
    }

    @Test
    fun `leaves order unchanged when no recommended models are present`() {
        val input = listOf(model("a"), model("b"), model("c"))
        val result = pinRecommendedModels(input)
        assertEquals(listOf("a", "b", "c"), result.map { it.id })
    }

    @Test
    fun `pins single present recommended model first without duplicating`() {
        val input = listOf(model("a"), model("google/gemini-4-hydrogen"), model("b"))
        val result = pinRecommendedModels(input)
        assertEquals(
            listOf("google/gemini-4-hydrogen", "a", "b"),
            result.map { it.id },
        )
    }
}
