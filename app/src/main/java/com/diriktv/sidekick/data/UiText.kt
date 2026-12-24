package com.diriktv.sidekick.data

import android.content.Context
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes

/**
 * Something to tell the viewer, from code that has no Context: which text and what goes into it,
 * not the words themselves. [resolve] looks those up where it's shown, so they're always in the
 * TV's current language.
 */
sealed class UiText {
    /** A string resource. An argument can be a [UiText] itself. */
    data class Res(@StringRes val id: Int, val args: List<Any> = emptyList()) : UiText()

    /** A plurals resource, in the form for [count]. */
    data class Count(@PluralsRes val id: Int, val count: Int, val args: List<Any>) : UiText()

    /** Already words, to show as they are: a name, or what Kick itself answered. */
    data class Plain(val text: String) : UiText()

    /** Several texts in a row. */
    data class Joined(val parts: List<UiText>, val separator: String) : UiText()

    fun resolve(context: Context): String = when (this) {
        is Res -> if (args.isEmpty()) context.getString(id) else context.getString(id, *resolved(context, args))
        is Count -> context.resources.getQuantityString(id, count, *resolved(context, args))
        is Plain -> text
        is Joined -> com.diriktv.sidekick.ui.Fmt.join(context, parts.map { it.resolve(context) }, separator)
    }

    private fun resolved(context: Context, args: List<Any>): Array<Any> =
        args.map { if (it is UiText) it.resolve(context) else it }.toTypedArray()
}

fun uiText(@StringRes id: Int, vararg args: Any): UiText = UiText.Res(id, args.toList())

/** The form of [id] for [count]; [args] fill its placeholders, just the count when there are none. */
fun uiCount(@PluralsRes id: Int, count: Int, vararg args: Any): UiText =
    UiText.Count(id, count, args.toList().ifEmpty { listOf(count) })
