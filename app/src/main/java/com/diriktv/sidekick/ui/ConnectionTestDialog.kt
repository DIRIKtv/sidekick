package com.diriktv.sidekick.ui

import android.annotation.SuppressLint
import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentDialog
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import com.diriktv.sidekick.R
import com.diriktv.sidekick.data.AppDns
import com.diriktv.sidekick.data.ConnectionTest
import com.diriktv.sidekick.data.ConnectionVerdict
import com.diriktv.sidekick.data.DnsProvider
import com.diriktv.sidekick.data.Prefs
import com.diriktv.sidekick.data.UiText
import com.diriktv.sidekick.data.connectionVerdict
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** "Test my connection": a row per check, ticked off as they finish, then what it means and what to do. */
class ConnectionTestDialog private constructor(private val act: FragmentActivity, private val slug: String?) {
    companion object {
        /**
         * [slug]: the channel being watched, whose stream is then the one tested. [onDismiss] is
         * told whether it closed because the viewer left the app, rather than closing it here.
         */
        fun show(act: FragmentActivity, slug: String? = null, onDismiss: (left: Boolean) -> Unit = {}) =
            ConnectionTestDialog(act, slug).show(onDismiss)

        private fun label(step: ConnectionTest.Step) = when (step) {
            ConnectionTest.Step.INTERNET -> R.string.test_step_internet
            ConnectionTest.Step.NAMES -> R.string.test_step_names
            ConnectionTest.Step.API -> R.string.test_step_api
            ConnectionTest.Step.VIDEO -> R.string.test_step_video
            ConnectionTest.Step.CHAT -> R.string.test_step_chat
        }
    }

    @SuppressLint("InflateParams") // a dialog's content: it has no parent yet
    private val root = LayoutInflater.from(act).inflate(R.layout.dialog_connection_test, null)
    private val dialog = ComponentDialog(act, R.style.KickSheet)
    private val steps: LinearLayout = root.findViewById(R.id.steps)
    private val title: TextView = root.findViewById(R.id.title)
    private val advice: TextView = root.findViewById(R.id.advice)
    private var job: Job? = null

    private fun show(onDismiss: (Boolean) -> Unit) {
        dialog.setContentView(root)
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        var left = false
        val leaving = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                left = true
                dialog.dismiss()
            }
        }
        dialog.setOnDismissListener {
            job?.cancel()
            act.lifecycle.removeObserver(leaving)
            onDismiss(left)
        }
        act.lifecycle.addObserver(leaving)
        start()
        dialog.show()
        val card = root.findViewById<View>(R.id.card)
        card.alpha = 0f
        card.scaleX = 0.96f
        card.scaleY = 0.96f
        card.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(180).start()
    }

    private fun start() {
        job?.cancel()
        title.setText(R.string.test_running)
        advice.setText(R.string.test_running_about)
        steps.removeAllViews()
        val rows = ConnectionTest.Step.entries.associateWith { step ->
            LayoutInflater.from(act).inflate(R.layout.item_connection_step, steps, false).also {
                it.findViewById<TextView>(R.id.label).setText(label(step))
                it.alpha = 0.5f
                steps.addView(it)
            }
        }
        setButtons(listOf(R.string.cancel to { dialog.dismiss() }))
        job = act.lifecycleScope.launch {
            val results = ConnectionTest(act, slug).run { step, state, detail -> bind(rows.getValue(step), state, detail) }
            show(connectionVerdict(results), online = results.network)
        }
    }

    private fun bind(row: View, state: ConnectionTest.State, detail: UiText?) {
        row.alpha = if (state == ConnectionTest.State.SKIPPED) 0.5f else 1f
        val running = state == ConnectionTest.State.RUNNING
        row.findViewById<ShimmerTextView>(R.id.label).shimmer = running
        row.findViewById<TextView>(R.id.value).text = detail?.resolve(act) ?: act.getString(when (state) {
            ConnectionTest.State.RUNNING -> R.string.test_checking
            ConnectionTest.State.PASSED -> R.string.test_passed
            ConnectionTest.State.FAILED -> R.string.test_failed
            ConnectionTest.State.SKIPPED -> R.string.test_skipped
        })
        row.findViewById<ImageView>(R.id.icon).apply {
            val passed = state == ConnectionTest.State.PASSED
            visibility = if (passed || state == ConnectionTest.State.FAILED) View.VISIBLE else View.INVISIBLE
            setImageResource(if (passed) R.drawable.ic_check else R.drawable.ic_close)
            imageTintList = ColorStateList.valueOf(act.getColor(if (passed) R.color.kick_green else R.color.live_red))
        }
    }

    private fun show(verdict: ConnectionVerdict, online: Boolean) {
        title.text = verdict.title.resolve(act)
        val dns = if (online) Fmt.join(act, listOf(act.getString(R.string.settings_dns), AppDns.status.resolve(act))) else null
        advice.text = listOfNotNull(verdict.advice?.resolve(act), dns).joinToString("\n\n")
        setButtons(listOfNotNull(
            if (verdict.suggestsDns) R.string.test_change_dns to { pickDns() } else null,
            R.string.close to { dialog.dismiss() },
            R.string.test_again to { start() },
        ))
    }

    /** The same choice as Settings → Playback → DNS server; picking one tests again with it. */
    private fun pickDns() {
        val prefs = Prefs(act)
        OptionSheet(act).show(OptionSheet.Page(act.getString(R.string.settings_dns), subtitle = act.getString(R.string.test_dns_about)) {
            DnsProvider.entries.map { p ->
                OptionSheet.Item(p.label.resolve(act), sub = p.sub.resolve(act), checked = p == prefs.dnsServer) {
                    prefs.dnsServer = p
                    AppDns.switchTo(p)
                    it.dismiss()
                    start()
                }
            }
        })
    }

    /** The first button gets the focus. */
    private fun setButtons(buttons: List<Pair<Int, () -> Unit>>) {
        val row = root.findViewById<LinearLayout>(R.id.buttons)
        row.removeAllViews()
        for ((label, action) in buttons) {
            row.addView(TextView(act, null, 0, R.style.Pill).apply {
                setText(label)
                font(AppFonts.Weight.MEDIUM)
                setOnClickListener { action() }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, act.dp(40)).apply { marginEnd = act.dp(12) })
        }
        row.getChildAt(0).post { row.getChildAt(0)?.requestFocus() }
    }
}
