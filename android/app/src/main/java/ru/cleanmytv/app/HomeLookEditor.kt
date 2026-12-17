package ru.cleanmytv.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import java.io.ByteArrayOutputStream

/**
 * Вид главного экрана CleanMyTV Home: чтение, сохранение и обои. Всё идёт через
 * ConfigProvider лаунчера, поэтому телефон и TV ничего не пишут в общие папки.
 */
class HomeLookEditor(private val tv: TvClient, private val context: Context) {

    fun read(): HomeLook = HomeLauncher.look(tv)

    fun save(look: HomeLook): ApplyResult = HomeLauncher.save(tv, look)

    fun setWallpaper(uri: Uri): ApplyResult {
        val bytes = prepareWallpaper(uri)
        HomeLauncher.setWallpaper(tv, bytes)
        return ApplyResult(true, "Обои обновлены — главный экран уже с ними.")
    }

    fun clearWallpaper(): ApplyResult {
        HomeLauncher.removeWallpaper(tv)
        return ApplyResult(true, "Обои убраны, фон снова однотонный.")
    }

    fun reset(): ApplyResult = HomeLauncher.reset(tv)

    /** Картинка из галереи: обрезаем под 16:9 и жмём, чтобы передача по ADB была быстрой. */
    private fun prepareWallpaper(uri: Uri): ByteArray {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, bounds)
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw IllegalStateException("Не удалось прочитать картинку.")
        }
        var sample = 1
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        val target = maxOf(WALL_W, WALL_H)
        while (longest / (sample * 2) >= target) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val source = context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, opts)
        } ?: throw IllegalStateException("Не удалось прочитать картинку.")

        val ratio = maxOf(WALL_W / source.width.toFloat(), WALL_H / source.height.toFloat())
        val width = (source.width * ratio).toInt().coerceAtLeast(WALL_W)
        val height = (source.height * ratio).toInt().coerceAtLeast(WALL_H)
        val scaled = Bitmap.createScaledBitmap(source, width, height, true)
        if (scaled !== source) source.recycle()
        val cropped = Bitmap.createBitmap(scaled, (width - WALL_W) / 2, (height - WALL_H) / 2, WALL_W, WALL_H)
        if (cropped !== scaled) scaled.recycle()

        val out = ByteArrayOutputStream()
        cropped.compress(Bitmap.CompressFormat.JPEG, 86, out)
        cropped.recycle()
        return out.toByteArray()
    }

    private companion object {
        private const val WALL_W = 1920
        private const val WALL_H = 1080
    }
}

private val KNOWN_APPS = mapOf(
    "com.netflix.ninja" to "Netflix",
    "com.google.android.youtube.tv" to "YouTube",
    "com.google.android.youtube.tvkids" to "YouTube Kids",
    "com.google.android.youtube.tvmusic" to "YouTube Music",
    "com.amazon.amazonvideo.livingroom" to "Prime Video",
    "com.disney.disneyplus" to "Disney+",
    "com.spotify.tv.android" to "Spotify",
    "com.plexapp.android" to "Plex",
    "org.jellyfin.androidtv" to "Jellyfin",
    "org.xbmc.kodi" to "Kodi",
    "com.apple.atve.androidtv.appletv" to "Apple TV",
    "com.wbd.stream" to "Max",
    "com.hbo.hbonow" to "HBO Max",
    "com.hulu.livingroomplus" to "Hulu",
    "tv.twitch.android.app" to "Twitch",
    "com.google.android.videos" to "Google TV",
    "com.google.android.apps.youtube.unplugged" to "YouTube TV",
    "com.android.vending" to "Play Store",
    "com.android.tv.settings" to "Настройки",
    "com.google.android.tvlauncher" to "Штатный лаунчер",
    "com.google.android.apps.tv.launcherx" to "Google TV Home",
    "com.mediatek.wwtv.tvcenter" to "Live TV",
    "com.sony.dtv.tvlin" to "Live TV",
    "com.stremio.one" to "Stremio",
    "com.peacocktv.peacockandroid" to "Peacock",
    "com.cbs.ott" to "Paramount+",
    "com.crunchyroll.crunchyroid" to "Crunchyroll",
    "com.bbc.iplayer.tv" to "BBC iPlayer",
    "tv.pluto.android" to "Pluto TV",
    "com.tubitv" to "Tubi",
    "com.android.chrome" to "Chrome",
    "com.amazon.music.tv" to "Amazon Music",
    "com.apple.android.music" to "Apple Music",
    "com.teamsmart.videomanager.tv" to "SmartTube",
    "com.liskovsoft.smarttubetv.beta" to "SmartTube",
    "org.videolan.vlc" to "VLC",
    "com.mxtech.videoplayer.ad" to "MX Player",
    "ru.kinopoisk" to "Кинопоиск",
    "ru.ivi.client" to "Иви",
    "ru.wink" to "Wink",
    "ru.more.play" to "More.tv",
    "com.google.android.play.games" to "Play Игры"
)

private val GENERIC_WORDS = setOf(
    "com", "org", "net", "tv", "android", "app", "apps", "androidtv", "atv",
    "in", "co", "www", "livingroom", "ott", "mobile"
)

/** Имя для плитки: известные приложения по-человечески, остальные — из имени пакета. */
fun labelFor(pkg: String): String {
    KNOWN_APPS[pkg]?.let { return it }
    val parts = pkg.split('.').filter { it.lowercase() !in GENERIC_WORDS }
    val word = parts.getOrNull(if (parts.size > 1) 1 else 0) ?: pkg.substringAfterLast('.')
    return word
        .replace('_', ' ')
        .replace('-', ' ')
        .replace(Regex("([a-z])([A-Z])"), "$1 $2")
        .split(' ')
        .filter { it.isNotBlank() }
        .joinToString(" ") { piece -> piece.replaceFirstChar { it.uppercase() } }
}
