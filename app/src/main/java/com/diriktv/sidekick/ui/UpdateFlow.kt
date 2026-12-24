package com.diriktv.sidekick.ui

import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import com.diriktv.sidekick.R
import com.diriktv.sidekick.data.KickErrors
import com.diriktv.sidekick.data.ReleaseNotes
import com.diriktv.sidekick.data.UiText
import com.diriktv.sidekick.data.Updater
import com.diriktv.sidekick.data.uiText
import kotlinx.coroutines.launch
import java.io.File

/** The "update available" panel, then a download card with a live meter, then the installer. */
class UpdateFlow(private val act: FragmentActivity, private val release: Updater.Release) {
    private val sheet = OptionSheet(act)
    private var apk: File? = null
    private var error: UiText? = null

    fun show() {
        sheet.show(OptionSheet.Page(act.getString(R.string.update_available), eyebrow = "Sidekick ${release.version}", subtitle = notes()) {
            listOf(
                OptionSheet.Item(act.getString(R.string.update_now), sub = sizeLabel(), icon = R.drawable.ic_download) { startDownload() },
                OptionSheet.Item(act.getString(R.string.update_not_now), icon = R.drawable.ic_close) { it.dismiss() },
                OptionSheet.Item(act.getString(R.string.update_skip), icon = R.drawable.ic_info) {
                    Updater.skip(act, release.version); it.dismiss()
                },
            )
        })
    }

    private fun notes(): String = ReleaseNotes.forTv(release.notes).ifEmpty { act.getString(R.string.update_no_notes) }

    private fun sizeLabel() = if (release.sizeBytes > 0) act.getString(R.string.size_mb, mb(release.sizeBytes)) else null

    private fun mb(bytes: Long) = Fmt.decimal(bytes / 1_048_576.0)

    private var dialog: androidx.activity.ComponentDialog? = null
    private var job: kotlinx.coroutines.Job? = null

    /** Swaps the menu for the download card: a meter, the size and time left, then install. */
    private fun startDownload() {
        sheet.dismiss()
        @android.annotation.SuppressLint("InflateParams") // a dialog's content: it has no parent yet
        val root = android.view.LayoutInflater.from(act).inflate(R.layout.dialog_update, null)
        val d = androidx.activity.ComponentDialog(act, R.style.KickSheet)
        d.setContentView(root)
        d.window?.setLayout(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT)
        d.setOnDismissListener { job?.cancel() }
        dialog = d
        d.show()
        val card = root.findViewById<android.view.View>(R.id.card)
        card.alpha = 0f
        card.translationY = act.dp(16).toFloat()
        card.animate().alpha(1f).translationY(0f).setDuration(260)
            .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
        download(root)
    }

    private fun download(root: android.view.View) {
        apk = null
        error = null
        val percent = root.findViewById<TextView>(R.id.percent)
        percent.text = percentText(0)
        val meter = root.findViewById<DownloadMeter>(R.id.meter).apply {
            reset()
            // The number counts up with the bar as drawn, so it never runs ahead of it.
            onDisplay = { percent.text = percentText((it * 100).toInt()) }
        }
        val title = root.findViewById<TextView>(R.id.title)
        val status = root.findViewById<TextView>(R.id.status)
        title.text = act.getString(R.string.update_title, release.version)
        status.setText(R.string.update_starting)
        setButtons(root, listOf(R.string.cancel to { dialog?.dismiss() }))
        val samples = ArrayDeque<Pair<Long, Long>>()
        job = act.lifecycleScope.launch {
            try {
                apk = Updater.download(act, release) { done, total ->
                    val f = if (total > 0) done.toFloat() / total else 0f
                    meter.setProgress(f)
                    val now = android.os.SystemClock.uptimeMillis()
                    samples.addLast(now to done)
                    while (samples.size > 2 && now - samples.first().first > 4_000) samples.removeFirst()
                    status.text = progressLine(done, total, samples)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                error = (e as? Updater.UpdateException)?.reason
                    ?: uiText(if (KickErrors.isOffline(e)) R.string.update_error_offline else R.string.update_error_other)
            }
            val err = error
            if (err != null) {
                meter.failed = true
                title.setText(R.string.update_failed)
                status.text = err.resolve(act)
                setButtons(root, listOf(R.string.try_again to { download(root) }, R.string.cancel to { dialog?.dismiss() }))
                return@launch
            }
            meter.complete()
            title.setText(R.string.update_ready)
            status.text = act.getString(R.string.update_downloaded, release.version)
            if (Updater.canInstall(act)) {
                setButtons(root, listOf(R.string.update_install_now to { install() }))
                // Let the check finish drawing, then hand over to the installer.
                kotlinx.coroutines.delay(1_100)
                install()
            } else {
                status.setText(R.string.update_allow_about)
                setButtons(root, listOf(R.string.update_allow to { allowInstalls() }, R.string.update_install to { install() }))
            }
        }
    }

    /** "45%" with its sign smaller than the number, on whichever side the TV's language puts it. */
    private fun percentText(n: Int): CharSequence {
        val s = android.text.SpannableString(Fmt.percent(n))
        s.forEachIndexed { i, c ->
            if (c.isDigit()) return@forEachIndexed
            s.setSpan(android.text.style.RelativeSizeSpan(2f / 3), i, i + 1, 0)
            s.setSpan(android.text.style.ForegroundColorSpan(act.getColor(R.color.text_secondary)), i, i + 1, 0)
        }
        return s
    }

    /** "1.2 of 2.4 MB • 3s left", with the speed taken over the last few seconds. */
    private fun progressLine(done: Long, total: Long, samples: ArrayDeque<Pair<Long, Long>>): String {
        if (total <= 0) return act.getString(R.string.size_mb, mb(done))
        val (t0, b0) = samples.first()
        val (t1, b1) = samples.last()
        val rate = if (t1 - t0 >= 1_000 && b1 > b0) (b1 - b0) * 1000f / (t1 - t0) else 0f
        val left = if (rate > 0) ((total - done) / rate).toInt() else -1
        val eta = when {
            left < 0 -> null
            left < 2 -> act.getString(R.string.update_almost_done)
            left < 60 -> act.getString(R.string.update_seconds_left, left)
            left < 600 -> act.getString(R.string.update_minutes_left, left / 60, left % 60)
            else -> act.getString(R.string.update_long_wait)
        }
        return Fmt.join(act, listOfNotNull(act.getString(R.string.update_progress, mb(done), mb(total)), eta))
    }

    private fun setButtons(root: android.view.View, buttons: List<Pair<Int, () -> Unit>>) {
        val row = root.findViewById<android.widget.LinearLayout>(R.id.buttons)
        row.removeAllViews()
        buttons.forEachIndexed { i, (label, action) ->
            row.addView(TextView(act, null, 0, R.style.Pill).apply {
                setText(label)
                font(AppFonts.Weight.MEDIUM)
                setOnClickListener { action() }
            }, android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, act.dp(40)).apply {
                marginEnd = act.dp(12)
            })
            if (i == 0) row.getChildAt(0).post { row.getChildAt(0)?.requestFocus() }
        }
    }

    private fun allowInstalls() {
        if (!Updater.openInstallPermission(act)) {
            Toast.makeText(
                act,
                R.string.update_allow_fire_tv,
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    private fun install() {
        val file = apk ?: return
        if (!Updater.canInstall(act)) {
            allowInstalls()
            return
        }
        dialog?.setOnDismissListener(null)
        dialog?.dismiss()
        runCatching { Updater.install(act, file) }.onFailure {
            Toast.makeText(act, act.getString(R.string.update_installer_error, it.message.orEmpty()), Toast.LENGTH_LONG).show()
        }
    }
}
