package dev.antty.settings

import android.os.FileObserver
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import dev.antty.sandbox.ProotCommand
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * 设置的存取。两份文件，分开放（见 [Settings] 和 [BridgeConfig] 的说明）：
 *
 * - [configFile] `files/config/settings.json`：普通设置。整个 `files/config/` 绑进环境的 `~/.config/antty/`，
 *   人在终端里改完保存，[FileObserver] 收到后重新读，界面跟着变（「改完实时生效」）。
 *   格式错了不生效，保留上一份能用的设置，错误说明放在 [error] 里给设置页显示。
 * - [bridgeFile] `files/private/bridge.json`：审批相关。不绑进环境，只在 App 启动时读一次，之后只由设置界面改。
 *
 * `files/config/` 是环境（也就是 Agent）能随便写的目录，这里把它当作不可信输入：
 * - 读：不跟随符号链接、不阻塞（FIFO 不会卡住）、只读普通文件、有大小上限。否则 Agent 放一个指向 /dev/zero 的链接
 *   或者一个 FIFO，App 每次启动都会卡死或崩溃。
 * - 写：临时文件放在环境看不到的 `files/private/` 里，写好后 rename 过去。rename 替换的是目录项本身，
 *   就算 Agent 把 settings.json 换成指向 bridge.json 的符号链接，也只会替换掉这个链接，不会顺着它写到别处。
 */
/** 配置文件的问题：种类 + 参数，由界面层查资源生成文字（这个类是纯 Kotlin，不碰资源）。 */
data class ConfigError(val kind: Kind, val detail: String? = null, val limitKb: Int = 0) {
    enum class Kind { EMPTY, SYMLINK, OPEN_FAILED, NOT_REGULAR, TOO_BIG, INVALID, WRITE_FAILED, READ_FAILED }
}

private class ConfigException(val error: ConfigError) : Exception(error.kind.name)

class SettingsStore(filesDir: File) {
    val configDir = File(filesDir, "config")
    val configFile = File(configDir, CONFIG_NAME)
    /** 导入的终端字体（.ttf / .otf）。 */
    val fontsDir = File(filesDir, "fonts")
    private val privateDir = File(filesDir, "private")
    /** 终端背景图（只有一张），环境看不到。写的时候先写 [imageTmp] 再改名 */
    val imageFile = File(privateDir, "terminal-image")
    val imageTmp = File(privateDir, "terminal-image.tmp")
    private val _imageVersion = MutableStateFlow(0)
    /** 换了图、删了图就加一（设置本身可能没变） */
    val imageVersion: StateFlow<Int> = _imageVersion.asStateFlow()
    fun imageChanged() = _imageVersion.update { it + 1 }
    private val bridgeFile = File(privateDir, "bridge.json")

    private val _settings = MutableStateFlow(Settings())
    val settings: StateFlow<Settings> = _settings.asStateFlow()

    private val _error = MutableStateFlow<ConfigError?>(null)
    /** 配置文件有问题时的说明（这时用的还是上一份能用的设置）；没问题时为 null。 */
    val error: StateFlow<ConfigError?> = _error.asStateFlow()

    private val _bridge = MutableStateFlow(BridgeConfig())
    val bridge: StateFlow<BridgeConfig> = _bridge.asStateFlow()

    /** 外部修改的重读放到这条线程上，并做防抖：编辑器保存时往往连着来好几个事件。 */
    private val reloader = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "antty-settings").apply { isDaemon = true } }
    private var pendingReload: ScheduledFuture<*>? = null

    // 要一直持有引用，否则被回收后就收不到事件了。
    // 只听「写完关闭」和「改名进来」：CREATE / DELETE 时文件往往是空的或写了一半（vim 保存时先改名再新建）
    private val observer = object : FileObserver(configDir, CLOSE_WRITE or MOVED_TO) {
        override fun onEvent(event: Int, path: String?) {
            if (path == CONFIG_NAME) scheduleReload()
        }
    }

    init {
        configDir.mkdirs()
        fontsDir.mkdirs()
        privateDir.mkdirs()
        // 第一次运行（或文件被删掉）时把带默认值的文件写出来，人打开就能照着改
        if (!exists(configFile)) write(configFile, Settings.encode(_settings.value)) else reload()
        _bridge.value = readBounded(bridgeFile)?.let { BridgeConfig.parse(it) } ?: BridgeConfig()
        observer.startWatching()
    }

    @Synchronized
    private fun scheduleReload() {
        pendingReload?.cancel(false)
        pendingReload = reloader.schedule({ reload() }, RELOAD_DEBOUNCE_MS, TimeUnit.MILLISECONDS)
    }

    /** 重新读配置文件。有任何问题都只报错、保留上一份能用的设置。 */
    @Synchronized
    fun reload() {
        val text = try {
            readUntrusted(configFile)
        } catch (e: Exception) {
            Log.w(TAG, "failed to read settings.json", e)
            _error.value = (e as? ConfigException)?.error
                ?: ConfigError(ConfigError.Kind.READ_FAILED, e.message ?: e.javaClass.simpleName)
            return
        }
        if (text.isBlank()) {
            _error.value = ConfigError(ConfigError.Kind.EMPTY)
            return
        }
        Settings.parse(text)
            .onSuccess { _settings.value = it; _error.value = null }
            .onFailure {
                Log.w(TAG, "settings.json is malformed, keeping the previous settings", it)
                _error.value = ConfigError(ConfigError.Kind.INVALID, it.message?.lineSequence()?.firstOrNull() ?: it.javaClass.simpleName)
            }
    }

    /**
     * 设置页改了一项：更新内存里的值并写回文件。
     * 文件有错误时（人改到一半），先把它改名成 settings.json.bak 留着，再写新的，人写的内容不会直接丢掉。
     */
    @Synchronized
    fun update(transform: (Settings) -> Settings) {
        val next = transform(_settings.value).normalized()
        if (next == _settings.value && _error.value == null) return
        if (_error.value != null) runCatching { Os.rename(configFile.path, File(configDir, "$CONFIG_NAME.bak").path) }
        _settings.value = next
        _error.value = null
        write(configFile, Settings.encode(next))
    }

    @Synchronized
    fun updateBridge(transform: (BridgeConfig) -> BridgeConfig) {
        val next = transform(_bridge.value).normalized()
        if (next == _bridge.value) return
        _bridge.value = next
        write(bridgeFile, BridgeConfig.encode(next))
    }

    /** 导入的字体文件；名字不安全或文件不存在时为 null。 */
    fun fontFile(name: String): File? =
        if (Settings.isBuiltinFont(name) || !Settings.isSafeFontName(name)) null
        else File(fontsDir, name).takeIf { it.isFile }

    /** 已导入的字体文件名，按名字排序。 */
    fun importedFonts(): List<String> =
        fontsDir.listFiles()?.map { it.name }?.filter { Settings.isSafeFontName(it) && !Settings.isBuiltinFont(it) }?.sorted().orEmpty()

    /** 目录项是否存在（符号链接本身也算，不管它指向哪）。 */
    private fun exists(f: File): Boolean =
        try { Os.lstat(f.path); true } catch (e: ErrnoException) { false }

    /**
     * 读环境能改的文件：O_NOFOLLOW（符号链接直接失败）、O_NONBLOCK（FIFO 不会卡住），
     * 打开后再用 fstat 确认是普通文件、大小在上限以内，读的时候也按上限截断。
     * 文件不存在时返回空串。
     */
    private fun readUntrusted(f: File): String {
        val fd = try {
            Os.open(f.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK or OsConstants.O_CLOEXEC, 0)
        } catch (e: ErrnoException) {
            if (e.errno == OsConstants.ENOENT) return ""
            if (e.errno == OsConstants.ELOOP) throw ConfigException(ConfigError(ConfigError.Kind.SYMLINK))
            throw ConfigException(ConfigError(ConfigError.Kind.OPEN_FAILED, e.message))
        }
        try {
            val st = Os.fstat(fd)
            if (!OsConstants.S_ISREG(st.st_mode)) throw ConfigException(ConfigError(ConfigError.Kind.NOT_REGULAR))
            if (st.st_size > MAX_CONFIG_BYTES) throw ConfigException(ConfigError(ConfigError.Kind.TOO_BIG, limitKb = MAX_CONFIG_BYTES / 1024))
            FileInputStream(fd).use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > MAX_CONFIG_BYTES) throw ConfigException(ConfigError(ConfigError.Kind.TOO_BIG, limitKb = MAX_CONFIG_BYTES / 1024))
                }
                return out.toString(Charsets.UTF_8.name())
            }
        } finally {
            runCatching { Os.close(fd) }
        }
    }

    /** 私有目录里的文件（bridge.json）：环境碰不到，读坏了交给调用方回到默认。 */
    private fun readBounded(f: File): String? =
        runCatching { readUntrusted(f) }.getOrNull()?.takeIf { it.isNotBlank() }

    /**
     * 先在私有目录写临时文件（环境看不到、不可能被预先放符号链接），再 rename 到目标。
     * rename 不跟随目标位置上的符号链接，只替换目录项。失败就报错，不退回到直接写目标文件。
     */
    private fun write(file: File, text: String) {
        var tmp: File? = null
        try {
            file.parentFile?.mkdirs()
            tmp = File.createTempFile(".${file.name}.", ".tmp", privateDir)
            tmp.writeText(text)
            Os.rename(tmp.path, file.path)
            tmp = null
        } catch (e: Exception) {
            Log.e(TAG, "failed to write ${file.name}", e)
            if (file == configFile) _error.value = ConfigError(ConfigError.Kind.WRITE_FAILED, e.message)
        } finally {
            tmp?.delete()
        }
    }

    companion object {
        private const val TAG = "antty-settings"
        const val CONFIG_NAME = "settings.json"
        /** 配置文件在环境里的路径（files/config 绑到这里，见 ProotCommand）。 */
        const val ENV_CONFIG_DIR = ProotCommand.CONFIG_DIR
        const val ENV_CONFIG_PATH = "$ENV_CONFIG_DIR/$CONFIG_NAME"
        private const val MAX_CONFIG_BYTES = 256 * 1024
        private const val RELOAD_DEBOUNCE_MS = 150L
    }
}
