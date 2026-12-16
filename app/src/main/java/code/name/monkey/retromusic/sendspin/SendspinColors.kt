package code.name.monkey.retromusic.sendspin

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * The color role's `server/state` object, derived from the artwork's palette.
 *
 * The spec's contrast rules (WCAG 2.x, 4.5:1) are enforced here: `background_dark` against white
 * text and `on_dark`; `on_dark` against black text; `background_light` against black text and
 * `on_light`; `on_light` against white text. `primary` and `accent` are passed through.
 */
data class SendspinColorState(
    val primary: Int,
    val accent: Int,
    val backgroundDark: Int,
    val backgroundLight: Int,
    val onDark: Int,
    val onLight: Int,
) {
    fun toJson(timestampUs: Long): JSONObject = JSONObject()
        .put("timestamp", timestampUs)
        .put("primary", rgb(primary))
        .put("accent", rgb(accent))
        .put("background_dark", rgb(backgroundDark))
        .put("background_light", rgb(backgroundLight))
        .put("on_dark", rgb(onDark))
        .put("on_light", rgb(onLight))

    companion object {
        private const val MIN_CONTRAST = 4.5
        private const val WHITE = 0xFFFFFF
        private const val BLACK = 0x000000

        private fun rgb(c: Int) = JSONArray().put((c shr 16) and 0xFF).put((c shr 8) and 0xFF).put(c and 0xFF)

        /**
         * Builds the state from a [primary] (dominant) color and an optional [accent]. Colors are
         * 0xRRGGBB (alpha ignored).
         */
        fun from(primary: Int, accent: Int?): SendspinColorState {
            val p = primary and 0xFFFFFF
            val a = (accent ?: rotateHue(p, 150f)) and 0xFFFFFF
            val (h, s, _) = toHsl(p)
            val bgSat = min(s, 0.6f)

            // Light foreground first; then the dark background is darkened until it clears both.
            val onDark = searchLightness(h, min(s, 0.5f), from = 0.85f, up = true) {
                contrast(it, BLACK) >= MIN_CONTRAST
            }
            val backgroundDark = searchLightness(h, bgSat, from = 0.3f, up = false) {
                contrast(it, WHITE) >= MIN_CONTRAST && contrast(it, onDark) >= MIN_CONTRAST
            }
            val onLight = searchLightness(h, min(s, 0.6f), from = 0.3f, up = false) {
                contrast(it, WHITE) >= MIN_CONTRAST
            }
            val backgroundLight = searchLightness(h, bgSat, from = 0.88f, up = true) {
                contrast(it, BLACK) >= MIN_CONTRAST && contrast(it, onLight) >= MIN_CONTRAST
            }
            return SendspinColorState(p, a, backgroundDark, backgroundLight, onDark, onLight)
        }

        /**
         * Walks lightness from [from] towards white ([up]) or black until [ok]. The extremes
         * always pass the constraints used above, so this terminates with a valid color.
         */
        private fun searchLightness(h: Float, s: Float, from: Float, up: Boolean, ok: (Int) -> Boolean): Int {
            var l = from
            while (true) {
                val c = fromHsl(h, s, l)
                if (ok(c)) return c
                if (up && l >= 1f) return WHITE
                if (!up && l <= 0f) return BLACK
                l = if (up) min(1f, l + 0.01f) else max(0f, l - 0.01f)
            }
        }

        fun luminance(c: Int): Double {
            fun ch(v: Int): Double {
                val x = v / 255.0
                return if (x <= 0.03928) x / 12.92 else ((x + 0.055) / 1.055).pow(2.4)
            }
            return 0.2126 * ch((c shr 16) and 0xFF) + 0.7152 * ch((c shr 8) and 0xFF) + 0.0722 * ch(c and 0xFF)
        }

        fun contrast(a: Int, b: Int): Double {
            val la = luminance(a)
            val lb = luminance(b)
            return (max(la, lb) + 0.05) / (min(la, lb) + 0.05)
        }

        private fun rotateHue(c: Int, degrees: Float): Int {
            val (h, s, l) = toHsl(c)
            return fromHsl((h + degrees) % 360f, max(s, 0.35f), l.coerceIn(0.35f, 0.65f))
        }

        fun toHsl(c: Int): Triple<Float, Float, Float> {
            val r = ((c shr 16) and 0xFF) / 255f
            val g = ((c shr 8) and 0xFF) / 255f
            val b = (c and 0xFF) / 255f
            val mx = max(r, max(g, b))
            val mn = min(r, min(g, b))
            val l = (mx + mn) / 2f
            if (mx == mn) return Triple(0f, 0f, l)
            val d = mx - mn
            val s = if (l > 0.5f) d / (2f - mx - mn) else d / (mx + mn)
            val h = when (mx) {
                r -> ((g - b) / d + (if (g < b) 6f else 0f))
                g -> ((b - r) / d + 2f)
                else -> ((r - g) / d + 4f)
            } * 60f
            return Triple(h, s, l)
        }

        fun fromHsl(h: Float, s: Float, l: Float): Int {
            val c = (1f - abs(2f * l - 1f)) * s
            val x = c * (1f - abs((h / 60f) % 2f - 1f))
            val m = l - c / 2f
            val (r, g, b) = when {
                h < 60f -> Triple(c, x, 0f)
                h < 120f -> Triple(x, c, 0f)
                h < 180f -> Triple(0f, c, x)
                h < 240f -> Triple(0f, x, c)
                h < 300f -> Triple(x, 0f, c)
                else -> Triple(c, 0f, x)
            }
            fun v(f: Float) = ((f + m) * 255f).toInt().coerceIn(0, 255)
            return (v(r) shl 16) or (v(g) shl 8) or v(b)
        }
    }
}
