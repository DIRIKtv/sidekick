package com.diriktv.sidekick.ui

import android.app.Activity
import android.app.AlertDialog
import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import androidx.annotation.StringRes
import com.diriktv.sidekick.R
import com.diriktv.sidekick.data.Prefs

/**
 * Settings → Chat → Muted words / Blocked users (also in the player's chat filters): the list,
 * with selecting an entry removing it, and an Add item that opens the TV's keyboard.
 */
object ChatFilterLists {
    fun mutedWords(act: Activity, onChanged: () -> Unit = {}) = show(act, onChanged,
        title = R.string.settings_muted_words,
        subtitle = R.string.muted_words_about,
        addLabel = R.string.muted_words_add,
        hint = R.string.muted_words_hint,
        read = { it.chatMutedWords },
        write = { p, v -> p.chatMutedWords = v },
    )

    fun blockedUsers(act: Activity, onChanged: () -> Unit = {}) = show(act, onChanged,
        title = R.string.settings_blocked_users,
        subtitle = R.string.blocked_users_about,
        addLabel = R.string.blocked_users_add,
        hint = R.string.blocked_users_hint,
        read = { it.chatBlockedUsers },
        write = { p, v -> p.chatBlockedUsers = v },
    )

    private fun show(
        act: Activity,
        onChanged: () -> Unit,
        @StringRes title: Int,
        @StringRes subtitle: Int,
        @StringRes addLabel: Int,
        @StringRes hint: Int,
        read: (Prefs) -> Set<String>,
        write: (Prefs, Set<String>) -> Unit,
    ) {
        val prefs = Prefs(act)
        val sheet = OptionSheet(act)
        sheet.onDismiss = onChanged
        sheet.show(OptionSheet.Page(act.getString(title), eyebrow = act.getString(R.string.chat_filters), subtitle = act.getString(subtitle)) {
            val current = read(prefs).sorted()
            listOf(OptionSheet.Item(act.getString(addLabel), icon = R.drawable.ic_add) { s ->
                askText(act, addLabel, hint) { text ->
                    write(prefs, read(prefs) + text)
                    s.refresh()
                }
            }) + current.map { entry ->
                OptionSheet.Item(entry, value = act.getString(R.string.chat_filters_remove), icon = R.drawable.ic_close) { s ->
                    write(prefs, read(prefs) - entry)
                    s.refresh()
                }
            }
        })
    }

    /** A one-line text box (the TV shows its keyboard); [onDone] gets the trimmed text, if any. */
    private fun askText(act: Activity, @StringRes title: Int, @StringRes hint: Int, onDone: (String) -> Unit) {
        val input = EditText(act).apply {
            setHint(hint)
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_DONE
            setTextColor(act.getColor(R.color.text_primary))
            setHintTextColor(act.getColor(R.color.text_secondary))
        }
        val box = FrameLayout(act).apply {
            setPadding(act.dp(24), act.dp(8), act.dp(24), 0)
            addView(input)
        }
        val dialog = AlertDialog.Builder(act, R.style.KickDialog)
            .setTitle(title)
            .setView(box)
            .setPositiveButton(R.string.chat_filters_add_button) { _, _ -> input.text.toString().trim().takeIf { it.isNotEmpty() }?.let(onDone) }
            .setNegativeButton(R.string.cancel, null)
            .create()
        input.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_DONE) {
                input.text.toString().trim().takeIf { it.isNotEmpty() }?.let(onDone)
                dialog.dismiss()
                true
            } else false
        }
        dialog.show()
        input.requestFocus()
    }
}
