package ru.cleanmytv.app

/**
 * CleanMyTV Home — лаунчер из upstream (папка home/). Его ставит приложение и он же
 * хранит вид главного экрана.
 */
const val CLEAN_LAUNCHER = "io.github.wingedpanther.cleanmytv.home"
const val CLEAN_HOME = "$CLEAN_LAUNCHER/.MainActivity"

/** Лаунчер CleanYourTV, который ставили версии 0.1–0.4: его убираем с TV при установке. */
const val OLD_LAUNCHER = "com.gathin.tvhome"

data class Probe(
    val host: String,
    val manufacturer: String,
    val model: String,
    val device: String,
    val release: String,
    val sdk: Int,
    val build: String,
    val adbSecure: String
)

data class PackageSets(
    val installed: Set<String>,
    val disabled: Set<String>
) {
    val enabled: Set<String> get() = installed - disabled
}

data class DebloatEntry(
    val pkg: String,
    val note: String,
    val suggested: Boolean,
    val section: String,
    val state: String,
    val common: Int = 0
)

data class DebloatList(
    val id: String,
    val title: String,
    val header: List<String>,
    val entries: List<DebloatEntry>,
    val score: Int
)

data class RecoveryRecord(
    val host: String,
    val device: String,
    val created: String,
    val home: String?,
    val packages: Map<String, String>,
    /** Глобальные настройки TV до первой очистки: Private DNS и скорость анимаций. */
    val settings: Map<String, String> = emptyMap()
)

data class Plan(
    val listId: String,
    val title: String,
    val entries: List<DebloatEntry>,
    val homePackage: String?,
    val record: RecoveryRecord?,
    val fallback: Boolean = false
) {
    val suggestedInstalled: List<DebloatEntry>
        get() = entries.filter { it.suggested && it.state == "enabled" }

    /** Только рекомендованные к отключению, сгруппированные по разделам списка. */
    val suggestedBySection: Map<String, List<DebloatEntry>>
        get() = entries.filter { it.suggested }.groupBy { it.section.ifBlank { "Общее" } }

    /** «Что не трогаем»: пакеты, которые в списке помечены как безопасные для TV. */
    val kept: List<DebloatEntry>
        get() = entries.filter { !it.suggested && it.state != "absent" }
}

data class LauncherStatus(
    val installed: Boolean,
    val versionName: String?,
    val isHome: Boolean,
    val homeComponent: String?,
    val stockLauncher: String?,
    val enabledStock: List<String> = emptyList(),
    val bundledVersion: String = "1.13.75",
    /** На TV остался старый лаунчер CleanYourTV, который ставили версии 0.1–0.4. */
    val legacy: Boolean = false,
    /** Home уже насоздавал свои настройки; null — если прочитать их не удалось. */
    val configured: Boolean? = null
) {
    val pinned: Boolean get() = isHome && enabledStock.isEmpty()
}

data class ApplyResult(
    val ok: Boolean,
    val summary: String,
    val warnings: List<String> = emptyList()
)

/** Что сейчас отключено по записи восстановления и что вернулось после обновления прошивки. */
data class DisabledState(
    val disabled: List<String>,
    val leftovers: List<String>
)
