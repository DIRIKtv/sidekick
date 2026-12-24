package com.diriktv.sidekick.data

import android.content.Context
import android.text.TextUtils
import android.view.View
import androidx.annotation.StringRes
import com.diriktv.sidekick.R
import org.json.JSONObject
import java.util.Locale

/**
 * Puts the TV's language into the pages served to phones. A page marks where its text goes:
 * {{name}} in the HTML, and {{STRINGS}} in its script for a JSON object of all of them. Both are
 * escaped here, so a page never has to trust what a translation contains.
 */
internal class PhonePage(val html: String, val strings: Map<String, Int>) {
    /** The page in the TV's language right now. [raw] fills markers with markup of the page's own. */
    fun render(context: Context, raw: Map<String, String> = emptyMap()): String {
        // What the text is really in: a TV set to a language Sidekick doesn't have gets English.
        val language = context.getString(R.string.translation_language)
        val rtl = TextUtils.getLayoutDirectionFromLocale(Locale.forLanguageTag(language)) == View.LAYOUT_DIRECTION_RTL
        return fill(html, strings.mapValues { context.getString(it.value) },
            raw + mapOf("LANG" to escape(language), "DIR" to if (rtl) "rtl" else "ltr"))
    }

    companion object {
        private val MARKER = Regex("""\{\{(\w+)\}\}""")

        fun fill(html: String, text: Map<String, String>, raw: Map<String, String> = emptyMap()): String =
            // In one pass, so a translation that happens to contain a marker stays as it is.
            MARKER.replace(html) { m ->
                val name = m.groupValues[1]
                when {
                    name == "STRINGS" -> script(text)
                    name in raw -> raw.getValue(name)
                    else -> escape(text.getValue(name))
                }
            }

        /** For HTML text and quoted attributes. */
        fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\"", "&quot;").replace("'", "&#39;")

        /** A JavaScript object. JSON takes care of quotes; the rest could end the script or a line of it. */
        private fun script(text: Map<String, String>) = JSONObject(text).toString()
            .replace("<", "\\u003c").replace(">", "\\u003e").replace("&", "\\u0026")
            .replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")

        /** For the page's script: F(T.name, a, b) puts a and b in for `%1$s` and `%2$s`. */
        const val FORMAT_JS =
            """function F(s){var a=arguments;return s.replace(/%(\d)\${'$'}[sd]/g,function(_,i){return a[+i]})}"""
    }
}

/** A plain-text answer to a phone, in the TV's language. */
internal fun LocalHttp.respondText(s: java.net.Socket, code: Int, context: Context?, @StringRes text: Int) =
    respond(s, code, "text/plain; charset=utf-8", context?.getString(text).orEmpty())
