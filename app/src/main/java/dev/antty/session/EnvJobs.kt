package dev.antty.session

import android.content.Context
import android.net.Uri
import android.util.Log
import dev.antty.sandbox.ArchCheck
import dev.antty.sandbox.Catalog
import dev.antty.sandbox.EnvDirs
import dev.antty.sandbox.EnvManifest
import dev.antty.sandbox.EnvStore
import dev.antty.sandbox.Oci
import dev.antty.sandbox.RootPath
import dev.antty.sandbox.RootfsArchive
import dev.antty.sandbox.RootfsInstaller
import dev.antty.sandbox.UrlHttp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import kotlin.coroutines.coroutineContext

/**
 * 环境管理里要跑一阵子的活（architecture.md 1.4 / 1.5）：新建（内置 / 导入文件 / OCI 镜像）、克隆、备份、删除。
 * 一次只做一件；状态放在 [state]，设置页按它画进度、出确认框、报结果。活在进程里跑，设置页关了也接着做。
 *
 * 失败只给机器码（[State.Failed.code]）和英文细节，界面按机器码查资源。
 */
class EnvJobs(
    private val context: Context,
    private val envs: EnvStore,
    private val scope: CoroutineScope,
    private val adapters: () -> dev.antty.sandbox.Distros.Base,
    /** 环境 rootfs 在宿主上的各种写法（克隆时改写假硬链接用），见 SessionManager.hostPaths。 */
    private val hostRoots: (String) -> List<String>,
    /** 环境里开着几个会话（删除前要关掉）。 */
    private val sessionsIn: (String) -> Int,
    /** 环境列表变了（新建、改名、删除），界面跟着刷新。 */
    private val changed: () -> Unit,
) {
    enum class Kind { BUNDLED, IMPORT, OCI, CATALOG, CLONE, BACKUP, DELETE }

    sealed interface State {
        val kind: Kind

        /** 正在做。[stage]：copy / inspect / extract / resolve / download / install / backup / delete；[done]、[total] 是字节或条目数。 */
        data class Running(
            override val kind: Kind, val stage: String, val done: Long = 0, val total: Long = 0,
            val layer: Int = 0, val layers: Int = 0, val label: String? = null,
        ) : State

        /** 导入的文件已经复制、检查完，等用户看过 SHA-256 后确认。 */
        data class Confirm(val info: RootfsArchive.Info, val fileName: String?, val copy: File) : State {
            override val kind get() = Kind.IMPORT
        }

        /** 失败：[code] 是机器码（见 [failureCode]），[detail] 是英文细节。 */
        data class Failed(override val kind: Kind, val code: String, val detail: String) : State

        /** 做完了：[envId]、[name] 是新建 / 克隆出来的环境（删除、备份时是原来的）。 */
        data class Done(override val kind: Kind, val envId: String?, val name: String?) : State
    }

    private val _state = MutableStateFlow<State?>(null)
    val state: StateFlow<State?> = _state.asStateFlow()
    private var job: Job? = null

    val busy: Boolean get() = _state.value.let { it is State.Running || it is State.Confirm }

    private val cacheDir: File get() = File(context.cacheDir, "env-import")

    /** 启动时清掉上次被打断留下的东西（没装完的新建、没删完的删除、导入的临时副本）。 */
    fun cleanup() {
        if (busy) return
        scope.launch(Dispatchers.IO) {
            runCatching { envs.cleanupIncomplete() }
            runCatching { RootPath.deleteTree(cacheDir.toPath()) }
        }
    }

    /** 结果看过了：清掉 Done / Failed。 */
    fun dismiss() {
        if (!busy) _state.value = null
    }

    /** 取消正在做的（新建、克隆做到一半的临时目录会删掉）或等确认的导入。 */
    fun cancel() {
        val s = _state.value
        if (s is State.Confirm) {
            s.copy.delete()
            _state.value = null
            return
        }
        job?.cancel()
    }

    private fun start(kind: Kind, block: suspend () -> State?): Boolean {
        if (busy) return false
        _state.value = State.Running(kind, "start")
        job = scope.launch(Dispatchers.IO) {
            _state.value = try {
                block()
            } catch (e: CancellationException) {
                null
            } catch (e: Throwable) {
                Log.w(TAG, "environment job $kind failed", e)
                State.Failed(kind, failureCode(e), e.message ?: e.javaClass.simpleName)
            }
            changed()
        }
        return true
    }

    private fun progress(s: State.Running) {
        _state.value = s
    }

    // ---------- 新建 ----------

    /** 用 APK 里的 rootfs 新建一个环境（Debian、Debian 2…）。 */
    fun createBundled(): Boolean = start(Kind.BUNDLED) {
        val staging = envs.newStaging()
        try {
            RootfsInstaller(EnvDirs("new", staging)).install({ context.assets.open(RootfsInstaller.ASSET_PATH) }) { n ->
                progress(State.Running(Kind.BUNDLED, "extract", n.toLong()))
            }
            coroutineContext.ensureActive()
            val env = envs.finishBundled(staging)
            State.Done(Kind.BUNDLED, env.id, env.name)
        } catch (e: Throwable) {
            runCatching { RootPath.deleteTree(staging.toPath()) }
            throw e
        }
    }

    /**
     * 导入第一步：把用户选的文件复制进缓存（同时算 SHA-256），认格式、看要不要剥顶层目录，然后停在 [State.Confirm]
     * 等用户确认（界面显示 SHA-256，标「未验证来源」）。
     */
    fun inspectImport(uri: Uri, fileName: String?): Boolean = start(Kind.IMPORT) {
        RootPath.deleteTree(cacheDir.toPath())
        cacheDir.mkdirs()
        val copy = File(cacheDir, "import.tar")
        val total = runCatching {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length }
        }.getOrNull()?.takeIf { it > 0 } ?: 0L
        val input = context.contentResolver.openInputStream(uri) ?: throw IOException("cannot open $uri")
        val ctx = coroutineContext
        val info = try {
            input.use {
                RootfsArchive.inspect(it, copy.toPath(),
                    onBytes = { n -> progress(State.Running(Kind.IMPORT, "copy", n, total, label = fileName)) },
                    checkCancel = { ctx.ensureActive() })
            }
        } catch (e: Throwable) {
            copy.delete()
            throw e
        }
        State.Confirm(info, fileName, copy)
    }

    /** 导入第二步（用户确认后）：解进新环境、检查架构、套适配、写清单。 */
    fun confirmImport(): Boolean {
        val c = _state.value as? State.Confirm ?: return false
        _state.value = null
        return start(Kind.IMPORT) {
            val staging = envs.newStaging()
            try {
                val ctx = coroutineContext
                RootfsArchive.extract(c.copy.toPath(), File(staging, "rootfs").toPath(), c.info.strip) { n ->
                    if (n % 200 == 0) {
                        progress(State.Running(Kind.IMPORT, "extract", n.toLong(), c.info.entries.toLong(), label = c.fileName))
                        ctx.ensureActive()
                    }
                }
                progress(State.Running(Kind.IMPORT, "install", label = c.fileName))
                val source = EnvManifest.Source(EnvManifest.SOURCE_IMPORTED, sha256 = c.info.sha256, fileName = c.fileName?.take(200))
                val env = envs.finishNew(staging, source, adapters())
                State.Done(Kind.IMPORT, env.id, env.name)
            } catch (e: Throwable) {
                runCatching { RootPath.deleteTree(staging.toPath()) }
                throw e
            } finally {
                c.copy.delete()
            }
        }
    }

    /** 按名字（ubuntu:24.04）从镜像仓库匿名拉一个 arm64 镜像，装成新环境。名字不合法时直接失败。 */
    fun pullOci(reference: String): Boolean = start(Kind.OCI) {
        val ref = Oci.parseReference(reference)
        val staging = envs.newStaging()
        try {
            cacheDir.mkdirs()
            val ctx = coroutineContext
            val oci = Oci(UrlHttp(), cacheDir) { ctx.ensureActive() }
            val result = oci.pull(ref, File(staging, "rootfs").toPath()) { p ->
                progress(State.Running(Kind.OCI, p.stage, p.bytes, p.total, p.layer, p.layers, label = ref.display))
            }
            progress(State.Running(Kind.OCI, "install", label = ref.display))
            val source = EnvManifest.Source(EnvManifest.SOURCE_OCI, version = ref.tag.orEmpty(), ref = ref.display, digest = result.digest)
            val env = envs.finishNew(staging, source, adapters())
            State.Done(Kind.OCI, env.id, env.name)
        } catch (e: Throwable) {
            runCatching { RootPath.deleteTree(staging.toPath()) }
            throw e
        }
    }

    /**
     * 取发行版目录（签名验过的）。网络和验证在后台线程，[done] 在后台线程回调（界面自己切回主线程）；
     * 不占 [state]，所以和别的任务不冲突。
     */
    fun loadCatalog(done: (Result<Catalog.Loaded>) -> Unit) {
        scope.launch(Dispatchers.IO) {
            done(runCatching {
                Catalog.load(UrlHttp(), {
                    runCatching {
                        val data = context.assets.open("${Catalog.ASSET_DIR}/distros.json").use { it.readBytes() }
                        val sig = context.assets.open("${Catalog.ASSET_DIR}/distros.json.minisig").use { String(it.readBytes(), Charsets.UTF_8) }
                        data to sig
                    }.getOrNull()
                })
            })
        }
    }

    /**
     * 从目录装 [entry]：下载（超过目录里写的大小就停）、核对大小和 SHA-256、解压（按目录里的 strip）、
     * 走和导入一样的安装流程（检查架构、适配、写清单）。下载的是目录签名钉住的字节，所以不再让用户确认。
     */
    fun installCatalog(entry: Catalog.Entry): Boolean = start(Kind.CATALOG) {
        val staging = envs.newStaging()
        val copy = File(cacheDir, "catalog.tar")
        try {
            RootPath.deleteTree(cacheDir.toPath())
            cacheDir.mkdirs()
            val ctx = coroutineContext
            val label = "${entry.name} ${entry.version}"
            val copied = UrlHttp().get(entry.url, emptyMap()).use { r ->
                if (r.code != 200) throw Oci.Failure(Oci.HTTP, "HTTP ${r.code}")
                RootfsArchive.copyAndHash(Catalog.bounded(entry, r.body), copy.toPath(),
                    onBytes = { n -> progress(State.Running(Kind.CATALOG, "fetch", n, entry.size, label = label)) },
                    checkCancel = { ctx.ensureActive() })
            }
            // 先核对签名钉住的大小和 SHA-256，再解析（不解析没验证过的字节）
            Catalog.verify(entry, copied)
            val info = RootfsArchive.scan(copy.toPath(), copied, checkCancel = { ctx.ensureActive() })
            RootfsArchive.extract(copy.toPath(), File(staging, "rootfs").toPath(), entry.strip) { n ->
                if (n % 200 == 0) {
                    progress(State.Running(Kind.CATALOG, "extract", n.toLong(), info.entries.toLong(), label = label))
                    ctx.ensureActive()
                }
            }
            progress(State.Running(Kind.CATALOG, "install", label = label))
            val source = EnvManifest.Source(EnvManifest.SOURCE_CATALOG, version = entry.version, sha256 = entry.sha256,
                fileName = entry.url.substringAfterLast('/').take(200), ref = entry.id)
            val env = envs.finishNew(staging, source, adapters())
            State.Done(Kind.CATALOG, env.id, env.name)
        } catch (e: Throwable) {
            runCatching { RootPath.deleteTree(staging.toPath()) }
            throw e
        } finally {
            copy.delete()
        }
    }

    // ---------- 克隆、备份、删除 ----------

    fun clone(id: String): Boolean = start(Kind.CLONE) {
        val ctx = coroutineContext
        val label = envs.get(id)?.name
        val env = envs.clone(id, hostRoots(id),
            onEntry = { n -> progress(State.Running(Kind.CLONE, "copy", n.toLong(), label = label)) },
            checkCancel = { ctx.ensureActive() })
        State.Done(Kind.CLONE, env.id, env.name)
    }

    /** 把环境 [id] 打成 tar.gz 写到 [uri]（用户在系统文件选择器里建的文件）。 */
    fun backup(id: String, uri: Uri): Boolean = start(Kind.BACKUP) {
        val name = envs.get(id)?.name
        val ctx = coroutineContext
        val out = context.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("cannot open $uri")
        out.use {
            envs.backup(id, it,
                onEntry = { n -> progress(State.Running(Kind.BACKUP, "backup", n.toLong(), label = name)) },
                checkCancel = { ctx.ensureActive() })
        }
        State.Done(Kind.BACKUP, id, name)
    }

    /** 删除环境 [id]。还有会话开着时不删，返回 false（界面先让用户关会话）。 */
    fun delete(id: String): Boolean {
        if (sessionsIn(id) > 0) return false
        val name = envs.get(id)?.name
        return start(Kind.DELETE) {
            progress(State.Running(Kind.DELETE, "delete", label = name))
            envs.delete(id)
            State.Done(Kind.DELETE, id, name)
        }
    }

    companion object {
        private const val TAG = "antty-env"

        /** 失败的机器码：界面按它查 env_error_<code>。 */
        fun failureCode(e: Throwable): String = when (e) {
            is Oci.Failure -> "oci_" + e.code
            is Catalog.Failure -> "catalog_" + e.code
            is RootfsArchive.UnsupportedFormat -> "format_" + e.kind
            is EnvStore.NotInstallable -> when (e.result) {
                is ArchCheck.Result.WrongArch -> "arch"
                ArchCheck.Result.NotElf -> "arch"
                else -> "no_shell"
            }
            is java.util.zip.ZipException, is java.io.EOFException, is org.apache.commons.compress.MemoryLimitException -> "corrupt"
            is java.net.UnknownHostException, is java.net.ConnectException, is java.net.SocketTimeoutException -> "network"
            is java.nio.file.FileSystemException -> if ((e.reason ?: "").contains("space", true)) "no_space" else "io"
            else -> if ((e.message ?: "").contains("ENOSPC") || (e.message ?: "").contains("No space", true)) "no_space" else "io"
        }
    }
}
