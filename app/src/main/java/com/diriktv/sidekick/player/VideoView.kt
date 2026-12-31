package com.diriktv.sidekick.player

import android.content.Context
import android.util.AttributeSet
import android.view.SurfaceView
import androidx.media3.common.Format
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView

/**
 * The full-screen player's picture. With image enhancement on, Media3 doesn't tell how big the
 * video is, and fits it into whatever surface it gets; Picture size and the corner window need it
 * told (see [enhancedVideo]).
 */
internal class VideoView(context: Context, attrs: AttributeSet?) : PlayerView(context, attrs) {
    /** The enhanced video's shape, width to height; 0 when the player tells it itself. */
    var enhancedAspect = 0f
        private set

    /**
     * What's playing while it's being enhanced, or null when it isn't. Frames are then drawn at the
     * video's own size and stretched to the screen like any video, which is also less to draw.
     */
    fun enhancedVideo(format: Format?) {
        val holder = (videoSurfaceView as? SurfaceView)?.holder
        if (format == null) {
            enhancedAspect = 0f
            holder?.setSizeFromLayout()
            return
        }
        if (format.width <= 0 || format.height <= 0) return
        enhancedAspect = format.width * format.pixelWidthHeightRatio / format.height
        holder?.setFixedSize(format.width, format.height)
        onContentAspectRatioChanged(findViewById(androidx.media3.ui.R.id.exo_content_frame), enhancedAspect)
    }

    override fun onContentAspectRatioChanged(contentFrame: AspectRatioFrameLayout?, aspectRatio: Float) =
        super.onContentAspectRatioChanged(contentFrame, if (aspectRatio > 0f) aspectRatio else enhancedAspect)
}
