package ru.cleanmytv.app

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * Установка и передача Home лаунчеру CleanMyTV Home. Порядок тот же, что у настольной
 * версии: поставить, выдать разрешения, запустить, отключить штатные лаунчеры и проверить,
 * что Home действительно переключился. Если не переключился — вернуть штатный.
 */
object LauncherOps {

    /** Штатные лаунчеры, которые может открыть система: их и отключаем. */
    private val DISABLE_STOCK = setOf(
        "com.mitv.tvhome.atv",
        "com.mitv.tvhome",
        "com.google.android.tvlauncher",
        "com.google.android.apps.tv.launcherx"
    )

    private val STOCK_ORDER = listOf(
        "com.mitv.tvhome.atv",
        "com.mitv.tvhome",
        "com.google.android.tvlauncher",
        "com.google.android.apps.tv.launcherx",
        "com.tcl.tvlauncher",
        "com.tcl.tv",
        "com.mediatek.tvlauncher",
        "com.philips.tvlauncher",
        "com.sony.dtv.launcher",
        "com.google.android.leanbacklauncher"
    )

    fun status(tv: TvClient): LauncherStatus {
        val sets = tv.packageSets()
        val installed = CLEAN_LAUNCHER in sets.installed
        val home = tv.homeComponent()
        val cfg = if (installed) runCatching { HomeLauncher.config(tv) }.getOrNull() else null
        return LauncherStatus(
            installed = installed,
            versionName = if (installed) tv.versionOf(CLEAN_LAUNCHER) else null,
            isHome = home?.startsWith("$CLEAN_LAUNCHER/") == true,
            homeComponent = home,
            stockLauncher = STOCK_ORDER.firstOrNull { it in sets.installed },
            enabledStock = DISABLE_STOCK.filter { it in sets.enabled }.sorted(),
            legacy = OLD_LAUNCHER in sets.installed,
            configured = cfg?.optBoolean("configured")
        )
    }

    /** Ставит лаунчер из сборки приложения, выдаёт разрешения и делает его Home. */
    fun install(context: Context, tv: TvClient): ApplyResult {
        val apk = extract(context)
        installApk(tv, apk)
        // Копию, когда-то скрытую для пользователя (pm uninstall --user 0), установка не возвращает.
        runCatching { tv.shell("pm install-existing --user 0 $CLEAN_LAUNCHER") }
        grant(tv)
        start(tv)
        val pinned = try {
            val result = makeDefault(tv)
            configure(tv)
            result
        } catch (e: Throwable) {
            runCatching { useStock(tv) }
            throw e
        }
        val cleaned = removeOld(tv)
        val warnings = pinned.warnings + cleaned.warnings
        return ApplyResult(
            ok = pinned.ok && cleaned.ok,
            summary = "CleanMyTV Home ${bundleVersion(context)} установлен. " + pinned.summary,
            warnings = warnings
        )
    }

    /**
     * Makes the clean launcher the one Android starts after a reboot: Home points at it and the
     * stock launchers are switched off for the user, so they cannot take Home back.
     */
    fun makeDefault(tv: TvClient): ApplyResult {
        val before = tv.packageSets()
        if (CLEAN_LAUNCHER !in before.installed) {
            throw IllegalStateException("Сначала установите лаунчер.")
        }

        runCatching { tv.startLauncher() }
        tv.setHome(CLEAN_HOME)

        val warnings = mutableListOf<String>()
        for (pkg in DISABLE_STOCK) {
            if (pkg !in before.enabled) continue
            try {
                tv.disablePackage(pkg)
            } catch (e: Throwable) {
                warnings += "$pkg: ${e.message ?: e.javaClass.simpleName}"
            }
        }

        val after = tv.packageSets()
        val stillEnabled = DISABLE_STOCK.filter { it in after.enabled }.sorted()
        for (pkg in stillEnabled) {
            warnings += "Не удалось отключить $pkg: он может снова открыться после перезагрузки."
        }

        val home = tv.homeComponent()
        if (home?.startsWith("$CLEAN_LAUNCHER/") != true) {
            runCatching { useStock(tv) }
            throw IllegalStateException(
                "Home не переключился на CleanMyTV Home (сейчас ${home ?: "не задан"}). " +
                    "Штатный лаунчер возвращён."
            )
        }

        val pinned = stillEnabled.isEmpty()
        return ApplyResult(
            ok = pinned,
            summary = if (pinned) {
                "Home назначен, штатные лаунчеры отключены."
            } else {
                "Home назначен, но часть штатных лаунчеров не отключилась."
            },
            warnings = warnings
        )
    }

    /** Возвращает Home штатному лаунчеру и убирает перенаправление в лаунчере. */
    fun useStock(tv: TvClient): ApplyResult {
        val sets = tv.packageSets()
        val stock = STOCK_ORDER.firstOrNull { it in sets.installed }
            ?: throw IllegalStateException("На TV не найден известный штатный лаунчер.")
        tv.enablePackage(stock)
        val component = tv.resolveHomeFor(stock)
            ?: throw IllegalStateException("Не удалось определить компонент Home для $stock.")
        tv.setHome(component)
        if (CLEAN_LAUNCHER in sets.installed) {
            runCatching { HomeLauncher.save(tv, JSONObject().put("stock_redirect", "")) }
            dropServices(tv, CLEAN_LAUNCHER)
        }
        val home = tv.homeComponent()
        if (home != component) {
            throw IllegalStateException("Home не переключился на $component (сейчас ${home ?: "не задан"}).")
        }
        return ApplyResult(true, "Home возвращён: $stock.")
    }

    /**
     * Убирает лаунчер CleanYourTV, который ставили версии 0.1–0.4: вместе с его службой
     * доступности и заставкой, иначе TV продолжает искать приложение, которого нет.
     */
    fun removeOld(tv: TvClient): ApplyResult {
        val sets = tv.packageSets()
        if (OLD_LAUNCHER !in sets.installed) {
            return ApplyResult(true, "Старого лаунчера CleanYourTV на TV нет.")
        }
        if (tv.homeComponent()?.startsWith("$OLD_LAUNCHER/") == true) {
            return ApplyResult(
                ok = false,
                summary = "Старый лаунчер CleanYourTV всё ещё Home — сначала назначьте CleanMyTV Home."
            )
        }
        dropServices(tv, OLD_LAUNCHER)
        if (tv.shell("settings get secure screensaver_components").contains(OLD_LAUNCHER)) {
            runCatching { tv.shell("settings delete secure screensaver_components") }
        }
        val out = tv.uninstall(OLD_LAUNCHER)
        return if (out.contains("Success")) {
            ApplyResult(true, "Старый лаунчер CleanYourTV удалён с TV.")
        } else {
            ApplyResult(false, "TV не удалил старый лаунчер CleanYourTV.", listOf(out.trim()))
        }
    }

    private fun extract(context: Context): File {
        val names = runCatching { context.assets.list("")?.toList().orEmpty() }.getOrDefault(emptyList())
        if ("launcher.apk" !in names) {
            throw IllegalStateException(
                "В этой сборке приложения нет APK лаунчера CleanMyTV Home. " +
                    "Соберите приложение через CI (тег android-*) или положите launcher.apk в assets."
            )
        }
        val apk = File(context.cacheDir, "launcher.apk")
        context.assets.open("launcher.apk").use { input ->
            apk.outputStream().use { output -> input.copyTo(output) }
        }
        return apk
    }

    private fun bundleVersion(context: Context): String = runCatching {
        val raw = context.assets.open("launcher.json").bufferedReader().use { it.readText() }
        JSONObject(raw).optString("versionName", HomeLauncher.VERSION).ifBlank { HomeLauncher.VERSION }
    }.getOrDefault(HomeLauncher.VERSION)

    private fun installApk(tv: TvClient, apk: File) {
        try {
            tv.installApk(apk)
        } catch (e: Throwable) {
            val message = e.message.orEmpty()
            if (!message.contains("INCOMPATIBLE", ignoreCase = true) &&
                !message.contains("signature", ignoreCase = true)
            ) {
                throw e
            }
            // Копия на TV подписана другим ключом. Сначала вернуть штатный Home,
            // чтобы TV не остался без рабочего главного экрана.
            val stock = runCatching { useStock(tv) }
            if (stock.isFailure) throw e
            tv.uninstall(CLEAN_LAUNCHER)
            tv.installApk(apk)
        }
    }

    /** Разрешения, которые лаунчер не может получить сам: их выдаёт ADB при установке. */
    private fun grant(tv: TvClient) {
        runCatching { tv.shell("pm grant $CLEAN_LAUNCHER android.permission.RECORD_AUDIO") }
        runCatching { tv.shell("pm grant $CLEAN_LAUNCHER android.permission.WRITE_SECURE_SETTINGS") }
        runCatching { tv.shell("pm grant $CLEAN_LAUNCHER android.permission.READ_TV_LISTINGS") }
        runCatching { tv.shell("appops set $CLEAN_LAUNCHER WRITE_SETTINGS allow") }
        runCatching { tv.shell("appops set $CLEAN_LAUNCHER SYSTEM_ALERT_WINDOW allow") }
        runCatching { tv.shell("appops set $CLEAN_LAUNCHER AUTO_START allow") }
        runCatching { tv.shell("appops set $CLEAN_LAUNCHER APP_AUTO_START allow") }
    }

    private fun start(tv: TvClient) {
        val out = tv.shell("am start -W -n $CLEAN_HOME")
        if (!out.contains("Status: ok") || out.contains("Error:")) {
            throw IllegalStateException(
                "CleanMyTV Home не запустился: ${out.trim().take(200).ifBlank { "нет ответа" }}"
            )
        }
    }

    /** Лаунчер запоминает, чей главный экран он перекрывает: у нас штатные отключены, значит пусто. */
    private fun configure(tv: TvClient) {
        runCatching { HomeLauncher.save(tv, JSONObject().put("stock_redirect", "")) }
    }

    /** Убирает службу доступности пакета, оставляя чужие службы на месте. */
    private fun dropServices(tv: TvClient, pkg: String) {
        val services = runCatching { tv.shell("settings get secure enabled_accessibility_services") }
            .getOrDefault("").trim()
        if (!services.contains("$pkg/")) return
        val rest = services.split(':').filter {
            it.isNotBlank() && it != "null" && !it.startsWith("$pkg/") && it.matches(TvClient.COMPONENT_RE)
        }
        if (rest.isEmpty()) {
            runCatching { tv.shell("settings delete secure enabled_accessibility_services") }
        } else {
            runCatching { tv.shell("settings put secure enabled_accessibility_services ${rest.joinToString(":")}") }
        }
    }
}
