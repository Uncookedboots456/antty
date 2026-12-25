package dev.antty.settings

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import dev.antty.session.SessionManager
import java.io.FileNotFoundException

/**
 * 用别的 App 打开 settings.json（设置 ›「打开配置文件」）。不导出，只有用户在选择器里挑中的那个 App
 * 拿到这一个文件的临时读写权限。改完保存和在终端里改一样：[SettingsStore] 看到后重读，写错了保留原来的设置。
 *
 * 环境里的程序能改这个目录，所以不跟随符号链接、只给普通文件：不能把别的私有文件（bridge.json、SSH 私钥）递出去。
 */
class ConfigProvider : ContentProvider() {
    private fun store() = SessionManager.get(context!!).settings

    override fun onCreate() = true

    override fun getType(uri: Uri) = "text/plain"

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (uri.path != "/${SettingsStore.CONFIG_NAME}") throw FileNotFoundException(uri.toString())
        val flags = when (mode) {
            "r" -> OsConstants.O_RDONLY
            "w", "wt" -> OsConstants.O_WRONLY or OsConstants.O_TRUNC
            "wa" -> OsConstants.O_WRONLY or OsConstants.O_APPEND
            "rw" -> OsConstants.O_RDWR
            "rwt" -> OsConstants.O_RDWR or OsConstants.O_TRUNC
            else -> throw FileNotFoundException("mode $mode")
        }
        val fd = try {
            Os.open(store().configFile.path, flags or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK or OsConstants.O_CLOEXEC, 0)
        } catch (e: ErrnoException) {
            throw FileNotFoundException(e.message)
        }
        try {
            if (!OsConstants.S_ISREG(Os.fstat(fd).st_mode)) throw FileNotFoundException("not a regular file")
            return ParcelFileDescriptor.dup(fd)
        } finally {
            runCatching { Os.close(fd) }
        }
    }

    companion object {
        const val AUTHORITY = "dev.antty.config"
        val URI: Uri = Uri.parse("content://$AUTHORITY/${SettingsStore.CONFIG_NAME}")
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor {
        val cols = projection?.filter { it == OpenableColumns.DISPLAY_NAME || it == OpenableColumns.SIZE }?.toTypedArray()
            ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(cols, 1).apply {
            addRow(cols.map { if (it == OpenableColumns.SIZE) store().configFile.length() else SettingsStore.CONFIG_NAME })
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
}
