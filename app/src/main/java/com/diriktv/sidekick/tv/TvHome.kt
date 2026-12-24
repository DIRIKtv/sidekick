package com.diriktv.sidekick.tv

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.media.tv.TvContract
import android.os.Build
import androidx.annotation.RequiresApi
import com.diriktv.sidekick.R
import com.diriktv.sidekick.data.Follows
import com.diriktv.sidekick.data.HistoryEntry
import com.diriktv.sidekick.data.KickApi
import com.diriktv.sidekick.data.LiveStream
import com.diriktv.sidekick.data.Prefs
import com.diriktv.sidekick.ui.Img
import com.diriktv.sidekick.ui.LinkActivity
import com.diriktv.sidekick.ui.MainActivity
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors

/**
 * The Android TV home screen: a "Live on Kick" row (live follows first, then top streams) and
 * past broadcasts in the system's Continue watching row. Does nothing where the launcher doesn't
 * support it (older Android, Fire TV).
 */
object TvHome {
    private const val CHANNEL_KEY = "tv_channel_id"
    private const val JOB_PERIODIC = 4101
    private const val JOB_NOW = 4102
    private const val MAX_PROGRAMS = 20

    /** One thread for every provider write, so two refreshes can't interleave their delete + insert. */
    private val io = Executors.newSingleThreadExecutor()
    private val ioDispatcher = io.asCoroutineDispatcher()

    fun supported(ctx: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) &&
            ctx.packageManager.resolveContentProvider(TvContract.AUTHORITY, 0) != null

    /** Keep the row fresh in the background (every 30 minutes, when there's a network). */
    fun schedule(ctx: Context) {
        if (!supported(ctx) || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val js = ctx.getSystemService(JobScheduler::class.java) ?: return
        if (js.getPendingJob(JOB_PERIODIC) != null) return
        js.schedule(
            JobInfo.Builder(JOB_PERIODIC, ComponentName(ctx, TvHomeJob::class.java))
                .setPeriodic(30 * 60_000L)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .build()
        )
    }

    /** Fill the row as soon as possible (the launcher asks for this right after install). */
    fun refreshSoon(ctx: Context) {
        if (!supported(ctx)) return
        val js = ctx.getSystemService(JobScheduler::class.java) ?: return
        js.schedule(
            JobInfo.Builder(JOB_NOW, ComponentName(ctx, TvHomeJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setOverrideDeadline(60_000)
                .build()
        )
        schedule(ctx)
    }

    /** Looks up who's live and republishes the row. */
    suspend fun refresh(ctx: Context) {
        if (!supported(ctx)) return
        val follows = runCatching { Follows.liveNow(ctx) }.getOrDefault(emptyList())
        val top = if (follows.size >= MAX_PROGRAMS) emptyList() else runCatching {
            KickApi.livestreams(language = Prefs(ctx).language.ifEmpty { null }, limit = MAX_PROGRAMS).items
        }.getOrDefault(emptyList())
        withContext(ioDispatcher) { publishLive(ctx, follows, top) }
    }

    /** Same as [refresh] with data a screen already has. */
    fun publishAsync(ctx: Context, follows: List<LiveStream>, top: List<LiveStream>) {
        if (!supported(ctx)) return
        val app = ctx.applicationContext
        io.execute { publishLive(app, follows, top) }
    }

    /**
     * Brings the row up to date in place: channels still live keep their program (updated),
     * channels that went offline are removed and new ones added. The launcher keeps its position
     * in the row, and doesn't flash an empty row between a delete-all and the inserts.
     */
    private fun publishLive(ctx: Context, follows: List<LiveStream>, top: List<LiveStream>) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        runCatching {
            val id = channelId(ctx) ?: return
            val cr = ctx.contentResolver
            val seen = HashSet<String>()
            val items = (follows.map { it to true } + top.map { it to false })
                .filter { seen.add(it.first.slug.lowercase()) }
                .take(MAX_PROGRAMS)
            // What's in the row now: provider id (the slug) -> program id. Duplicates get tidied away.
            val existing = HashMap<String, Long>()
            val extras = ArrayList<Long>()
            cr.query(TvContract.buildPreviewProgramsUriForChannel(id),
                arrayOf(TvContract.PreviewPrograms._ID, TvContract.PreviewPrograms.COLUMN_INTERNAL_PROVIDER_ID), null, null, null,
            )?.use { c ->
                while (c.moveToNext()) {
                    val key = c.getString(1)?.lowercase()
                    if (key == null || existing.put(key, c.getLong(0)) != null) extras += c.getLong(0)
                }
            }
            val wanted = items.map { it.first.slug.lowercase() }.toSet()
            for ((key, programId) in existing) if (key !in wanted) extras += programId
            extras.forEach { cr.delete(TvContract.buildPreviewProgramUri(it), null, null) }
            items.forEachIndexed { i, (s, followed) ->
                val values = ContentValues().apply {
                    put(TvContract.PreviewPrograms.COLUMN_CHANNEL_ID, id)
                    put(TvContract.PreviewPrograms.COLUMN_TYPE, TvContract.PreviewPrograms.TYPE_CHANNEL)
                    put(TvContract.PreviewPrograms.COLUMN_TITLE, s.username)
                    put(TvContract.PreviewPrograms.COLUMN_SHORT_DESCRIPTION,
                        com.diriktv.sidekick.ui.Fmt.join(ctx, listOfNotNull(if (followed) ctx.getString(R.string.following) else null, s.category, s.title.takeIf { it.isNotBlank() })))
                    put(TvContract.PreviewPrograms.COLUMN_POSTER_ART_URI, Img.thumb(s.thumbnail, 720))
                    put(TvContract.PreviewPrograms.COLUMN_POSTER_ART_ASPECT_RATIO, TvContract.PreviewPrograms.ASPECT_RATIO_16_9)
                    put(TvContract.PreviewPrograms.COLUMN_LOGO_URI, s.avatar)
                    put(TvContract.PreviewPrograms.COLUMN_LIVE, 1)
                    put(TvContract.PreviewPrograms.COLUMN_INTERACTION_TYPE, TvContract.PreviewPrograms.INTERACTION_TYPE_VIEWERS)
                    put(TvContract.PreviewPrograms.COLUMN_INTERACTION_COUNT, s.viewers.toLong())
                    put(TvContract.PreviewPrograms.COLUMN_INTENT_URI, LinkActivity.watchUri(ctx, s.slug))
                    put(TvContract.PreviewPrograms.COLUMN_INTERNAL_PROVIDER_ID, s.slug.lowercase())
                    put(TvContract.PreviewPrograms.COLUMN_WEIGHT, items.size - i)
                }
                val programId = existing[s.slug.lowercase()]
                val updated = programId != null && cr.update(TvContract.buildPreviewProgramUri(programId), values, null, null) > 0
                if (!updated) cr.insert(TvContract.PreviewPrograms.CONTENT_URI, values)
            }
        }
    }

    /** Our preview channel, created (and shown on the home screen) the first time. */
    @RequiresApi(Build.VERSION_CODES.O)
    private fun channelId(ctx: Context): Long? {
        val sp = ctx.getSharedPreferences("sidekick", Context.MODE_PRIVATE)
        val cr = ctx.contentResolver
        val saved = sp.getLong(CHANNEL_KEY, -1)
        // The provider only returns this app's channels. Keep one (preferably the one the system
        // shows; only the first channel an app makes is approved automatically) and drop extras.
        val ours = cr.query(
            TvContract.Channels.CONTENT_URI,
            arrayOf(TvContract.Channels._ID, TvContract.Channels.COLUMN_INTERNAL_PROVIDER_ID, TvContract.Channels.COLUMN_BROWSABLE,
                TvContract.Channels.COLUMN_DISPLAY_NAME),
            null, null, null,
        )?.use { c ->
            buildList { while (c.moveToNext()) if (c.getString(1) == "live") add(Triple(c.getLong(0), c.getInt(2) == 1, c.getString(3))) }
        }.orEmpty()
        if (ours.isNotEmpty()) {
            val keep = ours.maxBy { (id, browsable, _) -> (if (browsable) 2 else 0) + (if (id == saved) 1 else 0) }.first
            ours.filter { it.first != keep }.forEach { cr.delete(TvContract.buildChannelUri(it.first), null, null) }
            if (keep != saved) sp.edit().putLong(CHANNEL_KEY, keep).apply()
            // The row was named in the language the TV had when it was made.
            val name = ctx.getString(R.string.tv_row_live)
            if (ours.first { it.first == keep }.third != name) {
                cr.update(TvContract.buildChannelUri(keep), ContentValues().apply { put(TvContract.Channels.COLUMN_DISPLAY_NAME, name) }, null, null)
            }
            return keep
        }
        val uri = cr.insert(TvContract.Channels.CONTENT_URI, ContentValues().apply {
            put(TvContract.Channels.COLUMN_TYPE, TvContract.Channels.TYPE_PREVIEW)
            put(TvContract.Channels.COLUMN_DISPLAY_NAME, ctx.getString(R.string.tv_row_live))
            put(TvContract.Channels.COLUMN_APP_LINK_INTENT_URI,
                Intent(ctx, MainActivity::class.java).toUri(Intent.URI_INTENT_SCHEME))
            put(TvContract.Channels.COLUMN_INTERNAL_PROVIDER_ID, "live")
        }) ?: return null
        val id = ContentUris.parseId(uri)
        sp.edit().putLong(CHANNEL_KEY, id).apply()
        runCatching {
            cr.openOutputStream(TvContract.buildChannelLogoUri(id))?.use { out ->
                logo(ctx).compress(Bitmap.CompressFormat.PNG, 100, out)
            }
        }
        runCatching { TvContract.requestChannelBrowsable(ctx, id) }
        return id
    }

    private fun logo(ctx: Context): Bitmap {
        val d = ctx.getDrawable(R.mipmap.ic_launcher)!!
        val size = 256
        return Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).also {
            d.setBounds(0, 0, size, size)
            d.draw(Canvas(it))
        }
    }

    /**
     * Puts a partly watched past broadcast in Continue watching, or takes it out when it's
     * finished ([positionMs] 0).
     */
    fun updateWatchNext(ctx: Context, entry: HistoryEntry, positionMs: Long, durationMs: Long) {
        if (!supported(ctx) || entry.kind != HistoryEntry.VOD || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val id = entry.videoId ?: return
        val app = ctx.applicationContext
        io.execute {
            runCatching {
                val cr = app.contentResolver
                val existing = cr.query(
                    TvContract.WatchNextPrograms.CONTENT_URI,
                    arrayOf(TvContract.WatchNextPrograms._ID, TvContract.WatchNextPrograms.COLUMN_INTERNAL_PROVIDER_ID),
                    null, null, null,
                )?.use { c ->
                    var found: Long? = null
                    while (c.moveToNext()) if (c.getString(1) == id) { found = c.getLong(0); break }
                    found
                }
                if (positionMs <= 0) {
                    existing?.let { cr.delete(TvContract.buildWatchNextProgramUri(it), null, null) }
                    return@runCatching
                }
                val values = ContentValues().apply {
                    put(TvContract.WatchNextPrograms.COLUMN_TYPE, TvContract.WatchNextPrograms.TYPE_CLIP)
                    put(TvContract.WatchNextPrograms.COLUMN_WATCH_NEXT_TYPE, TvContract.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE)
                    put(TvContract.WatchNextPrograms.COLUMN_LAST_ENGAGEMENT_TIME_UTC_MILLIS, System.currentTimeMillis())
                    put(TvContract.WatchNextPrograms.COLUMN_LAST_PLAYBACK_POSITION_MILLIS, positionMs.toInt())
                    put(TvContract.WatchNextPrograms.COLUMN_DURATION_MILLIS, durationMs.toInt())
                    put(TvContract.WatchNextPrograms.COLUMN_TITLE, entry.title.ifBlank { entry.username })
                    put(TvContract.WatchNextPrograms.COLUMN_SHORT_DESCRIPTION, entry.username)
                    put(TvContract.WatchNextPrograms.COLUMN_POSTER_ART_URI, Img.thumb(entry.thumbnail, 720))
                    put(TvContract.WatchNextPrograms.COLUMN_POSTER_ART_ASPECT_RATIO, TvContract.WatchNextPrograms.ASPECT_RATIO_16_9)
                    put(TvContract.WatchNextPrograms.COLUMN_INTENT_URI, LinkActivity.vodUri(app, id))
                    put(TvContract.WatchNextPrograms.COLUMN_INTERNAL_PROVIDER_ID, id)
                }
                if (existing != null) cr.update(TvContract.buildWatchNextProgramUri(existing), values, null, null)
                else cr.insert(TvContract.WatchNextPrograms.CONTENT_URI, values)
            }
        }
    }

    /** Removes everything we put in Continue watching (after clearing watch history). */
    fun clearWatchNext(ctx: Context) {
        if (!supported(ctx) || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val app = ctx.applicationContext
        io.execute { runCatching { app.contentResolver.delete(TvContract.WatchNextPrograms.CONTENT_URI, null, null) } }
    }
}
