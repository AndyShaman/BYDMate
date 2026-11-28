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
    fun `models without a fixed price go last in their own order`() {
        // OpenRouter router models report a prompt price of -1 per token (-1e6 per million):
        // sorted by price they came right after the pinned rows with a «-1000000,00$/M» label.
        val input = listOf(
            OpenRouterModel(id = "openrouter/auto", name = "Auto Router", pricingPrompt = -1_000_000.0),
            OpenRouterModel(id = "openrouter/bodybuilder", name = "Body Builder", pricingPrompt = -1_000_000.0),
            model("google/gemini-3.5-flash-lite"),
            OpenRouterModel(id = "a", name = "a", pricingPrompt = 0.1),
            OpenRouterModel(id = "b", name = "b", pricingPrompt = 2.0),
        )
        val result = pinRecommendedModels(input)
        assertEquals(
            listOf("google/gemini-3.5-flash-lite", "a", "b", "openrouter/auto", "openrouter/bodybuilder"),
            result.map { it.id },
        )
    }

    @Test
    fun `price label shows a dash for a model without a fixed price`() {
        assertEquals("—", modelPriceLabel(-1_000_000.0))
        assertEquals("FREE", modelPriceLabel(0.0))
        assertEquals("%.2f\$/M".format(1.5), modelPriceLabel(1.5))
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
