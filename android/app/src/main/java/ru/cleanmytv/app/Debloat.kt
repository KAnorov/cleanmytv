package ru.cleanmytv.app

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.time.Instant

class Debloat(private val context: Context, private val tv: TvClient) {

    private data class RawList(
        val id: String,
        val title: String,
        val header: List<String>,
        val entries: List<RawEntry>
    )

    private data class RawEntry(
        val pkg: String,
        val note: String,
        val suggested: Boolean,
        val section: String
    )

    private var cachedLists: List<RawList>? = null

    fun plan(probe: Probe): Plan {
        val sets = tv.packageSets()
        val home = tv.homeComponent()
        val homePkg = home?.substringBefore('/')
        val all = loadLists()
        val common = commonality(all)

        val scored = all.map { it to score(it, probe) }.sortedByDescending { it.second }
        val best = scored.firstOrNull { it.second > 0 }?.first
        val brand = if (best == null) brandFallback(all, probe, common) else null
        val chosen: RawList
        val title: String
        val entries: List<DebloatEntry>

        if (best != null) {
            chosen = best
            title = best.title
            entries = best.entries.map { e ->
                DebloatEntry(
                    pkg = e.pkg,
                    note = e.note.ifBlank { common[e.pkg]?.second ?: "" },
                    suggested = e.suggested,
                    section = e.section,
                    state = stateOf(e.pkg, sets),
                    common = common[e.pkg]?.first ?: 0
                )
            }
        } else if (brand != null) {
            chosen = RawList("brand", brand.first, emptyList(), emptyList())
            title = brand.first
            entries = brand.second.map { e ->
                DebloatEntry(
                    pkg = e.pkg,
                    note = e.note,
                    suggested = true,
                    section = e.section,
                    state = stateOf(e.pkg, sets),
                    common = common[e.pkg]?.first ?: 0
                )
            }
        } else {
            chosen = RawList("custom", "Моего TV нет в списке: выберите пакеты вручную", emptyList(), emptyList())
            title = chosen.title
            entries = common.entries
                .filter { it.key in sets.installed }
                .sortedByDescending { it.value.first }
                .map { (pkg, value) ->
                    DebloatEntry(
                        pkg = pkg,
                        note = value.second,
                        suggested = false,
                        section = "Пакеты, которые отключают на других TV",
                        state = stateOf(pkg, sets),
                        common = value.first
                    )
                }
        }

        val record = findRecord(probe).second
        return Plan(
            listId = chosen.id,
            title = title,
            entries = entries,
            homePackage = homePkg,
            record = record,
            fallback = best == null && brand != null
        )
    }

    fun apply(plan: Plan, selected: Set<String>): ApplyResult {
        val probe = tv.probe ?: throw IllegalStateException("Нет подключения к TV")
        val sets = tv.packageSets()
        val warnings = mutableListOf<String>()
        val targets = selected
            .filter { it in sets.enabled }
            .toMutableList()

        val home = tv.homeComponent()
        val homePkg = home?.substringBefore('/')
        if (homePkg != null && homePkg != CLEAN_LAUNCHER && homePkg in targets) {
            targets.remove(homePkg)
            warnings += "Пропущен $homePkg: он владеет Home, а новый лаунчер ещё не установлен."
        }
        if ("com.google.android.tungsten.setupwraith" in targets) {
            targets.remove("com.google.android.tungsten.setupwraith")
            warnings += "Пропущен com.google.android.tungsten.setupwraith: он может отвечать за сохранённую Wi-Fi сеть."
        }

        if (targets.isEmpty()) {
            return ApplyResult(false, "Нечего отключать.", warnings)
        }

        saveRecord(probe, home, targets)

        var done = 0
        for (pkg in targets) {
            try {
                val out = tv.disablePackage(pkg)
                if (out.contains("disabled", ignoreCase = true) || out.isBlank()) done++ else warnings += "$pkg: ${out.take(140)}"
            } catch (e: Throwable) {
                warnings += "$pkg: ${e.message ?: e.javaClass.simpleName}"
            }
        }
        return ApplyResult(
            ok = done > 0,
            summary = "Отключено $done из ${targets.size} пакетов.",
            warnings = warnings
        )
    }

    fun restore(record: RecoveryRecord): ApplyResult {
        val warnings = mutableListOf<String>()
        var enabled = 0
        val restored = mutableSetOf<String>()
        for ((pkg, state) in record.packages) {
            if (state != "enabled") continue
            try {
                tv.enablePackage(pkg)
                enabled++
                restored += pkg
            } catch (e: Throwable) {
                warnings += "$pkg: ${e.message ?: e.javaClass.simpleName}"
            }
        }
        var homeNote = ""
        val home = record.home
        if (home != null && home.matches(TvClient.COMPONENT_RE)) {
            try {
                tv.setHome(home)
                homeNote = " Home: $home."
            } catch (e: Throwable) {
                warnings += "Home: ${e.message ?: e.javaClass.simpleName}"
            }
        }
        val settingsNote = restoreSettings(record.settings, warnings)
        if (restored.isNotEmpty()) {
            val probe = tv.probe
            if (probe != null) {
                persist(probe, record.copy(packages = record.packages - restored))
            }
        }
        return ApplyResult(
            ok = true,
            summary = "Включено обратно: $enabled пакетов.$homeNote$settingsNote",
            warnings = warnings
        )
    }

    /** Что из записи сейчас отключено и что вернулось само — например, после обновления прошивки. */
    fun disabledState(record: RecoveryRecord): DisabledState {
        val sets = tv.packageSets()
        val changed = record.packages.filterValues { it == "enabled" }.keys
        val disabled = changed.filter { it in sets.disabled }.sorted()
        val leftovers = changed.filter { it in sets.enabled }.sorted()
        return DisabledState(disabled = disabled, leftovers = leftovers)
    }

    /** Включает одно приложение обратно. */
    fun restoreOne(pkg: String): ApplyResult {
        tv.enablePackage(pkg)
        val probe = tv.probe
        val record = if (probe != null) findRecord(probe).second else null
        if (probe != null && record != null) {
            persist(probe, record.copy(packages = record.packages - pkg))
        }
        return ApplyResult(true, "Включён обратно: $pkg")
    }

    /** Отключает снова то, что вернулось после обновления прошивки. */
    fun reapply(packages: List<String>): ApplyResult {
        val warnings = mutableListOf<String>()
        val reapplied = mutableListOf<String>()
        for (pkg in packages) {
            if (!pkg.matches(TvClient.PACKAGE_RE)) continue
            try {
                val out = tv.disablePackage(pkg)
                if (out.contains("disabled", ignoreCase = true) || out.isBlank()) {
                    reapplied += pkg
                } else {
                    warnings += "$pkg: ${out.take(140)}"
                }
            } catch (e: Throwable) {
                warnings += "$pkg: ${e.message ?: e.javaClass.simpleName}"
            }
        }
        val probe = tv.probe
        if (probe != null && reapplied.isNotEmpty()) {
            val record = findRecord(probe).second
            if (record != null) {
                val known = record.packages.toMutableMap()
                for (pkg in reapplied) known[pkg] = "enabled"
                persist(probe, record.copy(packages = known))
            }
        }
        val summary = if (packages.isEmpty()) {
            "Нечего возвращать: всё на месте."
        } else {
            "Отключено снова: ${reapplied.size} из ${packages.size}."
        }
        return ApplyResult(reapplied.isNotEmpty() || packages.isEmpty(), summary, warnings)
    }

    /**
     * Запасной вариант для модели, которой нет ни в одном списке: берём только те пакеты,
     * которые отключают во всех найденных списках этого производителя.
     */
    private fun brandFallback(
        lists: List<RawList>,
        probe: Probe,
        common: Map<String, Pair<Int, String>>
    ): Pair<String, List<RawEntry>>? {
        val brand = probe.manufacturer.lowercase().trim()
        if (brand.isBlank() || brand == "unknown") return null
        val brandLists = lists.filter { list ->
            val hay = (list.id + " " + list.title + " " + list.header.joinToString(" ")).lowercase()
            hay.contains(brand)
        }
        if (brandLists.size < 2) return null

        val counts = mutableMapOf<String, Int>()
        for (list in brandLists) {
            for (entry in list.entries) {
                if (!entry.suggested) continue
                counts[entry.pkg] = (counts[entry.pkg] ?: 0) + 1
            }
        }
        val sure = counts.filterValues { it == brandLists.size }.keys
        if (sure.isEmpty()) return null

        val name = probe.manufacturer.trim()
        val section = "Совпадает во всех списках $name"
        val entries = sure.sorted().map { pkg ->
            val note = brandLists.asSequence()
                .flatMap { it.entries.asSequence() }
                .firstOrNull { it.pkg == pkg && it.note.isNotBlank() }?.note
                ?: common[pkg]?.second.orEmpty()
            RawEntry(pkg = pkg, note = note, suggested = true, section = section)
        }
        val title = "Универсальный набор для $name: только то, что отключают во всех " +
            "${brandLists.size} списках бренда"
        return title to entries
    }

    private fun stateOf(pkg: String, sets: PackageSets): String = when {
        pkg !in sets.installed -> "absent"
        pkg in sets.disabled -> "disabled"
        else -> "enabled"
    }

    private fun commonality(lists: List<RawList>): Map<String, Pair<Int, String>> {
        val out = mutableMapOf<String, Pair<Int, String>>()
        for (list in lists) {
            for (entry in list.entries) {
                if (!entry.suggested) continue
                val old = out[entry.pkg]
                val note = if (old == null || old.second.isBlank()) entry.note else old.second
                out[entry.pkg] = ((old?.first ?: 0) + 1) to note
            }
        }
        return out
    }

    private fun loadLists(): List<RawList> {
        cachedLists?.let { return it }
        val ids = context.assets.list("upstream/examples")?.sorted() ?: emptyList()
        val out = mutableListOf<RawList>()
        for (id in ids) {
            val path = "upstream/examples/$id/debloat.txt"
            val text = try {
                context.assets.open(path).bufferedReader(Charsets.UTF_8).use { it.readText() }
            } catch (_: Throwable) {
                continue
            }
            out += parse(id, text)
        }
        cachedLists = out
        return out
    }

    private fun parse(id: String, text: String): RawList {
        val header = mutableListOf<String>()
        val entries = mutableListOf<RawEntry>()
        var section = ""
        var seenPackage = false

        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#")) {
                val body = line.removePrefix("#").trim()
                if (body.isEmpty()) continue
                val pkg = body.substringBefore(' ').substringBefore('\t').trim()
                if (pkg.matches(TvClient.PACKAGE_RE)) {
                    val note = body.substringAfter(pkg).trim().removePrefix("#").trim()
                    entries += RawEntry(pkg, note, false, section)
                    seenPackage = true
                } else {
                    section = body
                    if (!seenPackage) header += body
                }
                continue
            }
            val pkg = line.substringBefore('#').trim()
            if (!pkg.matches(TvClient.PACKAGE_RE)) continue
            val note = line.substringAfter('#', "").trim()
            entries += RawEntry(pkg, note, true, section)
            seenPackage = true
        }

        val title = header.firstOrNull()?.takeIf { it.isNotBlank() } ?: id
        return RawList(id, title, header, entries)
    }

    private fun score(list: RawList, probe: Probe): Int {
        val hay = (list.id + " " + list.title + " " + list.header.joinToString(" ")).lowercase()
        val model = probe.model.lowercase().trim()
        val device = probe.device.lowercase().trim()
        val manufacturer = probe.manufacturer.lowercase().trim()
        var score = 0

        if (model.isNotEmpty() && hay.contains(model)) score += 8
        if (device.isNotEmpty() && hay.contains(device)) score += 5
        if (manufacturer.isNotEmpty() && hay.contains(manufacturer)) score += 2
        if (probe.sdk == 28 && hay.contains("android 9")) score += 2

        // A known family: MiTV-MSSP0 is an Android 9 Xiaomi set without its own list.
        if (manufacturer.contains("xiaomi") && model.startsWith("mitv-mssp")) {
            if (list.id.contains("mitv-mssp3-android9") && probe.sdk <= 28) score += 10
            else if (list.id.contains("mitv-mssp3")) score += 4
        }
        if (list.id.contains("android9") && probe.sdk == 28) score += 1
        return score
    }

    private fun recordFile(probe: Probe): File {
        val safe = probe.host.replace(Regex("[^A-Za-z0-9.-]"), "_")
        return File(context.filesDir, "recovery-$safe.json")
    }

    private fun readRecord(file: File): RecoveryRecord? {
        if (!file.exists()) return null
        return try {
            val json = JSONObject(file.readText())
            val packagesJson = json.optJSONObject("packages") ?: JSONObject()
            val packages = mutableMapOf<String, String>()
            for (key in packagesJson.keys()) packages[key] = packagesJson.optString(key)
            val settingsJson = json.optJSONObject("settings") ?: JSONObject()
            val settings = mutableMapOf<String, String>()
            for (key in settingsJson.keys()) settings[key] = settingsJson.optString(key)
            RecoveryRecord(
                host = json.optString("host"),
                device = json.optString("device"),
                created = json.optString("created"),
                home = json.optString("home").takeIf { it.isNotBlank() && it != "null" },
                packages = packages,
                settings = settings
            )
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Запись восстановления для этого TV. Имя файла — адрес, но если роутер выдал новый,
     * запись ищется по `ro.product.device` и переезжает на новый адрес: иначе после смены
     * IP «Восстановить» не находит, что возвращать.
     */
    private fun findRecord(probe: Probe): Pair<File, RecoveryRecord?> {
        val file = recordFile(probe)
        if (file.exists()) return file to readRecord(file)

        val device = probe.device.trim()
        if (device.isEmpty()) return file to null
        val candidates = context.filesDir.listFiles { entry ->
            entry.isFile && entry.name.startsWith("recovery-") && entry.name.endsWith(".json")
        } ?: return file to null
        for (old in candidates) {
            val record = readRecord(old) ?: continue
            if (record.device.trim() != device) continue
            val moved = record.copy(host = probe.host)
            persist(probe, moved)
            old.delete()
            return file to moved
        }
        return file to null
    }

    private fun saveRecord(probe: Probe, home: String?, targets: List<String>) {
        val found = findRecord(probe)
        val file = found.first
        val old = found.second
        if (old != null && old.device.isNotBlank() && old.device != probe.device) {
            throw IllegalStateException(
                "Запись восстановления на этом телефоне сделана для другого TV (${old.device}). " +
                    "Удалите $file вручную, если это действительно новый TV."
            )
        }
        val sets = tv.packageSets()
        val packages = old?.packages?.toMutableMap() ?: mutableMapOf()
        for (pkg in targets) {
            if (!packages.containsKey(pkg)) packages[pkg] = stateOf(pkg, sets)
        }
        persist(
            probe,
            RecoveryRecord(
                host = probe.host,
                device = probe.device,
                created = old?.created ?: Instant.now().toString(),
                home = old?.home ?: home,
                packages = packages,
                settings = old?.settings?.takeIf { it.isNotEmpty() } ?: settingsSnapshot()
            )
        )
    }

    /** Настройки TV до первой очистки: «Восстановить» вернёт и их, а не только пакеты. */
    private fun settingsSnapshot(): Map<String, String> = SETTINGS_KEYS.associateWith { tv.setting(it) }

    private fun restoreSettings(settings: Map<String, String>, warnings: MutableList<String>): String {
        if (settings.isEmpty()) return ""
        var restored = 0
        for ((key, value) in settings) {
            if (!key.matches(TvClient.SETTING_KEY_RE)) continue
            try {
                val text = value.trim()
                if (text.isEmpty() || text == "null") tv.deleteSetting(key) else tv.putSetting(key, text)
                restored++
            } catch (e: Throwable) {
                warnings += "Настройка $key: ${e.message ?: e.javaClass.simpleName}"
            }
        }
        return if (restored == 0) "" else " Настройки TV возвращены: $restored."
    }

    /** Перезаписывает запись восстановления, чтобы «Восстановить» и «Что отключено» не расходились. */
    private fun persist(probe: Probe, record: RecoveryRecord) {
        val json = JSONObject()
        json.put("host", record.host.ifBlank { probe.host })
        json.put("device", record.device.ifBlank { probe.device })
        json.put("created", record.created)
        json.put("home", record.home ?: "")
        json.put("packages", JSONObject(record.packages as Map<*, *>))
        json.put("settings", JSONObject(record.settings as Map<*, *>))
        recordFile(probe).writeText(json.toString(2))
    }

    private companion object {
        val SETTINGS_KEYS = listOf(
            "private_dns_mode",
            "private_dns_specifier",
            "window_animation_scale",
            "transition_animation_scale",
            "animator_duration_scale"
        )
    }
}
