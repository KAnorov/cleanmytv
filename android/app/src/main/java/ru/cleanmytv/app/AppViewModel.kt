package ru.cleanmytv.app

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

enum class Screen { Connect, Clean, Appearance, Disabled, More, Launcher, TvSettings, Report, Finish }

class AppViewModel(app: Application) : AndroidViewModel(app) {

    private val prefs = app.getSharedPreferences("cleanmytv", Context.MODE_PRIVATE)
    private var tv: TvClient? = null
    private var debloat: Debloat? = null
    private val scanCancelled = AtomicBoolean(false)

    var host by mutableStateOf(prefs.getString("host", "") ?: "")
    var screen by mutableStateOf(Screen.Connect)
    var connecting by mutableStateOf(false)
    var busy by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var message by mutableStateOf<String?>(null)
    var probe by mutableStateOf<Probe?>(null)
        private set

    var plan by mutableStateOf<Plan?>(null)
        private set
    var selected by mutableStateOf<Set<String>>(emptySet())
        private set
    var launcher by mutableStateOf<LauncherStatus?>(null)
        private set

    var scanning by mutableStateOf(false)
        private set
    var scanChecked by mutableStateOf(0)
        private set
    var found by mutableStateOf<List<Discovery.Found>>(emptyList())
        private set

    var portState by mutableStateOf<Discovery.PortState?>(null)
        private set
    var checkingPort by mutableStateOf(false)
        private set

    var wirelessSearching by mutableStateOf(false)
        private set
    var wirelessPairing by mutableStateOf<WirelessAdb.Discovered?>(null)
        private set

    var disabledState by mutableStateOf<DisabledState?>(null)
        private set
    var tvSettings by mutableStateOf<TvSettingsState?>(null)
        private set
    var homeLook by mutableStateOf<HomeLook?>(null)
        private set
    var reportText by mutableStateOf<String?>(null)
        private set
    private var lookEditor: HomeLookEditor? = null

    var update by mutableStateOf<UpdateInfo?>(null)
        private set
    var checkingUpdate by mutableStateOf(false)
        private set
    var installingUpdate by mutableStateOf(false)
        private set
    var updateProgress by mutableStateOf<Int?>(null)
        private set

    var exportText by mutableStateOf<String?>(null)
        private set
    var exportName by mutableStateOf("")
        private set

    fun updateHost(value: String) {
        host = value
    }

    fun connect() {
        val address = host.trim()
        if (address.isBlank()) {
            error = "Введите IP-адрес TV, например 192.168.1.50."
            return
        }
        connectTo(address)
    }

    fun connectTo(address: String) {
        if (connecting) return
        host = address
        connecting = true
        error = null
        message = null
        probe = null
        plan = null
        launcher = null
        disabledState = null
        tvSettings = null
        homeLook = null
        reportText = null
        lookEditor = null
        selected = emptySet()
        portState = null
        viewModelScope.launch {
            try {
                val client = withContext(Dispatchers.IO) {
                    TvClient(getApplication()).also { it.connect(address) }
                }
                adopt(client, address)
            } catch (e: Throwable) {
                error = friendly(e)
                withContext(Dispatchers.IO) { runCatching { tv?.close() } }
                tv = null
            } finally {
                connecting = false
            }
        }
    }

    fun open(target: Screen) {
        if (probe == null && target != Screen.Connect && target != Screen.More) return
        screen = target
        when (target) {
            Screen.Clean -> if (plan == null) loadPlan()
            Screen.Launcher -> if (launcher == null) refreshLauncher()
            Screen.Disabled -> loadDisabled()
            Screen.Appearance -> if (homeLook == null) loadHomeLook()
            Screen.TvSettings -> if (tvSettings == null) loadTvSettings()
            Screen.Report -> loadReport()
            Screen.Finish -> checkAdbPort()
            Screen.More, Screen.Connect -> Unit
        }
    }

    fun toggle(pkg: String) {
        selected = if (pkg in selected) selected - pkg else selected + pkg
    }

    fun selectAllSuggested() {
        val p = plan ?: return
        selected = p.entries.filter { it.suggested && it.state == "enabled" }.map { it.pkg }.toSet()
    }

    fun select(pkgs: Collection<String>) {
        selected = selected + pkgs.filter { pkg -> plan?.entries?.any { it.pkg == pkg && it.state == "enabled" } == true }
    }

    fun deselect(pkgs: Collection<String>) {
        selected = selected - pkgs.toSet()
    }

    fun clearSelection() {
        selected = emptySet()
    }

    fun loadPlan() {
        val p = probe ?: return
        val client = tv ?: return
        busy = true
        error = null
        viewModelScope.launch {
            try {
                val d = Debloat(getApplication(), client)
                val next = withContext(Dispatchers.IO) { d.plan(p) }
                debloat = d
                plan = next
                selected = next.suggestedInstalled.map { it.pkg }.toSet()
            } catch (e: Throwable) {
                error = friendly(e)
            } finally {
                busy = false
            }
        }
    }

    fun applySelected() {
        val p = plan ?: return
        val d = debloat ?: return
        if (selected.isEmpty()) {
            error = "Ничего не выбрано. Поставьте галочки на пакетах."
            return
        }
        busy = true
        error = null
        message = null
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { d.apply(p, selected) }
                message = render(result)
                reloadPlan()
            } catch (e: Throwable) {
                error = friendly(e)
            } finally {
                busy = false
            }
        }
    }

    fun restore() {
        val record = plan?.record
        val d = debloat
        if (record == null || d == null) {
            error = "Точки восстановления пока нет."
            return
        }
        busy = true
        error = null
        message = null
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { d.restore(record) }
                message = render(result)
                val client = tv
                if (client != null && tvSettings != null) {
                    tvSettings = withContext(Dispatchers.IO) { TvSettings(client).read() }
                }
                reloadPlan()
            } catch (e: Throwable) {
                error = friendly(e)
            } finally {
                busy = false
            }
        }
    }

    // ---- поиск телевизоров в сети ----

    fun startScan() {
        if (scanning) {
            stopScan()
            return
        }
        if (Discovery.localAddress() == null) {
            error = "Телефон не видит Wi-Fi сеть. Подключите его к той же сети, что и TV."
            return
        }
        scanCancelled.set(false)
        scanning = true
        scanChecked = 0
        found = emptyList()
        error = null
        message = null
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    Discovery.scan(
                        onProgress = { checked, list ->
                            scanChecked = checked
                            found = list
                        },
                        shouldStop = { scanCancelled.get() }
                    )
                }
                if (!scanCancelled.get()) {
                    found = result
                    if (result.isEmpty()) {
                        message = "Телевизоров с открытым портом 5555 не нашлось. Проверьте, что на TV " +
                            "включены «Отладка по USB» и «Отладка по сети», и что он в той же Wi-Fi сети."
                    }
                }
            } catch (e: Throwable) {
                error = friendly(e)
            } finally {
                scanning = false
            }
        }
    }

    private fun stopScan() {
        scanCancelled.set(true)
        scanning = false
    }

    /** «Завершение»: проверяем, что отладка на TV действительно выключена и порт закрыт. */
    fun checkAdbPort() {
        val address = probe?.host?.takeIf { it.isNotBlank() } ?: host.trim()
        if (address.isEmpty() || checkingPort) return
        checkingPort = true
        error = null
        viewModelScope.launch {
            try {
                portState = withContext(Dispatchers.IO) { Discovery.adbPortState(address) }
            } catch (e: Throwable) {
                error = friendly(e)
            } finally {
                checkingPort = false
            }
        }
    }

    // ---- отладка по Wi-Fi (Wireless debugging) ----

    /** Ищет экран сопряжения Google TV в локальной сети. */
    fun searchWirelessPairing() {
        if (wirelessSearching) return
        wirelessSearching = true
        error = null
        viewModelScope.launch {
            try {
                val found = withContext(Dispatchers.IO) {
                    WirelessAdb.discover(getApplication(), WirelessAdb.PAIRING_SERVICE, 20_000)
                }
                wirelessPairing = found
                if (found == null) {
                    error = "Сервис сопряжения не найден. На TV откройте «Отладка по Wi-Fi» → " +
                        "«Сопряжение по коду» и нажмите «Искать снова»."
                }
            } catch (e: Throwable) {
                error = friendly(e)
            } finally {
                wirelessSearching = false
            }
        }
    }

    /** Сопряжение по шестизначному коду, затем обычное подключение по найденному порту. */
    fun pairWireless(code: String) {
        val target = wirelessPairing
        if (target == null) {
            error = "Сначала найдите сервис сопряжения: откройте на TV экран с кодом и нажмите «Искать»."
            return
        }
        val digits = code.filter { it.isDigit() }
        if (digits.length != 6) {
            error = "Код сопряжения — шесть цифр с экрана телевизора."
            return
        }
        if (busy) return
        busy = true
        error = null
        message = null
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    WirelessAdb.pairOnce(getApplication(), target.host, target.port, digits)
                }
                val endpoint = withContext(Dispatchers.IO) {
                    WirelessAdb.discover(getApplication(), WirelessAdb.CONNECT_SERVICE, 15_000)
                } ?: throw IllegalStateException(
                    "Код принят, но TV не объявил порт подключения. Закройте и снова откройте " +
                        "«Отладка по Wi-Fi» на телевизоре и нажмите «Подключиться по Wi-Fi»."
                )
                val client = withContext(Dispatchers.IO) {
                    TvClient(getApplication()).also { it.connectWireless(endpoint.host, endpoint.port) }
                }
                adopt(client, endpoint.host)
            } catch (e: Throwable) {
                error = friendlyWireless(e)
            } finally {
                busy = false
            }
        }
    }

    /** Подключение без кода: ключ уже сопряжён раньше. */
    fun connectWireless() {
        if (busy) return
        busy = true
        error = null
        message = null
        viewModelScope.launch {
            try {
                val endpoint = withContext(Dispatchers.IO) {
                    WirelessAdb.discover(getApplication(), WirelessAdb.CONNECT_SERVICE, 12_000)
                } ?: throw IllegalStateException(
                    "Не нашёл телевизор с отладкой по Wi-Fi. Включите её на TV и повторите."
                )
                val client = withContext(Dispatchers.IO) {
                    TvClient(getApplication()).also { it.connectWireless(endpoint.host, endpoint.port) }
                }
                adopt(client, endpoint.host)
            } catch (e: Throwable) {
                error = friendlyWireless(e)
            } finally {
                busy = false
            }
        }
    }

    private fun adopt(client: TvClient, address: String) {
        tv?.close()
        tv = client
        probe = client.probe
        host = address
        prefs.edit().putString("host", address).apply()
        stopScan()
        screen = Screen.Clean
        loadPlan()
    }

    private fun friendlyWireless(e: Throwable): String {
        val text = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
        val lower = text.lowercase()
        return when {
            lower.contains("pair") ->
                "$text\n\nПроверьте код и что экран сопряжения на TV не закрылся — после этого введите код ещё раз."
            lower.contains("timeout") || lower.contains("timed out") ->
                "$text\n\nTV должен быть в той же Wi-Fi сети, а «Отладка по Wi-Fi» включена."
            else -> friendly(e)
        }
    }

    // ---- что отключено и хвосты после обновления ----

    fun loadDisabled() {
        val d = debloat ?: return
        val record = plan?.record
        busy = true
        error = null
        viewModelScope.launch {
            try {
                disabledState = withContext(Dispatchers.IO) {
                    if (record == null) DisabledState(emptyList(), emptyList()) else d.disabledState(record)
                }
            } catch (e: Throwable) {
                error = friendly(e)
            } finally {
                busy = false
            }
        }
    }

    fun restoreOne(pkg: String) {
        val d = debloat ?: return
        busy = true
        error = null
        message = null
        viewModelScope.launch {
            try {
                message = render(withContext(Dispatchers.IO) { d.restoreOne(pkg) })
                reloadPlan()
            } catch (e: Throwable) {
                error = friendly(e)
            } finally {
                busy = false
            }
        }
    }

    fun reapplyLeftovers() {
        val d = debloat ?: return
        val leftovers = disabledState?.leftovers.orEmpty()
        busy = true
        error = null
        message = null
        viewModelScope.launch {
            try {
                message = render(withContext(Dispatchers.IO) { d.reapply(leftovers) })
                reloadPlan()
            } catch (e: Throwable) {
                error = friendly(e)
            } finally {
                busy = false
            }
        }
    }

    // ---- настройки самого телевизора ----

    fun loadTvSettings() {
        val client = tv ?: return
        busy = true
        error = null
        viewModelScope.launch {
            try {
                tvSettings = withContext(Dispatchers.IO) { TvSettings(client).read() }
            } catch (e: Throwable) {
                error = friendly(e)
            } finally {
                busy = false
            }
        }
    }

    fun setDnsBlocking(enable: Boolean) {
        val client = tv ?: return
        busy = true
        error = null
        message = null
        viewModelScope.launch {
            try {
                val settings = TvSettings(client)
                message = withContext(Dispatchers.IO) {
                    if (enable) settings.enableDnsBlocking() else settings.disableDnsBlocking()
                }
                tvSettings = withContext(Dispatchers.IO) { settings.read() }
            } catch (e: Throwable) {
                error = friendly(e)
            } finally {
                busy = false
            }
        }
    }

    fun setAnimationsOff(off: Boolean) {
        val client = tv ?: return
        busy = true
        error = null
        message = null
        viewModelScope.launch {
            try {
                val settings = TvSettings(client)
                message = withContext(Dispatchers.IO) {
                    if (off) settings.disableAnimations() else settings.resetAnimations()
                }
                tvSettings = withContext(Dispatchers.IO) { settings.read() }
            } catch (e: Throwable) {
                error = friendly(e)
            } finally {
                busy = false
            }
        }
    }

    // ---- вид главного экрана (CleanMyTV Home) ----

    private fun lookFor(client: TvClient): HomeLookEditor =
        lookEditor ?: HomeLookEditor(client, getApplication()).also { lookEditor = it }

    fun loadHomeLook() {
        val client = tv ?: return
        busy = true
        error = null
        viewModelScope.launch {
            try {
                homeLook = withContext(Dispatchers.IO) { lookFor(client).read() }
            } catch (e: Throwable) {
                error = friendly(e)
            } finally {
                busy = false
            }
        }
    }

    fun saveHomeLook(view: HomeLook) {
        val client = tv ?: return
        busy = true
        error = null
        message = null
        viewModelScope.launch {
            try {
                val editor = lookFor(client)
                message = render(withContext(Dispatchers.IO) { editor.save(view) })
                homeLook = withContext(Dispatchers.IO) { editor.read() }
            } catch (e: Throwable) {
                error = friendly(e)
            } finally {
                busy = false
            }
        }
    }

    fun applyWallpaper(uri: Uri) {
        val client = tv ?: return
        busy = true
        error = null
        message = null
        viewModelScope.launch {
            try {
                val editor = lookFor(client)
                message = render(withContext(Dispatchers.IO) { editor.setWallpaper(uri) })
                homeLook = withContext(Dispatchers.IO) { editor.read() }
            } catch (e: Throwable) {
                error = friendly(e)
            } finally {
                busy = false
            }
        }
    }

    fun removeWallpaper() {
        val client = tv ?: return
        busy = true
        error = null
        message = null
        viewModelScope.launch {
            try {
                val editor = lookFor(client)
                message = render(withContext(Dispatchers.IO) { editor.clearWallpaper() })
                homeLook = withContext(Dispatchers.IO) { editor.read() }
            } catch (e: Throwable) {
                error = friendly(e)
            } finally {
                busy = false
            }
        }
    }

    fun resetHomeLook() {
        val client = tv ?: return
        busy = true
        error = null
        message = null
        viewModelScope.launch {
            try {
                val editor = lookFor(client)
                message = render(withContext(Dispatchers.IO) { editor.reset() })
                homeLook = withContext(Dispatchers.IO) { editor.read() }
            } catch (e: Throwable) {
                error = friendly(e)
            } finally {
                busy = false
            }
        }
    }

    // ---- отчёт для добавления модели в список ----

    fun loadReport() {
        val p = probe ?: return
        val record = plan?.record
        val d = debloat
        busy = true
        error = null
        viewModelScope.launch {
            try {
                val state = if (d != null && record != null) {
                    withContext(Dispatchers.IO) { d.disabledState(record) }
                } else {
                    null
                }
                if (state != null) disabledState = state
                val changed = record?.packages
                    ?.filterValues { it == "enabled" }
                    ?.keys
                    ?.sorted()
                    .orEmpty()
                reportText = Report.build(
                    probe = p,
                    plan = plan,
                    disabled = state?.disabled ?: changed,
                    leftovers = state?.leftovers.orEmpty(),
                    version = BuildConfig.VERSION_NAME
                )
            } catch (e: Throwable) {
                error = friendly(e)
            } finally {
                busy = false
            }
        }
    }

    fun prepareReportExport(): String? {
        val text = reportText ?: return null
        exportText = text
        val model = (probe?.model ?: "tv").replace(Regex("[^A-Za-z0-9.-]"), "_")
        exportName = "cleanmytv-report-$model.md"
        return exportName
    }

    // ---- лаунчер ----

    fun refreshLauncher() {
        val client = tv ?: return
        busy = true
        error = null
        viewModelScope.launch {
            try {
                launcher = withContext(Dispatchers.IO) { LauncherOps.status(client) }
            } catch (e: Throwable) {
                error = friendly(e)
            } finally {
                busy = false
            }
        }
    }

    fun installLauncher() {
        val client = tv ?: return
        busy = true
        error = null
        message = null
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { LauncherOps.install(getApplication(), client) }
                message = render(result)
                launcher = withContext(Dispatchers.IO) { LauncherOps.status(client) }
                reloadPlan()
            } catch (e: Throwable) {
                error = friendly(e)
            } finally {
                busy = false
            }
        }
    }

    fun makeDefaultLauncher() {
        val client = tv ?: return
        busy = true
        error = null
        message = null
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { LauncherOps.makeDefault(client) }
                message = render(result)
                launcher = withContext(Dispatchers.IO) { LauncherOps.status(client) }
                reloadPlan()
            } catch (e: Throwable) {
                error = friendly(e)
            } finally {
                busy = false
            }
        }
    }

    fun useStockLauncher() {
        val client = tv ?: return
        busy = true
        error = null
        message = null
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { LauncherOps.useStock(client) }
                message = render(result)
                launcher = withContext(Dispatchers.IO) { LauncherOps.status(client) }
                reloadPlan()
            } catch (e: Throwable) {
                error = friendly(e)
            } finally {
                busy = false
            }
        }
    }

    /** Убирает с TV лаунчер CleanYourTV, который ставили версии 0.1–0.4. */
    fun removeOldLauncher() {
        val client = tv ?: return
        busy = true
        error = null
        message = null
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { LauncherOps.removeOld(client) }
                message = render(result)
                launcher = withContext(Dispatchers.IO) { LauncherOps.status(client) }
            } catch (e: Throwable) {
                error = friendly(e)
            } finally {
                busy = false
            }
        }
    }

    // ---- обновления и экспорт ----

    fun checkUpdates() {
        if (checkingUpdate) return
        checkingUpdate = true
        error = null
        viewModelScope.launch {
            try {
                update = withContext(Dispatchers.IO) { Updates.check(BuildConfig.VERSION_NAME) }
            } catch (e: Throwable) {
                error = updateError(e)
            } finally {
                checkingUpdate = false
            }
        }
    }

    /** Скачивает APK последнего релиза и открывает системный установщик. */
    fun installUpdate() {
        val info = update ?: return
        val url = info.apkUrl
        if (url.isNullOrBlank()) {
            error = "В последнем релизе нет APK — откройте страницу релиза."
            return
        }
        if (installingUpdate) return
        val app = getApplication<Application>()
        if (!UpdateInstaller.canInstall(app)) {
            message = "Разрешите CleanMyTV установку приложений на открывшемся экране, " +
                "затем нажмите «Обновить» снова."
            UpdateInstaller.openSettings(app)
            return
        }
        installingUpdate = true
        updateProgress = 0
        error = null
        message = null
        viewModelScope.launch {
            try {
                val apk = withContext(Dispatchers.IO) {
                    UpdateInstaller.download(app, url, info.apkSize) { percent ->
                        updateProgress = percent
                    }
                }
                updateProgress = null
                UpdateInstaller.install(app, apk)
            } catch (e: Throwable) {
                updateProgress = null
                error = updateError(e)
            } finally {
                installingUpdate = false
            }
        }
    }

    /** Готовит текст скрипта и возвращает имя файла; сохранением файла занимается экран. */
    fun prepareExport(extension: String): String? {
        val p = probe ?: return null
        val record = plan?.record
        if (record == null) {
            error = "Точки восстановления пока нет — сохранять нечего."
            return null
        }
        exportText = if (extension.equals("ps1", ignoreCase = true)) {
            RestoreScript.powershell(p, record)
        } else {
            RestoreScript.bash(p, record)
        }
        exportName = RestoreScript.fileName(p, extension)
        return exportName
    }

    fun writeExport(context: Context, uri: Uri) {
        val text = exportText ?: return
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val stream = context.contentResolver.openOutputStream(uri)
                        ?: throw IllegalStateException("Не удалось открыть файл для записи")
                    stream.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                }
                message = "Файл сохранён: $exportName"
            } catch (e: Throwable) {
                error = friendly(e)
            }
        }
    }

    fun clearMessages() {
        error = null
        message = null
    }

    fun disconnect() {
        val client = tv
        tv = null
        debloat = null
        lookEditor = null
        probe = null
        plan = null
        launcher = null
        disabledState = null
        tvSettings = null
        homeLook = null
        reportText = null
        selected = emptySet()
        portState = null
        screen = Screen.Connect
        message = null
        error = null
        stopScan()
        viewModelScope.launch(Dispatchers.IO) { runCatching { client?.close() } }
    }

    private suspend fun reloadPlan() {
        val p = probe ?: return
        val d = debloat ?: return
        val next = withContext(Dispatchers.IO) { d.plan(p) }
        plan = next
        selected = next.suggestedInstalled.map { it.pkg }.toSet()
        val record = next.record
        disabledState = withContext(Dispatchers.IO) {
            if (record == null) DisabledState(emptyList(), emptyList()) else d.disabledState(record)
        }
    }

    private fun render(result: ApplyResult): String {
        if (result.warnings.isEmpty()) return result.summary
        return result.summary + "\n\n" + result.warnings.joinToString("\n")
    }

    private fun updateError(e: Throwable): String {
        val text = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
        val hint = when {
            text.contains("403") ->
                "GitHub временно ограничил частоту проверок с этого адреса. Попробуйте позже."
            text.contains("404") -> "APK не найден в релизе — откройте страницу релиза."
            else -> "Проверьте интернет на телефоне и попробуйте ещё раз."
        }
        return "$text\n\n$hint"
    }

    private fun friendly(e: Throwable): String {
        val text = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
        val lower = text.lowercase()
        if (lower.contains("auth") || lower.contains("allow") || lower.contains("timeout") || lower.contains("timed out")) {
            return "$text\n\nПосмотрите на TV: подтвердите «Разрешить отладку по USB» и включите «Всегда разрешать с этого компьютера»."
        }
        return "$text\n\nПроверьте, что телефон и TV в одной Wi-Fi сети и на TV включена «Отладка по USB»."
    }

    override fun onCleared() {
        runCatching { tv?.close() }
        super.onCleared()
    }
}
