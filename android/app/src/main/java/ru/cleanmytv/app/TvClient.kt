package ru.cleanmytv.app

import android.content.Context
import android.util.Base64
import dadb.AdbKeyPair
import dadb.Dadb
import dadb.InstallResult
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import java.io.Closeable
import java.io.File

class TvClient(private val context: Context) : Closeable {

    private var backend: AdbBackend? = null
    var probe: Probe? = null
        private set

    val isConnected: Boolean get() = backend != null

    fun connect(rawHost: String): Probe {
        val host = rawHost.trim().removePrefix("http://").removePrefix("https://").trimEnd('/')
        require(host.matches(Regex("^[A-Za-z0-9.-]+$"))) { "Введите IP-адрес TV, например 192.168.1.50" }

        val dir = File(context.filesDir, "adb").apply { mkdirs() }
        val privateKey = File(dir, "adbkey")
        val publicKey = File(dir, "adbkey.pub")
        if (!privateKey.exists() || !publicKey.exists()) {
            AdbKeyPair.generate(privateKey, publicKey)
        }
        val key = AdbKeyPair.read(privateKey, publicKey)

        close()
        val connection = Dadb.create(
            host,
            5555,
            key,
            connectTimeout = 15_000,
            socketTimeout = 180_000
        )
        backend = DadbBackend(connection)
        val p = readProbe(host)
        probe = p
        return p
    }

    /**
     * Подключение по Wireless debugging: host и port нашёл [WirelessAdb.discover].
     * Работает там, где обычный порт 5555 закрыт (Google TV).
     */
    fun connectWireless(host: String, port: Int): Probe {
        close()
        val manager = WirelessAdb(context)
        if (!manager.connectTo(host, port)) {
            manager.close()
            throw IllegalStateException(
                "TV не принял подключение по отладке по Wi-Fi. Проверьте, что на нём включена " +
                    "«Отладка по Wi-Fi» и экран сопряжения открыт, когда вводите код."
            )
        }
        backend = WirelessBackend(manager)
        val p = readProbe(host)
        probe = p
        return p
    }

    private fun readProbe(host: String): Probe {
        val out = shell(
            "getprop ro.product.manufacturer; getprop ro.product.model; getprop ro.product.device; " +
                "getprop ro.build.version.release; getprop ro.build.version.sdk; " +
                "getprop ro.build.display.id; getprop ro.adb.secure"
        )
        val lines = out.lines().map { it.trim() }
        fun at(i: Int): String = lines.getOrNull(i) ?: ""
        return Probe(
            host = host,
            manufacturer = at(0),
            model = at(1),
            device = at(2),
            release = at(3),
            sdk = at(4).toIntOrNull() ?: 0,
            build = at(5),
            adbSecure = at(6)
        )
    }

    fun shell(command: String): String {
        val b = backend ?: throw IllegalStateException("Нет подключения к TV")
        return b.shell(command)
    }

    fun packageSets(): PackageSets {
        val installed = shell("pm list packages")
            .lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("package:") }
            .map { it.removePrefix("package:").trim() }
            .filter { it.isNotEmpty() }
            .toSet()
        val disabled = shell("pm list packages -d")
            .lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("package:") }
            .map { it.removePrefix("package:").trim() }
            .filter { it.isNotEmpty() }
            .toSet()
        return PackageSets(installed, disabled)
    }

    fun homeComponent(): String? {
        val out = shell(
            "cmd package resolve-activity --brief -a android.intent.action.MAIN " +
                "-c android.intent.category.HOME | tail -n 1"
        ).trim()
        val line = out.lines().lastOrNull { it.contains("/") && !it.contains("ResolverActivity") }?.trim()
        return line?.takeIf { it.matches(COMPONENT_RE) }
    }

    fun homeClaims(): List<String> {
        val out = shell(
            "cmd package query-activities --brief -a android.intent.action.MAIN " +
                "-c android.intent.category.HOME"
        )
        return out.lines()
            .map { it.trim() }
            .filter { it.matches(COMPONENT_RE) }
            .distinct()
    }

    fun resolveHomeFor(pkg: String): String? {
        validatePackage(pkg)
        val out = shell(
            "cmd package resolve-activity --brief -a android.intent.action.MAIN " +
                "-c android.intent.category.HOME $pkg | tail -n 1"
        ).trim()
        return out.lines().lastOrNull { it.matches(COMPONENT_RE) }?.trim()
    }

    fun disablePackage(pkg: String): String {
        validatePackage(pkg)
        return shell("pm disable-user --user 0 $pkg").trim()
    }

    fun enablePackage(pkg: String): String {
        validatePackage(pkg)
        return shell("pm enable $pkg").trim()
    }

    fun startLauncher() {
        shell("am start -W -n $CLEAN_HOME")
    }

    fun setHome(component: String) {
        require(component.matches(COMPONENT_RE)) { "Некорректный компонент Home: $component" }
        shell("cmd package set-home-activity --user 0 $component")
    }

    fun uninstall(pkg: String): String {
        validatePackage(pkg)
        return shell("pm uninstall $pkg").trim()
    }

    fun installApk(file: File): String {
        val b = backend ?: throw IllegalStateException("Нет подключения к TV")
        return b.install(file)
    }

    fun versionOf(pkg: String): String? {
        validatePackage(pkg)
        val out = shell("dumpsys package $pkg | grep -m1 versionName")
        return out.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith("versionName=") }
            ?.substringAfter("=")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    /** Значение глобальной настройки Android, например private_dns_mode. */
    fun setting(key: String): String {
        validateSettingKey(key)
        val value = shell("settings get global $key").trim()
        return if (value == "null") "" else value
    }

    /** Меняет глобальную настройку Android. Значение проверяется, чтобы не собрать лишнюю команду. */
    fun putSetting(key: String, value: String) {
        validateSettingKey(key)
        require(value.matches(SETTING_VALUE_RE)) { "Некорректное значение настройки: $value" }
        shell("settings put global $key $value")
    }

    /** Удаляет глобальную настройку: Android вернёт значение по умолчанию. */
    fun deleteSetting(key: String) {
        validateSettingKey(key)
        shell("settings delete global $key")
    }

    /** Есть ли такой файл на TV. Путь ограничен папкой настроек лаунчера. */
    fun fileExists(path: String): Boolean {
        validateFilePath(path)
        return shell("[ -f $path ] && echo yes || echo no").contains("yes")
    }

    /**
     * Читает небольшой файл с TV. Содержимое идёт base64 через shell: ADB-синхронизация
     * на части телевизоров зависает, настольная версия делает так же.
     */
    fun readBase64File(path: String): ByteArray? {
        validateFilePath(path)
        val out = shell("[ -f $path ] && base64 $path || echo __missing__")
        if (out.contains("__missing__")) return null
        val encoded = out.replace(Regex("\\s+"), "")
        if (encoded.isEmpty()) return ByteArray(0)
        return try {
            Base64.decode(encoded, Base64.DEFAULT)
        } catch (_: Throwable) {
            null
        }
    }

    /** Записывает файл на TV кусками base64 — по 48 КБ на команду. */
    fun writeBase64File(path: String, bytes: ByteArray) {
        validateFilePath(path)
        val tmp = "$path.cytv"
        val encoded = Base64.encodeToString(bytes, Base64.NO_WRAP)
        shell("rm -f $tmp")
        var index = 0
        while (index < encoded.length) {
            val end = minOf(index + CHUNK, encoded.length)
            shell("echo '${encoded.substring(index, end)}' >> $tmp")
            index = end
        }
        val out = shell("base64 -d $tmp > $path && rm -f $tmp && echo written")
        if (!out.contains("written")) {
            throw IllegalStateException("Не удалось записать $path на TV: ${out.take(120)}")
        }
    }

    fun listDir(path: String): List<String> {
        validateFilePath(path)
        return shell("ls $path 2>/dev/null")
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()
    }

    fun removeFile(path: String) {
        validateFilePath(path)
        shell("rm -f $path")
    }

    override fun close() {
        try {
            backend?.close()
        } catch (_: Throwable) {
        }
        backend = null
    }

    private fun validatePackage(pkg: String) {
        require(pkg.matches(PACKAGE_RE)) { "Некорректное имя пакета: $pkg" }
    }

    private fun validateSettingKey(key: String) {
        require(key.matches(SETTING_KEY_RE)) { "Некорректный ключ настройки: $key" }
    }

    private fun validateFilePath(path: String) {
        require(path.matches(FILE_PATH_RE)) { "Некорректный путь на TV: $path" }
    }

    companion object {
        val PACKAGE_RE = Regex("^[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+$")
        val COMPONENT_RE = Regex("^[A-Za-z0-9_.]+/[A-Za-z0-9_.$]+$")
        val SETTING_KEY_RE = Regex("^[A-Za-z0-9_.]+$")
        val SETTING_VALUE_RE = Regex("^[A-Za-z0-9_.-]*$")

        /** Только папка настроек лаунчера: так в shell не попадёт произвольный путь. */
        val FILE_PATH_RE = Regex("^/sdcard/Android/data/$CLEAN_LAUNCHER/files(/[A-Za-z0-9_.-]+)*$")
        private const val CHUNK = 48 * 1024

        val KNOWN_STOCK = listOf(
            "com.google.android.tvlauncher",
            "com.google.android.apps.tv.launcherx",
            "com.google.android.leanbacklauncher",
            "com.mitv.tvhome.atv",
            "com.mitv.tvhome",
            "com.tcl.tv",
            "com.tcl.tvlauncher",
            "com.tcl.launcher",
            "com.mediatek.tvlauncher",
            "com.philips.tvlauncher",
            "com.sony.dtv.launcher"
        )
    }
}

/** Как именно приложение разговаривает с ADB: обычный TCP или Wireless debugging по TLS. */
private interface AdbBackend : Closeable {
    fun shell(command: String): String
    fun install(file: File): String
}

private class DadbBackend(private val dadb: Dadb) : AdbBackend {

    override fun shell(command: String): String = dadb.shell(command).allOutput

    override fun install(file: File): String = when (val result = dadb.install(file, "-r")) {
        is InstallResult.Success -> "ok"
        is InstallResult.Failure -> throw IllegalStateException(result.reason ?: "Установка не удалась")
    }

    override fun close() = dadb.close()
}

private class WirelessBackend(private val manager: AbsAdbConnectionManager) : AdbBackend {

    override fun shell(command: String): String =
        manager.openStream("shell:$command").use { stream ->
            stream.openInputStream().use { input ->
                String(input.readBytes(), Charsets.UTF_8)
            }
        }

    /**
     * `cmd package install -S` читает APK из stdin. Поток ADB закрывать нельзя —
     * сначала отдаём файл, потом читаем ответ команды.
     */
    override fun install(file: File): String =
        manager.openStream("exec:cmd package install -r -S ${file.length()}").use { stream ->
            val output = stream.openOutputStream()
            file.inputStream().use { input -> input.copyTo(output, 64 * 1024) }
            output.flush()
            val text = stream.openInputStream().use { input ->
                String(input.readBytes(), Charsets.UTF_8)
            }
            if (!text.contains("Success", ignoreCase = true)) {
                throw IllegalStateException(text.trim().ifBlank { "Установка не удалась" }.take(200))
            }
            "ok"
        }

    override fun close() {
        try {
            manager.disconnect()
        } catch (_: Throwable) {
        }
    }
}
