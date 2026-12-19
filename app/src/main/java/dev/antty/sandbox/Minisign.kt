package dev.antty.sandbox

import dev.antty.bridge.HostProcess

/**
 * minisign 签名验证（发行版目录用）。逻辑在 Rust（native/crates/antty-sign，编进 libantty_host.so）：
 * 系统的 Ed25519 不是每个 Android 版本都有，minisign 的预先哈希又要 BLAKE2b，所以不用 java.security。
 */
fun interface SignatureVerifier {
    /** 验证 [data] 的签名 [signature]（.minisig 的全文）。[publicKeys] 是受信公钥，签名用了其中任何一把（按 key id 挑）都算对。 */
    fun verify(publicKeys: List<String>, data: ByteArray, signature: String): Minisign.Result
}

object Minisign : SignatureVerifier {
    /** 验证结果：成功带可信注释；失败带机器码（antty-sign 的 Error::code，不翻译）。 */
    sealed interface Result {
        data class Ok(val trustedComment: String) : Result
        data class Invalid(val code: String) : Result
    }

    /** [publicKeys] 一行一把。 */
    @JvmStatic private external fun nativeVerify(publicKeys: String, data: ByteArray, signature: String): String

    override fun verify(publicKeys: List<String>, data: ByteArray, signature: String): Result {
        if (publicKeys.isEmpty() || publicKeys.any { '\n' in it }) return Result.Invalid("bad_public_key")
        HostProcess.load()
        return parse(nativeVerify(publicKeys.joinToString("\n"), data, signature))
    }

    internal fun parse(native: String): Result = when {
        native.startsWith("ok:") -> Result.Ok(native.removePrefix("ok:"))
        native.startsWith("err:") -> Result.Invalid(native.removePrefix("err:"))
        else -> Result.Invalid("bad_result")
    }
}
