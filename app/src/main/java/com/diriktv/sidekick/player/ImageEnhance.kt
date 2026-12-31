package com.diriktv.sidekick.player

import android.content.Context
import android.opengl.GLES20
import androidx.media3.common.Effect
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import com.diriktv.sidekick.data.ImageMode

/**
 * The picture's contrast, colour and sharpness for an [ImageMode], in one pass over each frame: a
 * pass for each, as Media3's own effects would take, is a lot to ask of a cheap TV box at 1080p60.
 */
internal class ImageEnhance(private val mode: ImageMode) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean) = ImageShader(mode, useHdr)

    companion object {
        fun effects(mode: ImageMode): List<Effect> = listOf(ImageEnhance(mode))
    }
}

internal class ImageShader(mode: ImageMode, useHdr: Boolean) : BaseGlShaderProgram(useHdr, 1) {
    private val program = try {
        GlProgram(VERTEX, FRAGMENT)
    } catch (e: GlUtil.GlException) {
        throw VideoFrameProcessingException(e)
    }

    init {
        program.setBufferAttribute("aPosition", GlUtil.getNormalizedCoordinateBounds(), GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
        program.setFloatUniform("uContrast", mode.contrast)
        program.setFloatUniform("uSaturation", mode.saturation)
        program.setFloatUniform("uSharpness", mode.sharpness)
    }

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        program.setFloatsUniform("uTexel", floatArrayOf(1f / inputWidth, 1f / inputHeight))
        return Size(inputWidth, inputHeight)
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            program.use()
            program.setSamplerTexIdUniform("uFrame", inputTexId, 0)
            program.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GlUtil.checkGlError()
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e, presentationTimeUs)
        }
    }

    override fun release() {
        super.release()
        try {
            program.delete()
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e)
        }
    }

    private companion object {
        // The neighbours' positions are worked out here, where there are only four corners to do.
        const val VERTEX = """
            attribute vec4 aPosition;
            uniform vec2 uTexel;
            varying vec2 vMid;
            varying vec2 vUp;
            varying vec2 vDown;
            varying vec2 vLeft;
            varying vec2 vRight;
            void main() {
                gl_Position = aPosition;
                vMid = aPosition.xy * 0.5 + 0.5;
                vUp = vMid + vec2(0.0, uTexel.y);
                vDown = vMid - vec2(0.0, uTexel.y);
                vLeft = vMid - vec2(uTexel.x, 0.0);
                vRight = vMid + vec2(uTexel.x, 0.0);
            }"""

        /*
         * Sharpness: brightness moves away from its neighbours' average, but never past the
         * brightest or darkest of them, so edges get no halos; differences as small as compression
         * leaves behind are let be.
         * Contrast: an S-curve that keeps black and white where they are, so nothing is clipped,
         * and that darkens shadows only a little: many games are dark enough already.
         * Colour: what's already strong gets less of it, which spares skin.
         */
        const val FRAGMENT = """
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            precision highp float;
            #else
            precision mediump float;
            #endif
            uniform sampler2D uFrame;
            uniform float uContrast;
            uniform float uSaturation;
            uniform float uSharpness;
            varying vec2 vMid;
            varying vec2 vUp;
            varying vec2 vDown;
            varying vec2 vLeft;
            varying vec2 vRight;
            const vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);
            void main() {
                vec4 mid = texture2D(uFrame, vMid);
                float m = dot(mid.rgb, LUMA);
                float u = dot(texture2D(uFrame, vUp).rgb, LUMA);
                float d = dot(texture2D(uFrame, vDown).rgb, LUMA);
                float l = dot(texture2D(uFrame, vLeft).rgb, LUMA);
                float r = dot(texture2D(uFrame, vRight).rgb, LUMA);
                float edge = m - (u + d + l + r) * 0.25;
                edge *= smoothstep(0.004, 0.03, abs(edge));
                float low = min(m, min(min(u, d), min(l, r)));
                float high = max(m, max(max(u, d), max(l, r)));
                vec3 c = mid.rgb + clamp(m + edge * uSharpness * 2.0, low, high) - m;
                c = clamp(c, 0.0, 1.0);
                c += uContrast * 4.0 * c * (1.0 - c) * (c - 0.25);
                float grey = dot(c, LUMA);
                float strength = max(c.r, max(c.g, c.b)) - min(c.r, min(c.g, c.b));
                c = mix(vec3(grey), c, 1.0 + uSaturation * (1.0 - strength));
                gl_FragColor = vec4(clamp(c, 0.0, 1.0), mid.a);
            }"""
    }
}
