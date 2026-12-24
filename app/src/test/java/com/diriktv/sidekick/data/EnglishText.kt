package com.diriktv.sidekick.data

import com.diriktv.sidekick.R
import org.w3c.dom.Element
import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

/** The words a [UiText] stands for, read from the English XML: what Android would show, without an Android. */
fun UiText.english(): String = when (this) {
    is UiText.Res -> English.string(id).let { if (args.isEmpty()) it else it.format(Locale.US, *english(args)) }
    is UiText.Count -> English.plural(id, count).format(Locale.US, *english(args))
    is UiText.Plain -> text
    is UiText.Joined -> parts.joinToString(separator) { it.english() }
}

private fun english(args: List<Any>) = args.map { if (it is UiText) it.english() else it }.toTypedArray()

object English {
    // Gradle runs the tests in the module's folder.
    private val resources = File("src/main/res/values").listFiles { f -> f.name.contains("strings") || f.name == "donottranslate.xml" }!!
        .map { DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(it) }
    private val strings = resources.flatMap { it.elements("string") }.associate { it.getAttribute("name") to unescape(it.textContent) }
    private val plurals = resources.flatMap { it.elements("plurals") }.associate { p ->
        p.getAttribute("name") to p.elements("item").associate { it.getAttribute("quantity") to unescape(it.textContent) }
    }
    private val stringNames = names(R.string::class.java)
    private val pluralNames = names(R.plurals::class.java)

    fun string(id: Int): String = strings.getValue(stringNames.getValue(id))

    fun plural(id: Int, count: Int): String =
        plurals.getValue(pluralNames.getValue(id)).getValue(if (count == 1) "one" else "other")

    private fun names(c: Class<*>) = c.fields.filter { it.type == Int::class.javaPrimitiveType }.associate { it.getInt(null) to it.name }

    private fun org.w3c.dom.Document.elements(tag: String) = documentElement.elements(tag)

    private fun Element.elements(tag: String) = getElementsByTagName(tag).let { l -> List(l.length) { l.item(it) as Element } }

    /** A quote that isn't escaped only marks where spaces count. */
    private fun unescape(s: String) = s.replace(Regex("(?<!\\\\)\""), "").replace("\\n", "\n").replace(Regex("""\\(.)"""), "$1")
}
