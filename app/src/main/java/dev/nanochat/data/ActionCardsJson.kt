package dev.nanochat.data

import dev.nanochat.ai.ActionCard
import dev.nanochat.ai.ActionCardKind
import org.json.JSONArray
import org.json.JSONObject

/** Action cards are stored on a reply message as a JSON array. */
object ActionCardsJson {
    fun encode(cards: List<ActionCard>): String? {
        if (cards.isEmpty()) return null
        val array = JSONArray()
        for (card in cards) {
            val obj = JSONObject()
                .put(KEY_KIND, card.kind.name)
                .put(KEY_TITLE, card.title)
            if (card.subtitle.isNotEmpty()) {
                obj.put(KEY_SUBTITLE, card.subtitle)
            }
            if (card.params.isNotEmpty()) {
                val paramsObj = JSONObject()
                for ((k, v) in card.params) {
                    paramsObj.put(k, v)
                }
                obj.put(KEY_PARAMS, paramsObj)
            }
            array.put(obj)
        }
        return array.toString()
    }

    fun decode(json: String?): List<ActionCard> {
        if (json.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(json)
            buildList {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val kindName = obj.optNonNullString(KEY_KIND)
                    val kind = ActionCardKind.entries.firstOrNull { it.name == kindName } ?: continue
                    val title = obj.optNonNullString(KEY_TITLE)
                    val subtitle = obj.optNonNullString(KEY_SUBTITLE)
                    val params = decodeParams(obj.optJSONObject(KEY_PARAMS))
                    add(ActionCard(kind = kind, title = title, subtitle = subtitle, params = params))
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun decodeParams(obj: JSONObject?): Map<String, String> {
        if (obj == null || obj.length() == 0) return emptyMap()
        return buildMap {
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (!obj.isNull(key)) {
                    put(key, obj.opt(key)?.toString().orEmpty())
                }
            }
        }
    }

    private fun JSONObject.optNonNullString(key: String): String =
        if (isNull(key)) "" else optString(key, "")

    private const val KEY_KIND = "k"
    private const val KEY_TITLE = "t"
    private const val KEY_SUBTITLE = "s"
    private const val KEY_PARAMS = "p"
}
