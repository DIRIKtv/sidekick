package com.diriktv.sidekick.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhonePageTest {
    private val nasty = "L'été \"ici\" </script><b>&\u2028 {{b}} \\ $1"

    @Test
    fun textCantBreakOutOfTheHtml() {
        val html = PhonePage.fill("<p title=\"{{a}}\">{{a}}</p>", mapOf("a" to nasty, "b" to "no"))
        val safe = "L&#39;été &quot;ici&quot; &lt;/script&gt;&lt;b&gt;&amp;\u2028 {{b}} \\ $1"
        assertEquals("<p title=\"$safe\">$safe</p>", html)
    }

    @Test
    fun textCantBreakOutOfTheScript() {
        val script = PhonePage.fill("var T={{STRINGS}};", mapOf("a" to nasty))
        assertFalse(script.contains("</") || script.contains("\u2028") || script.contains("&"))
        // And it's still the same text once the browser has read it.
        assertEquals(nasty, JSONObject(script.removePrefix("var T=").removeSuffix(";")).getString("a"))
    }

    @Test
    fun rawMarkupIsLeftAlone() =
        assertEquals("<i>1</i>", PhonePage.fill("{{x}}", emptyMap(), mapOf("x" to "<i>1</i>")))

    /** Every text a page asks for exists, and every one it's given is used. */
    @Test
    fun pagesAndTheirTextsMatch() {
        for ((name, page) in mapOf("sign-in" to PairingServer.PAGE, "chat" to PhoneChat.PAGE, "backup" to Backup.PAGE)) {
            val marked = Regex("""\{\{(\w+)\}\}""").findAll(page.html).map { it.groupValues[1] }.toSet() - BUILT_IN
            val scripted = Regex("""\bT\.(\w+)""").findAll(page.html).map { it.groupValues[1] }.toSet()
            // The chat page picks a poll's state by the name Kick gives it: T['state_' + state].
            val looked = if (page.html.contains("T['state_'+")) page.strings.keys.filter { it.startsWith("state_") }.toSet() else emptySet()
            val missing = (marked - "LOGO" + scripted) - page.strings.keys
            assertTrue("$name lacks $missing", missing.isEmpty())
            val unused = page.strings.keys - marked - scripted - looked
            assertTrue("$name doesn't use $unused", unused.isEmpty())
        }
    }

    private companion object {
        val BUILT_IN = setOf("STRINGS", "LANG", "DIR")
    }
}
