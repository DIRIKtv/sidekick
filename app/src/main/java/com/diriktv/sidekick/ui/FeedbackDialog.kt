package com.diriktv.sidekick.ui

import android.annotation.SuppressLint
import android.os.Build
import android.text.InputFilter
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentDialog
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import com.diriktv.sidekick.BuildConfig
import com.diriktv.sidekick.R
import com.diriktv.sidekick.data.CrashReports
import com.diriktv.sidekick.data.Feedback
import com.diriktv.sidekick.data.FeedbackPhone
import com.diriktv.sidekick.data.Updater
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Settings → Feedback → Report a bug / Suggest a feature: how to write it, then a card that shows
 * the phone's QR code or a form for the TV's keyboard, and how sending went.
 */
class FeedbackDialog private constructor(
    private val act: FragmentActivity,
    private val kind: Feedback.Kind,
    /** The last crash as it would be sent, if there was one. */
    private val crash: String?,
    private var withCrash: Boolean,
) {
    companion object {
        /**
         * [withCrash]: include the last crash unless the viewer says otherwise (they came here
         * because of it). [onClosed] runs once the whole thing is over, and is told whether sending
         * failed, so the crash is still there for another try.
         */
        fun show(act: FragmentActivity, kind: Feedback.Kind, withCrash: Boolean = false, onClosed: (failed: Boolean) -> Unit = {}) {
            val crash = if (kind == Feedback.Kind.BUG) CrashReports.pending(act)?.let { Feedback.crashDetails(it) } else null
            if (!Feedback.available) return github(act, kind, crash, onClosed)
            var include = withCrash && crash != null
            var next: (() -> Unit)? = null
            val sheet = OptionSheet(act)
            sheet.onDismiss = { next?.invoke() ?: onClosed(false) }
            fun then(action: () -> Unit) {
                next = action
                sheet.dismiss()
            }
            sheet.show(OptionSheet.Page(act.getString(title(kind)), eyebrow = act.getString(R.string.feedback_section), subtitle = included(act)) {
                listOfNotNull(
                    OptionSheet.Item(act.getString(R.string.feedback_on_phone), sub = act.getString(R.string.feedback_on_phone_sub), icon = R.drawable.ic_phone) {
                        then { FeedbackDialog(act, kind, crash, include).open(onClosed) { writeOnPhone() } }
                    },
                    OptionSheet.Item(act.getString(R.string.feedback_on_tv), sub = act.getString(R.string.feedback_on_tv_sub), icon = R.drawable.ic_text) {
                        then { FeedbackDialog(act, kind, crash, include).open(onClosed) { writeHere() } }
                    },
                    if (crash != null) OptionSheet.Item(act.getString(R.string.feedback_crash_include), sub = act.getString(R.string.feedback_crash_include_sub),
                        value = act.getString(if (include) R.string.feedback_crash_on else R.string.feedback_crash_off), icon = R.drawable.ic_bug) {
                        include = !include
                        it.refresh()
                    } else null,
                    // Not after a crash: that isn't the connection's doing.
                    if (kind == Feedback.Kind.BUG && !withCrash) OptionSheet.Item(act.getString(R.string.feedback_test_connection),
                        sub = act.getString(R.string.feedback_test_connection_sub), icon = R.drawable.ic_speed) {
                        then { ConnectionTestDialog.show(act) { onClosed(false) } }
                    } else null,
                    OptionSheet.Item(act.getString(R.string.feedback_on_github), sub = act.getString(R.string.feedback_on_github_sub), icon = R.drawable.ic_language) {
                        then { github(act, kind, crash.takeIf { include }, onClosed) }
                    },
                )
            })
        }

        private fun title(kind: Feedback.Kind) = if (kind == Feedback.Kind.BUG) R.string.feedback_bug else R.string.feedback_suggest

        private fun included(act: FragmentActivity) = includedOnly(act) + " " + act.getString(R.string.feedback_never)

        private fun includedOnly(act: FragmentActivity) = act.getString(R.string.feedback_included,
            BuildConfig.VERSION_NAME, "${Build.MANUFACTURER} ${Build.MODEL}", Build.VERSION.RELEASE)

        private fun github(act: FragmentActivity, kind: Feedback.Kind, crash: String?, onClosed: (Boolean) -> Unit) {
            QrDialog.show(act, act.getString(title(kind)), githubBody(act, kind, crash), githubUrl(kind, crash), GITHUB) { onClosed(false) }
        }

        private fun githubBody(act: FragmentActivity, kind: Feedback.Kind, crash: String?) = act.getString(when {
            kind == Feedback.Kind.SUGGESTION -> R.string.feedback_github_suggest_body
            crash != null -> R.string.feedback_github_crash_body
            else -> R.string.feedback_github_bug_body
        })

        private fun githubUrl(kind: Feedback.Kind, crash: String?) =
            Feedback.githubUrl(kind, Feedback.drafts[kind]?.text.orEmpty(), crash, CrashReports.device())

        private const val GITHUB = "github.com/${Updater.REPO}/issues"
    }

    @SuppressLint("InflateParams") // a dialog's content: it has no parent yet
    private val root = LayoutInflater.from(act).inflate(R.layout.dialog_feedback, null)
    private val dialog = ComponentDialog(act, R.style.KickSheet)
    private val title: ShimmerTextView = root.findViewById(R.id.title)
    private val body: TextView = root.findViewById(R.id.body)
    private val form: View = root.findViewById(R.id.form)
    private val text: EditText = root.findViewById(R.id.text)
    private val email: EditText = root.findViewById(R.id.email)
    private var sending: Job? = null
    /** The last try didn't get through (or was still going). */
    private var unsent = false

    private fun open(onClosed: (Boolean) -> Unit, first: FeedbackDialog.() -> Unit) {
        dialog.setContentView(root)
        dialog.window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            // The keyboard moves the card up rather than covering it.
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN)
            // Writing on the phone takes a while, and the screen saver would end it.
            addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        setUpFields()
        // Leaving the app closes it: the phone page only works while this is on screen.
        val leaving = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) dialog.dismiss() }
        dialog.setOnDismissListener {
            keepDraft()
            sending?.cancel()
            FeedbackPhone.stop()
            act.lifecycle.removeObserver(leaving)
            onClosed(unsent)
        }
        act.lifecycle.addObserver(leaving)
        first()
        dialog.show()
        val card = root.findViewById<View>(R.id.card)
        card.alpha = 0f
        card.scaleX = 0.96f
        card.scaleY = 0.96f
        card.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(180).start()
    }

    private fun setUpFields() {
        text.apply {
            setHint(if (kind == Feedback.Kind.BUG) R.string.feedback_bug_hint else R.string.feedback_suggest_hint)
            // One line as far as the keyboard knows, so it has a Done key; shown over several.
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_FULLSCREEN
            setHorizontallyScrolling(false)
            maxLines = 4
            filters = arrayOf(InputFilter.LengthFilter(Feedback.MAX_TEXT))
            font(AppFonts.Weight.REGULAR)
        }
        email.filters = arrayOf(InputFilter.LengthFilter(Feedback.MAX_EMAIL))
        email.font(AppFonts.Weight.REGULAR)
        for (field in listOf(text, email)) field.setOnEditorActionListener { v, action, _ ->
            if (action != EditorInfo.IME_ACTION_DONE) return@setOnEditorActionListener false
            act.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(v.windowToken, 0)
            root.findViewById<LinearLayout>(R.id.buttons).getChildAt(0)?.requestFocus()
            true
        }
    }

    private fun writeOnPhone() {
        val url = FeedbackPhone.start(act, kind, includedOnly(act), crash, withCrash) { draft, include ->
            Feedback.drafts[kind] = draft
            withCrash = include
            send(report(), fromPhone = true)
        }
        if (url == null) {
            Toast.makeText(act, R.string.feedback_no_network, Toast.LENGTH_LONG).show()
            return writeHere()
        }
        show(act.getString(title(kind)), act.getString(R.string.feedback_phone_body), qr = url, shownUrl = url.substringBefore("/?"),
            buttons = listOf(R.string.feedback_close to { dialog.dismiss() }, R.string.feedback_on_tv to { writeHere() }))
    }

    private fun writeHere() {
        FeedbackPhone.stop()
        val draft = Feedback.drafts[kind] ?: Feedback.Draft()
        text.setText(draft.text)
        text.setSelection(text.length())
        email.setText(draft.email)
        show(act.getString(title(kind)), null, writing = true,
            buttons = listOf(R.string.feedback_send to { sendTyped() }, R.string.feedback_close to { dialog.dismiss() }))
        text.post {
            text.requestFocus()
            act.getSystemService(InputMethodManager::class.java)?.showSoftInput(text, 0)
        }
    }

    private fun sendTyped() {
        val address = email.text.toString().trim()
        val (problem, field) = when {
            text.text.isBlank() && !withCrash -> R.string.feedback_write_first to text
            address.isNotEmpty() && !Feedback.validEmail(address) -> R.string.feedback_bad_email to email
            else -> null to null
        }
        if (problem != null) {
            Toast.makeText(act, problem, Toast.LENGTH_LONG).show()
            field?.requestFocus()
            return
        }
        keepDraft()
        send(report(), fromPhone = false)
    }

    /** What's in the form, if it's showing, for the next time it opens. */
    private fun keepDraft() {
        if (form.visibility == View.VISIBLE) Feedback.drafts[kind] = Feedback.Draft(text.text.toString(), email.text.toString().trim())
    }

    private fun report(): Feedback.Report {
        val draft = Feedback.drafts[kind] ?: Feedback.Draft()
        return Feedback.Report(kind, draft.text, draft.email.ifEmpty { null }, crash.takeIf { withCrash })
    }

    private fun send(report: Feedback.Report, fromPhone: Boolean) {
        if (sending?.isActive == true) return
        FeedbackPhone.status = FeedbackPhone.Status(FeedbackPhone.State.SENDING)
        // No button to press: OK pressed twice on Send would stop it again. Back still does.
        show(act.getString(R.string.feedback_sending), null, buttons = emptyList())
        title.shimmer = true
        unsent = true
        sending = act.lifecycleScope.launch {
            val result = Feedback.send(report)
            sending = null
            if (result == Feedback.Result.Sent) sent(report) else failed(report, result, fromPhone)
        }
    }

    private fun sent(report: Feedback.Report) {
        unsent = false
        Feedback.drafts.remove(kind)
        // Reported now, so it isn't offered again.
        if (report.crash != null) CrashReports.clear(act)
        FeedbackPhone.status = FeedbackPhone.Status(FeedbackPhone.State.SENT)
        show(act.getString(R.string.feedback_sent), act.getString(R.string.feedback_sent_about),
            buttons = listOf(R.string.feedback_close to { dialog.dismiss() }))
    }

    private fun failed(report: Feedback.Report, result: Feedback.Result, fromPhone: Boolean) {
        val refused = result == Feedback.Result.Refused
        val why = when (result) {
            is Feedback.Result.Wait -> ((result.waitMs + 59_999) / 60_000).toInt().let { act.resources.getQuantityString(R.plurals.feedback_failed_wait, it, it) }
            Feedback.Result.Refused -> act.getString(R.string.feedback_failed_refused)
            else -> act.getString(R.string.feedback_failed_offline)
        }
        FeedbackPhone.status = FeedbackPhone.Status(FeedbackPhone.State.FAILED,
            if (refused) act.getString(R.string.feedback_page_refused) else why)
        show(act.getString(R.string.feedback_failed), why, qr = if (refused) githubUrl(kind, report.crash) else null, shownUrl = if (refused) GITHUB else null,
            buttons = listOfNotNull(
                if (!refused) R.string.feedback_try_again to { send(report, fromPhone) } else null,
                // The phone still has its own copy to change.
                if (!fromPhone) R.string.feedback_edit to { writeHere() } else null,
                if (!refused) R.string.feedback_on_github to {
                    show(act.getString(title(kind)), githubBody(act, kind, report.crash), qr = githubUrl(kind, report.crash), shownUrl = GITHUB,
                        buttons = listOf(R.string.feedback_close to { dialog.dismiss() }))
                } else null,
                if (refused) R.string.feedback_close to { dialog.dismiss() } else null, // otherwise Back does
            ))
    }

    /** Fills the card. The first button gets the focus (the text box, when [writing]). */
    private fun show(
        titleText: String,
        bodyText: String?,
        qr: String? = null,
        shownUrl: String? = null,
        writing: Boolean = false,
        buttons: List<Pair<Int, () -> Unit>>,
    ) {
        title.shimmer = false
        title.text = titleText
        body.text = bodyText.orEmpty()
        body.setVisible(bodyText != null)
        root.findViewById<View>(R.id.qr_frame).setVisible(qr != null)
        if (qr != null) root.findViewById<ImageView>(R.id.qr).setImageBitmap(qrBitmap(qr, act.dp(200)))
        root.findViewById<TextView>(R.id.url).apply { text = shownUrl.orEmpty(); setVisible(shownUrl != null) }
        form.setVisible(writing)
        root.findViewById<View>(R.id.crash_scroll).setVisible(crash != null && withCrash)
        root.findViewById<TextView>(R.id.crash).text = crash.orEmpty()
        root.findViewById<TextView>(R.id.included).apply { text = included(act); setVisible(writing) }
        val row = root.findViewById<LinearLayout>(R.id.buttons)
        row.removeAllViews()
        for ((label, action) in buttons) {
            row.addView(TextView(act, null, 0, R.style.Pill).apply {
                setText(label)
                font(AppFonts.Weight.MEDIUM)
                setOnClickListener { action() }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, act.dp(40)).apply { marginEnd = act.dp(12) })
        }
        // ▼ out of the form lands on Send, not on whichever button is nearest the middle.
        val first = row.getChildAt(0)?.apply { id = View.generateViewId() } ?: return
        for (last in listOf(R.id.crash_scroll, R.id.email)) root.findViewById<View>(last).nextFocusDownId = first.id
        if (crash != null && withCrash) email.nextFocusDownId = R.id.crash_scroll
        if (!writing) row.post { row.getChildAt(0)?.requestFocus() }
    }
}
