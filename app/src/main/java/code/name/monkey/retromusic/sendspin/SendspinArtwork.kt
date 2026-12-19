package code.name.monkey.retromusic.sendspin

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.Log
import android.util.LruCache
import androidx.palette.graphics.Palette
import code.name.monkey.appthemehelper.ThemeStore
import code.name.monkey.retromusic.glide.RetroGlideExtension
import code.name.monkey.retromusic.glide.artistimage.SpotifyArtistImage
import code.name.monkey.retromusic.model.Song
import code.name.monkey.retromusic.repository.ArtistRepository
import code.name.monkey.retromusic.spotify.SpotifyArtwork
import code.name.monkey.retromusic.spotify.SpotifyIds
import com.bumptech.glide.Glide
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/** The track whose artwork (album, artist) and colors the speakers should show. */
class SendspinArtworkSource(val song: Song) {
    /** Changes when the images would change. */
    val key: String = "${song.id}|${song.albumId}|${song.artistId}|${song.data}"

    override fun equals(other: Any?) = other is SendspinArtworkSource && other.key == key
    override fun hashCode() = key.hashCode()

    override fun toString(): String = "SendspinArtworkSource(song=${song.title}, key=$key)"
}

/**
 * Renders artwork for the artwork role and colors for the color role, through the app's Glide
 * models (MediaStore/embedded covers, Spotify images, artist images per the user's settings).
 *
 * Images are scaled to fit the channel's exact size, never cropped, and padded with black, as
 * the spec requires. Blocking: call from an IO thread.
 */
class SendspinArtwork(context: Context, private val artists: ArtistRepository) {
    private val appContext = context.applicationContext
    private val cache = LruCache<String, ByteArray>(CACHE_ENTRIES)
    private val colorCache = LruCache<String, SendspinColorState>(CACHE_ENTRIES)

    /** The encoded image for [channel], or an empty array when there is none (clears it). */
    fun image(source: SendspinArtworkSource, channel: ArtworkChannel): ByteArray {
        if (!channel.streamed) return ByteArray(0)
        val cacheKey = "${source.key}|${channel.source}|${channel.format}|${channel.width}x${channel.height}"
        cache.get(cacheKey)?.let { return it }
        Log.d(TAG, "Rendering artwork: source=${channel.source}, size=${channel.width}x${channel.height}")
        val model = (if (channel.source == "artist") artistModel(source.song) else albumModel(source.song))
            ?: return ByteArray(0)
        val bitmap = load(model, channel.width, channel.height) ?: return ByteArray(0)
        val bytes = encode(fit(bitmap, channel.width, channel.height), channel.format)
        cache.put(cacheKey, bytes)
        return bytes
    }

    /** Colors from the album art's palette, or from the app's accent color without art. */
    fun colors(source: SendspinArtworkSource): SendspinColorState {
        colorCache.get(source.key)?.let { return it }
        Log.d(TAG, "Extracting colors for ${source.song.title}")
        val bitmap = albumModel(source.song)?.let { load(it, PALETTE_SIZE, PALETTE_SIZE) }
        val state = if (bitmap != null) {
            val palette = Palette.from(bitmap).generate()
            val dominant = palette.dominantSwatch?.rgb ?: palette.mutedSwatch?.rgb
            val accent = (palette.vibrantSwatch ?: palette.lightVibrantSwatch ?: palette.darkVibrantSwatch)
                ?.rgb?.takeIf { it != dominant }
            SendspinColorState.from(dominant ?: ThemeStore.accentColor(appContext), accent)
        } else {
            SendspinColorState.from(ThemeStore.accentColor(appContext), null)
        }
        colorCache.put(source.key, state)
        return state
    }

    private fun albumModel(song: Song): Any? = runCatching { RetroGlideExtension.getSongModel(song) }.getOrNull()

    private fun artistModel(song: Song): Any? = runCatching {
        if (SpotifyIds.isSpotifyUri(song.data)) {
            SpotifyArtwork.artistUrl(song.artistId) ?: SpotifyArtistImage(song.artistId, song.albumId)
        } else {
            RetroGlideExtension.getArtistModel(artists.artist(song.artistId))
        }
    }.getOrNull()

    private fun load(model: Any, width: Int, height: Int): Bitmap? = try {
        Glide.with(appContext).asBitmap().load(model).fitCenter()
            .submit(width, height).get(LOAD_TIMEOUT_S, TimeUnit.SECONDS)
    } catch (e: Exception) {
        // No art for this track (or it couldn't be loaded): the channel gets cleared.
        Log.d(TAG, "No artwork found for model: $model, error: ${e.message}")
        null
    }

    private fun fit(source: Bitmap, width: Int, height: Int): Bitmap {
        if (source.width == width && source.height == height) return source
        val out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.BLACK)
        val scale = minOf(width / source.width.toFloat(), height / source.height.toFloat())
        val w = source.width * scale
        val h = source.height * scale
        val left = (width - w) / 2f
        val top = (height - h) / 2f
        canvas.drawBitmap(source, null, android.graphics.RectF(left, top, left + w, top + h),
            Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        return out
    }

    private fun encode(bitmap: Bitmap, format: String): ByteArray {
        val out = ByteArrayOutputStream()
        if (format == "png") {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        } else {
            // JPEG has no alpha: flatten onto black first (fit() already did for padded images).
            val opaque = if (bitmap.hasAlpha()) Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.RGB_565).also {
                Canvas(it).apply { drawColor(Color.BLACK); drawBitmap(bitmap, 0f, 0f, null) }
            } else bitmap
            opaque.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
        }
        return out.toByteArray()
    }

    private companion object {
        const val TAG = "SendspinArtwork"
        const val CACHE_ENTRIES = 12
        const val PALETTE_SIZE = 128
        const val JPEG_QUALITY = 88
        const val LOAD_TIMEOUT_S = 20L
    }
}
