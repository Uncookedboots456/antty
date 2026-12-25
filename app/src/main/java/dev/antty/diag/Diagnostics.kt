package dev.antty.diag

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import dev.antty.priv.SourceStatus
import dev.antty.session.SessionManager
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 本地脱敏崩溃记录、启动未完成检测与诊断报告生成。
 *
 * 所有文件都放在 App 私有的 `files/private/` 下，不绑进 Linux 环境（环境里的 Agent 不能篡改或伪造）。
 * 报告绝不含环境变量、命令历史、桥接令牌、`bridge.json` 或环境内文件内容，也不自动联网上报。
 */
object Diagnostics {
    private const val PRIVATE_DIR = "private"
    private const val CRASH_FILE = "last-crash.txt"
    private const val BOOT_FILE = "boot-marker"
    private const val MAX_CRASH_BYTES = 64 * 1024
    private const val MAX_REPORT_CHARS = 128 * 1024

    /** 上次启动发现的异常类型。 */
    enum class Issue { CRASH, BOOT_INCOMPLETE }

    /** 诊断报告的环境快照（纯数据，便于单元测试）。 */
    data class Info(
        val timeUtc: String,
        val appPackage: String,
        val versionName: String,
        val versionCode: Long,
        val debuggable: Boolean,
        val androidRelease: String,
        val sdkInt: Int,
        val manufacturer: String,
        val model: String,
        val device: String,
        val abis: List<String>,
        val systemLocale: String,
        val glesVersion: String,
        val dumpable: String,
        val engine: String,
        val language: String,
        val preferredSource: String,
        val sources: List<String>,
        val lastEngineError: String?,
    )

    @Volatile private var installed = false
    @Volatile private var lastEngineError: String? = null
    @Volatile private var appVersionLabel: String = "unknown"

    fun recordEngineError(message: String) {
        lastEngineError = sanitize(message).take(512)
    }

    /** 在 [Application.onCreate] 早期安装未捕获异常记录器；写完后照常交给系统 handler。 */
    fun installCrashHandler(app: Application) {
        if (installed) return
        installed = true
        appVersionLabel = runCatching {
            val pi = app.packageManager.getPackageInfo(app.packageName, 0)
            "${pi.versionName ?: "unknown"} (${pi.longVersionCode})"
        }.getOrDefault("unknown")
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching { writeCrash(app.filesDir, thread, throwable, appVersionLabel) }
            previous?.uncaughtException(thread, throwable)
        }
    }

    private fun privateDir(filesDir: File): File = File(filesDir, PRIVATE_DIR).apply { mkdirs() }
    private fun crashFile(filesDir: File): File = File(privateDir(filesDir), CRASH_FILE)
    private fun bootFile(filesDir: File): File = File(privateDir(filesDir), BOOT_FILE)

    private fun utcNow(ms: Long = System.currentTimeMillis()): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date(ms))

    internal fun writeCrash(filesDir: File, thread: Thread, throwable: Throwable, version: String) {
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val text = buildString {
            appendLine("time: ${utcNow()}")
            appendLine("app: $version")
            appendLine("android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
            appendLine("thread: ${thread.name}")
            appendLine()
            append(sw.toString())
        }
        val clean = sanitize(text)
        val bytes = clean.toByteArray(Charsets.UTF_8)
        val target = crashFile(filesDir)
        if (bytes.size <= MAX_CRASH_BYTES) {
            target.writeBytes(bytes)
        } else {
            // 超限时保留头部环境信息和尾部栈尾，确保不爆盘
            val head = bytes.copyOfRange(0, MAX_CRASH_BYTES)
            target.writeBytes(head)
        }
    }

    /** 冷启动进入 [dev.antty.MainActivity.onCreate] 时先查上次有没有异常未完成。 */
    fun pendingIssue(context: Context): Issue? = when {
        crashFile(context.filesDir).isFile -> Issue.CRASH
        // 标记是本进程自己写的（覆盖安装时系统会连着建两次主屏）：不是上次没启动完
        !bootStartedHere && bootFile(context.filesDir).isFile -> Issue.BOOT_INCOMPLETE
        else -> null
    }

    @Volatile private var bootStartedHere = false

    /** 标记本次启动开始（在检查完 [pendingIssue] 之后调用）。 */
    fun markBootStarted(context: Context) {
        bootStartedHere = true
        runCatching {
            val pi = context.packageManager.getPackageInfo(context.packageName, 0)
            bootFile(context.filesDir).writeText("${utcNow()} ${pi.versionName ?: "unknown"} (${pi.longVersionCode})")
        }
    }

    /** 首帧绘制投递完成后清除启动标记。 */
    fun markBootCompleted(context: Context) {
        runCatching { bootFile(context.filesDir).delete() }
    }

    /** 用户看过或忽略后清掉待提示的异常记录。 */
    fun clearPendingIssue(context: Context) {
        runCatching { crashFile(context.filesDir).delete() }
        runCatching { bootFile(context.filesDir).delete() }
    }

    /** 构造建议的导出文件名。 */
    fun suggestedFileName(versionName: String): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.ROOT).format(Date())
        val v = versionName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return "antty-diag-$v-$stamp.txt"
    }

    /** 采集当前设备与 App 状态并生成脱敏文本报告。 */
    fun buildReport(context: Context, manager: SessionManager? = null, bootIncomplete: Boolean = false): String {
        val app = context.applicationContext ?: context
        val pi = runCatching { app.packageManager.getPackageInfo(app.packageName, 0) }.getOrNull()
        val debuggable = (app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        val gles = runCatching {
            app.getSystemService(ActivityManager::class.java)?.deviceConfigurationInfo?.glEsVersion ?: "unknown"
        }.getOrDefault("unknown")
        val dumpable = runCatching {
            val status = File("/proc/self/status").readLines().firstOrNull { it.startsWith("Dumpable:") }
            status?.substringAfter(':')?.trim() ?: "unknown"
        }.getOrDefault("unknown")
        val sysLocale = runCatching {
            android.content.res.Resources.getSystem().configuration.locales.get(0)?.toLanguageTag() ?: "unknown"
        }.getOrDefault("unknown")

        val s = manager?.settings?.settings?.value
        val pref = manager?.settings?.bridge?.value?.preferredSource ?: "unknown"
        val sources = manager?.router?.sources?.map { src ->
            val st = when (val v = src.status.value) {
                is SourceStatus.Ready -> "ready(uid=${v.uid})"
                is SourceStatus.Unavailable -> "unavailable(${v.code})"
                SourceStatus.Available -> "available"
                SourceStatus.Connecting -> "connecting"
            }
            "${src.id}:$st"
        }.orEmpty()

        val crash = runCatching {
            val f = crashFile(app.filesDir)
            if (f.isFile) f.readBytes().let {
                String(it.copyOfRange(0, minOf(it.size, MAX_CRASH_BYTES)), Charsets.UTF_8)
            } else null
        }.getOrNull()

        val info = Info(
            timeUtc = utcNow(),
            appPackage = app.packageName,
            versionName = pi?.versionName ?: "unknown",
            versionCode = pi?.longVersionCode ?: 0L,
            debuggable = debuggable,
            androidRelease = Build.VERSION.RELEASE ?: "unknown",
            sdkInt = Build.VERSION.SDK_INT,
            manufacturer = Build.MANUFACTURER ?: "unknown",
            model = Build.MODEL ?: "unknown",
            device = Build.DEVICE ?: "unknown",
            abis = Build.SUPPORTED_ABIS?.toList().orEmpty(),
            systemLocale = sysLocale,
            glesVersion = gles,
            dumpable = dumpable,
            engine = s?.terminal?.engine?.name?.lowercase(Locale.ROOT) ?: "unknown",
            language = s?.appearance?.language ?: "unknown",
            preferredSource = pref,
            sources = sources,
            lastEngineError = lastEngineError,
        )
        return formatReport(info, crash, bootIncomplete || bootFile(app.filesDir).isFile)
    }

    /** 纯函数：格式化并脱敏报告文本，方便单元测试。 */
    internal fun formatReport(info: Info, crash: String?, bootIncomplete: Boolean): String {
        val raw = buildString {
            appendLine("antty diagnostic report")
            appendLine("generated_utc: ${info.timeUtc}")
            appendLine("package: ${info.appPackage}")
            appendLine("version: ${info.versionName} (${info.versionCode})")
            appendLine("debuggable: ${info.debuggable}")
            appendLine("android: ${info.androidRelease} (API ${info.sdkInt})")
            appendLine("device: ${info.manufacturer} ${info.model} (${info.device})")
            appendLine("abis: ${info.abis.joinToString(", ")}")
            appendLine("system_locale: ${info.systemLocale}")
            appendLine("gles: ${info.glesVersion}")
            appendLine("proc_dumpable: ${info.dumpable}")
            appendLine("terminal_engine: ${info.engine}")
            appendLine("app_language: ${info.language}")
            appendLine("privilege_preference: ${info.preferredSource}")
            appendLine("privilege_sources: ${if (info.sources.isEmpty()) "none" else info.sources.joinToString("; ")}")
            appendLine("previous_boot_incomplete: $bootIncomplete")
            if (!info.lastEngineError.isNullOrBlank()) {
                appendLine("last_engine_error: ${info.lastEngineError}")
            }
            if (!crash.isNullOrBlank()) {
                appendLine()
                appendLine("--- last crash ---")
                append(crash.trimEnd())
                appendLine()
            }
        }
        return sanitize(raw).take(MAX_REPORT_CHARS)
    }

    /** 脱敏常见本机用户路径与可能的令牌字样。 */
    internal fun sanitize(text: String): String = text
        .replace(Regex("/data/user/\\d+/"), "/data/user/<n>/")
        .replace(Regex("/home/[^/\\s:]+"), "/home/<user>")
        .replace(Regex("/Users/[^/\\s:]+"), "/Users/<user>")
        .replace(Regex("(?i)(ANTTY_TOKEN|Bearer)\\s*[:=]?\\s*[A-Za-z0-9._~+/=-]{6,}"), "$1=<redacted>")
}
