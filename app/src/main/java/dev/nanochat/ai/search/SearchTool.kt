package dev.nanochat.ai.search

import com.google.mlkit.genai.schema.tools.FunctionDeclaration
import com.google.mlkit.genai.schema.tools.FunctionSchema
import com.google.mlkit.genai.schema.tools.FunctionType

/** The `webSearch(query)` function offered to Gemini Nano. */
object SearchTool {
    const val NAME = "webSearch"

    val declaration = FunctionDeclaration(
        NAME,
        "Search the web for current information such as news, weather, prices, sports and recent events.",
        FunctionSchema(
            FunctionType.OBJECT,
            null,
            mapOf("query" to FunctionSchema(FunctionType.STRING, "A short search query")),
            listOf("query"),
        ),
    )
}
