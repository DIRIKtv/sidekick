package com.diriktv.sidekick.data

import com.diriktv.sidekick.R

/**
 * ☰ → Image enhancement: how much livelier than the original the full-screen player shows its
 * picture. All three amounts are 0 for no change (see ImageEnhance for what they do).
 */
enum class ImageMode(val key: String, val label: Int, val about: Int, val contrast: Float, val saturation: Float, val sharpness: Float) {
    OFF("off", R.string.off, R.string.image_off_about, 0f, 0f, 0f),
    NATURAL("natural", R.string.image_natural, R.string.image_natural_about, 0.10f, 0.10f, 0.6f),
    VIVID("vivid", R.string.image_vivid, R.string.image_vivid_about, 0.18f, 0.28f, 0.8f);

    companion object {
        fun of(key: String?) = entries.firstOrNull { it.key == key } ?: OFF
    }
}
