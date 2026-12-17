package ru.cleanmytv.app

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** Приложение на телевизоре, которое лаунчер показывает плиткой. */
data class TvApp(val pkg: String, val label: String, val tv: Boolean)

/**
 * Вид главного экрана CleanMyTV Home. Лаунчер держит настройки в своём приватном хранилище,
 * поэтому ничего не теряется после перезагрузки и не требует записи на /sdcard.
 */
data class HomeLook(
    val configured: Boolean,
    val wallpaper: Boolean,
    val layout: String,
    val columns: Int,
    val dockSize: Int,
    val tileShape: String,
    val iconStyle: String,
    val accent: String,
    val background: String,
    val wallpaperDim: Int,
    val showNames: Boolean,
    val hidden: List<String>,
    val apps: List<TvApp>
) {
    val tvApps: List<TvApp> get() = apps.filter { it.tv }
    val phoneApps: List<TvApp> get() = apps.filter { !it.tv }
    val hiddenSet: Set<String> get() = hidden.toSet()

    fun withHidden(pkg: String, visible: Boolean): HomeLook =
        copy(hidden = if (visible) hidden - pkg else (hidden + pkg).distinct())
}

/**
 * Настройки CleanMyTV Home по ADB: его ConfigProvider отвечает на `content call`
 * (`content://io.github.wingedpanther.cleanmytv.home.config`). Доступ к провайдеру есть
 * только у shell (ADB), поэтому другой программе на TV вид не изменить.
 */
object HomeLauncher {

    const val PACKAGE = CLEAN_LAUNCHER
    const val MAIN = CLEAN_HOME
    const val VERSION = "1.13.75"

    private const val URI = "content://$PACKAGE.config"
    private const val MAX_WALLPAPER = 4 * 1024 * 1024
    private const val PIECE = 48 * 1024
    private val BASE64_RE = Regex("^[A-Za-z0-9+/=]*$")
    private val HEX_RE = Regex("^#[0-9A-Fa-f]{6}$")

    // Значения по умолчанию — те же, что у Home, пока он только установлен.
    const val LAYOUT = "shelf"
    const val COLUMNS = 6
    const val DOCK_SIZE = 5
    const val TILE_SHAPE = "wide"
    const val ICON_STYLE = "banner"
    const val ACCENT = "#4CAF50"
    const val BACKGROUND = "#1C2A1F"
    const val WALLPAPER_DIM = 35

    val layouts = listOf(
        "shelf" to "Полка",
        "split" to "Две колонки",
        "rail" to "Рейл",
        "bau" to "Баухаус",
        "glass" to "Стекло",
        "teletext" to "Телетекст",
        "carousel" to "Карусель",
        "fan" to "Веер",
        "grid" to "Сетка"
    )

    val tileShapes = listOf(
        "wide" to "Широкие",
        "square" to "Квадратные",
        "squircle" to "Скруглённые",
        "round" to "Круглые"
    )

    val iconStyles = listOf(
        "banner" to "Баннеры",
        "colour" to "Цветные значки",
        "mono" to "Одноцветные",
        "duo" to "Двухцветные"
    )

    val accents = listOf(
        "#4CAF50" to "Зелёный",
        "#2196F3" to "Синий",
        "#FF5722" to "Оранжевый",
        "#E91E63" to "Розовый",
        "#9C27B0" to "Фиолетовый",
        "#FFC107" to "Янтарный"
    )

    val backgrounds = listOf(
        "#1C2A1F" to "Тёмно-зелёный",
        "#101418" to "Графит",
        "#1A1033" to "Ночной",
        "#2B2B2B" to "Серый",
        "#0B1F33" to "Морской",
        "#000000" to "Чёрный"
    )

    /** Настройки с TV или null, если лаунчера на TV нет. */
    fun config(tv: TvClient): JSONObject? {
        val out = call(tv, "get")
        if (noProvider(out)) return null
        val raw = value(out, "config")
            ?: throw IllegalStateException("CleanMyTV Home не ответил настройками: ${out.trim().take(200)}")
        return JSONObject(raw)
    }

    /** Приложения, которые лаунчер может показать, с именами, которые даёт TV. */
    fun apps(tv: TvClient): List<TvApp> {
        val out = call(tv, "apps")
        if (noProvider(out)) return emptyList()
        val raw = value(out, "apps") ?: return emptyList()
        val list = JSONArray(raw)
        val result = mutableListOf<TvApp>()
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            val pkg = item.optString("pkg")
            if (!pkg.matches(TvClient.PACKAGE_RE)) continue
            val label = item.optString("label").trim().ifBlank { pkg }.take(60)
            result += TvApp(pkg, label, item.optBoolean("tv"))
        }
        return result
    }

    fun look(tv: TvClient): HomeLook {
        val cfg = config(tv) ?: throw IllegalStateException(
            "CleanMyTV Home не установлен на TV. Установите его: «Ещё» → «Лаунчер»."
        )
        return look(cfg, apps(tv))
    }

    fun look(cfg: JSONObject, apps: List<TvApp>): HomeLook = HomeLook(
        configured = cfg.optBoolean("configured", true),
        wallpaper = cfg.optBoolean("has_wallpaper", false),
        layout = pick(cfg.optString("layout", LAYOUT), layouts, LAYOUT),
        columns = cfg.optInt("columns", COLUMNS).coerceIn(3, 8),
        dockSize = cfg.optInt("dock_size", DOCK_SIZE).coerceIn(0, 8),
        tileShape = pick(cfg.optString("tile_shape", TILE_SHAPE), tileShapes, TILE_SHAPE),
        iconStyle = pick(cfg.optString("icon_style", ICON_STYLE), iconStyles, ICON_STYLE),
        accent = colour(cfg.optString("accent", ACCENT), ACCENT),
        background = colour(cfg.optString("background", BACKGROUND), BACKGROUND),
        wallpaperDim = cfg.optInt("wallpaper_dim", WALLPAPER_DIM).coerceIn(0, 80),
        showNames = cfg.optBoolean("show_names", true),
        hidden = cfg.optJSONArray("hidden").asStringList(),
        apps = apps
    )

    /** Отправляет вид на TV: лаунчер применяет его сразу. */
    fun save(tv: TvClient, look: HomeLook): ApplyResult {
        save(tv, change(look))
        restart(tv)
        return ApplyResult(true, "Вид отправлен на TV. Главный экран перезапущен.")
    }

    fun save(tv: TvClient, change: JSONObject): JSONObject {
        val arg = Base64.encodeToString(change.toString().toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val out = call(tv, "set64", arg)
        val raw = value(out, "config")
            ?: throw IllegalStateException("TV не подтвердил новые настройки: ${out.trim().take(200)}")
        return JSONObject(raw)
    }

    private fun change(look: HomeLook): JSONObject = JSONObject()
        .put("layout", pick(look.layout, layouts, LAYOUT))
        .put("columns", look.columns.coerceIn(3, 8))
        .put("dock_size", look.dockSize.coerceIn(0, 8))
        .put("tile_shape", pick(look.tileShape, tileShapes, TILE_SHAPE))
        .put("icon_style", pick(look.iconStyle, iconStyles, ICON_STYLE))
        .put("accent", colour(look.accent, ACCENT))
        .put("background", colour(look.background, BACKGROUND))
        .put("wallpaper_dim", look.wallpaperDim.coerceIn(0, 80))
        .put("show_names", look.showNames)
        .put("hidden", JSONArray(look.hidden))

    /** Обои: лаунчер принимает JPEG до 4 МБ кусками base64 и сверяет MD5. */
    fun setWallpaper(tv: TvClient, bytes: ByteArray) {
        require(bytes.size <= MAX_WALLPAPER) { "Картинка больше 4 МБ — лаунчер такую не примет." }
        require(bytes.size > 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) {
            "Лаунчер принимает обои только в JPEG."
        }
        call(tv, "wallpaper_begin")
        var index = 0
        while (index < bytes.size) {
            val end = minOf(index + PIECE, bytes.size)
            val piece = Base64.encodeToString(bytes.copyOfRange(index, end), Base64.NO_WRAP)
            call(tv, "wallpaper_chunk", piece)
            index = end
        }
        call(tv, "wallpaper_end", md5(bytes))
    }

    fun removeWallpaper(tv: TvClient) {
        call(tv, "wallpaper_remove")
    }

    /** Встроенный вид: раскладка «Полка», 6 плиток в ряду, док на 5 мест, без скрытых плиток. */
    fun reset(tv: TvClient): ApplyResult {
        val change = JSONObject()
            .put("layout", LAYOUT)
            .put("columns", COLUMNS)
            .put("dock_size", DOCK_SIZE)
            .put("tile_shape", TILE_SHAPE)
            .put("icon_style", ICON_STYLE)
            .put("accent", ACCENT)
            .put("background", BACKGROUND)
            .put("wallpaper_dim", WALLPAPER_DIM)
            .put("show_names", true)
            .put("hidden", JSONArray())
        save(tv, change)
        restart(tv)
        return ApplyResult(true, "Вид сброшен к встроенному: «Полка», 6 плиток в ряду, док на 5 мест.")
    }

    /**
     * Перезапускает Home, чтобы он перечитал настройки. force-stop снимает службу
     * доступности (кнопки пульта и блокировку), поэтому включённые службы возвращаются на место.
     */
    fun restart(tv: TvClient) {
        val cmd = "a=\$(settings get secure enabled_accessibility_services); " +
            "am force-stop $PACKAGE; " +
            "am start -n $MAIN >/dev/null; " +
            "case \"\$a\" in *$PACKAGE*) sleep 1; " +
            "settings put secure enabled_accessibility_services ''; " +
            "settings put secure enabled_accessibility_services \"\$a\"; " +
            "settings put secure accessibility_enabled 1 ;; esac"
        runCatching { tv.shell(cmd) }
    }

    private fun call(tv: TvClient, method: String, arg: String? = null): String {
        require(arg == null || arg.matches(BASE64_RE)) { "Внутренняя ошибка: аргумент должен быть base64." }
        val suffix = if (arg == null) "" else " --arg $arg"
        return tv.shell("content call --uri $URI --method $method$suffix")
    }

    private fun noProvider(out: String): Boolean =
        out.contains("Could not find provider") ||
            out.contains("No content provider") ||
            out.contains("Unknown URI")

    /**
     * Значение из ответа `content call`: платформа печатает Bundle как
     * `Result: Bundle[{config={...}, has_wallpaper=true}]`. JSON берём целиком, со скобками.
     */
    private fun value(out: String, key: String): String? {
        val at = out.indexOf("$key=")
        if (at < 0) return null
        val start = at + key.length + 1
        if (start >= out.length) return null
        return when (out[start]) {
            '{' -> balanced(out, start, '{', '}')
            '[' -> balanced(out, start, '[', ']')
            else -> out.substring(start).substringBefore(',').substringBefore('}').substringBefore(']').trim()
        }
    }

    private fun balanced(out: String, at: Int, open: Char, close: Char): String? {
        var depth = 0
        var quoted = false
        var escaped = false
        for (i in at until out.length) {
            val c = out[i]
            if (quoted) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> quoted = false
                }
                continue
            }
            when (c) {
                '"' -> quoted = true
                open -> depth++
                close -> {
                    depth--
                    if (depth == 0) return out.substring(at, i + 1)
                }
            }
        }
        return null
    }

    private fun pick(value: String, options: List<Pair<String, String>>, fallback: String): String =
        if (options.any { it.first == value }) value else fallback

    private fun colour(value: String, fallback: String): String =
        if (HEX_RE.matches(value)) value.uppercase() else fallback

    private fun md5(bytes: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it) }
}

private fun JSONArray?.asStringList(): List<String> {
    if (this == null) return emptyList()
    val out = mutableListOf<String>()
    for (i in 0 until length()) {
        val value = optString(i)
        if (value.isNotBlank()) out += value
    }
    return out
}
