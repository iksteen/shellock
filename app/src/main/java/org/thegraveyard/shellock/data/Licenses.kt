package org.thegraveyard.shellock.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** The software in this app and its licences, as collected while building it. */
@Serializable
data class Licenses(val components: List<Component>, val texts: List<String>) {
    enum class Section(val label: String) { INCLUDED("Shellock and bundled software"), ANDROID("Android libraries"), RUST("Rust libraries") }

    /** @property texts where its licence texts are in [Licenses.texts], which many share */
    @Serializable
    data class Component(val section: Section, val name: String, val version: String, val license: String, val url: String, val texts: List<Int>)

    companion object {
        suspend fun load(context: Context): Licenses = withContext(Dispatchers.IO) {
            Json.decodeFromString(context.assets.open("licenses.json").use { it.reader().readText() })
        }
    }
}

private val listItem = Regex("""([*•-]|\(?[0-9a-z]{1,3}[.)]|\d+(\.\d+)+\.?)\s.*""", RegexOption.IGNORE_CASE)

/**
 * A licence text for a narrow screen: without the line breaks and indents that were made for 80
 * columns, but with those of lists, headings and copyright lines.
 */
fun paragraphs(text: String): List<String> = buildList {
    val paragraph = StringBuilder()
    var previous = ""
    for (line in text.lines().map(String::trim) + "") {
        if (line.all { it in "-=*_" }) {
            if (paragraph.isNotEmpty()) add(paragraph.toString())
            paragraph.clear()
        } else {
            val continues = previous.length >= 50 && !listItem.matches(line) && !line.startsWith("Copyright")
            if (paragraph.isNotEmpty()) paragraph.append(if (continues) ' ' else '\n')
            paragraph.append(line)
        }
        previous = line
    }
}
