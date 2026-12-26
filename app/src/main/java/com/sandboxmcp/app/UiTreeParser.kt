package com.sandboxmcp.app

import android.util.Xml
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader

/**
 * Converts Android uiautomator XML into a compact JSON list of useful nodes
 * (text, content-desc, resource-id, bounds, center x/y, clickable/editable flags).
 */
object UiTreeParser {
    private val BOUNDS_REGEX = Regex("""\[(\d+),(\d+)]\[(\d+),(\d+)]""")

    fun parseToJson(xmlContent: String, maxNodes: Int = 150): JsonArray {
        if (xmlContent.isBlank()) return buildJsonArray { }

        val nodes = mutableListOf<JsonObject>()
        try {
            val parser = Xml.newPullParser()
            parser.setInput(StringReader(xmlContent))
            var eventType = parser.eventType
            while (eventType != XmlPullParser.END_DOCUMENT && nodes.size < maxNodes) {
                if (eventType == XmlPullParser.START_TAG && parser.name == "node") {
                    val text = parser.getAttributeValue(null, "text").orEmpty()
                    val desc = parser.getAttributeValue(null, "content-desc").orEmpty()
                    val resId = parser.getAttributeValue(null, "resource-id").orEmpty()
                    val className = parser.getAttributeValue(null, "class").orEmpty()
                    val clickable = parser.getAttributeValue(null, "clickable") == "true"
                    val enabled = parser.getAttributeValue(null, "enabled") == "true"
                    val boundsRaw = parser.getAttributeValue(null, "bounds").orEmpty()

                    val interesting = text.isNotBlank() || desc.isNotBlank() || clickable ||
                        className.contains("EditText", ignoreCase = true)

                    if (interesting && enabled) {
                        val match = BOUNDS_REGEX.find(boundsRaw)
                        nodes.add(
                            buildJsonObject {
                                if (text.isNotBlank()) put("text", text)
                                if (desc.isNotBlank()) put("contentDesc", desc)
                                if (resId.isNotBlank()) put("resourceId", resId.substringAfterLast('/'))
                                put("class", className.substringAfterLast('.'))
                                put("clickable", clickable)
                                if (match != null) {
                                    val (x1, y1, x2, y2) = match.destructured
                                    val left = x1.toInt()
                                    val top = y1.toInt()
                                    val right = x2.toInt()
                                    val bottom = y2.toInt()
                                    put("bounds", boundsRaw)
                                    put("centerX", (left + right) / 2)
                                    put("centerY", (top + bottom) / 2)
                                }
                            }
                        )
                    }
                }
                eventType = parser.next()
            }
        } catch (_: Throwable) {
            // Return whatever nodes were parsed cleanly
        }
        return JsonArray(nodes)
    }
}
