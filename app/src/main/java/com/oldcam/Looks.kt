package com.oldcam

/** The VHS look. Visual numbers are in "480-line" units so they look the same at any output size. */
class Look(
    val photoW: Int, val photoH: Int, // photo size (landscape numbers)
    val jpegQuality: Int,
    val lumaBlur: Float = 0f,
    val chromaBlur: Float = 0f,
    val chromaShift: Float = 0f,
    val sharpen: Float = 0f,
    val sat: Float = 1f,
    val contrast: Float = 1f,
    val bright: Float = 0f,
    val lift: Float = 0f,
    val fade: Float = 0f,
    val tint: FloatArray = floatArrayOf(1f, 1f, 1f),
    val noise: Float = 0f,
    val chromaNoise: Float = 0f,
    val grain: Float = 0f,
    val scan: Float = 0f,
    val vignette: Float = 0f,
    val jitter: Float = 0f,
    val tracking: Float = 0f,
    val weave: Float = 0f,
    val dust: Float = 0f,
    val flicker: Float = 0f,
    val leak: Float = 0f,
    val bloom: Float = 0f,
    val fringe: Float = 0f,
    val round: Float = 0f,
)

object Looks {
    // Late-80s / early-90s VHS-C camcorder: soft luma, smeared colour, tape noise, head-switch band.
    val VHS = Look(
        photoW = 1600, photoH = 1200, jpegQuality = 88,
        lumaBlur = 1.6f, chromaBlur = 4.5f, chromaShift = 2.2f, sharpen = 0.6f,
        sat = 1.18f, contrast = 1.08f, bright = 0.02f, lift = 0.045f,
        tint = floatArrayOf(1.03f, 1.0f, 0.96f),
        noise = 0.06f, chromaNoise = 0.05f, scan = 0.10f, vignette = 0.25f,
        jitter = 1.0f, tracking = 1.0f, bloom = 0.35f,
    )
}
