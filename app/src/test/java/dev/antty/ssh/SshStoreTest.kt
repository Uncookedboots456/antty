package dev.antty.ssh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class SshStoreTest {
    /** 假加密：每字节异或，确认落盘的不是明文 */
    private class Xor : KeyCipher {
        override fun encrypt(plain: ByteArray) = ByteArray(plain.size) { (plain[it].toInt() xor 0x5A).toByte() }
        override fun decrypt(sealed: ByteArray) = encrypt(sealed)
    }

    private fun store() = Files.createTempDirectory("ssh").toFile().let { it to SshStore(it, Xor()) { 1000L } }

    @Test fun hostsRoundTrip() {
        val (_, s) = store()
        val h = SshHost(s.newId(), "pi", "10.0.0.2", 2222, "me")
        s.saveHost(h)
        s.saveHost(h.copy(name = "pi4"))
        assertEquals(listOf(h.copy(name = "pi4")), s.hosts())
        assertEquals("me@10.0.0.2:2222", s.hosts()[0].address)
        assertEquals("me@x", SshHost("1", "x", "x", 22, "me").address)
        s.deleteHost(h.id)
        assertTrue(s.hosts().isEmpty())
    }

    @Test fun keysAreSealedAndDeletingDetachesHosts() {
        val (dir, s) = store()
        val pem = "-----BEGIN OPENSSH PRIVATE KEY-----\nabc\n-----END OPENSSH PRIVATE KEY-----\n"
        val k = s.addKey("phone", pem, "ssh-ed25519 AAAA x\n", "ssh-ed25519", "SHA256:x")
        assertEquals("ssh-ed25519 AAAA x", k.publicKey)
        val onDisk = String(dir.resolve("keys/${k.id}.key").readBytes())
        assertFalse(onDisk.contains("OPENSSH"))
        assertEquals(pem, s.privateKey(k.id))
        val h = SshHost(s.newId(), "a", "a", 22, "u", keyId = k.id)
        s.saveHost(h)
        s.deleteKey(k.id)
        assertNull(s.privateKey(k.id))
        assertNull(s.hosts()[0].keyId)
        assertTrue(s.keys().isEmpty())
    }

    @Test fun knownHosts() {
        val (_, s) = store()
        val key = "ssh-ed25519 AAAAC3Nza1 host"
        assertEquals(HostKeyStatus.NEW, s.check("Pi.local", 22, key))
        s.trust("Pi.local", 22, "ssh-ed25519", "SHA256:a", key)
        assertEquals("pi.local", s.knownHosts()[0].hostPort)
        assertEquals(HostKeyStatus.KNOWN, s.check("pi.local", 22, "ssh-ed25519 AAAAC3Nza1 other-comment"))
        assertEquals(HostKeyStatus.CHANGED, s.check("pi.local", 22, "ssh-ed25519 AAAAC3Nzb2"))
        assertEquals(HostKeyStatus.NEW, s.check("pi.local", 2222, key))
        s.trust("pi.local", 2222, "ssh-ed25519", "SHA256:a", key)
        assertEquals("[pi.local]:2222", s.knownHosts()[1].hostPort)
        // 换钥：替换，不重复
        s.trust("pi.local", 22, "ssh-ed25519", "SHA256:b", "ssh-ed25519 AAAAC3Nzb2")
        assertEquals(2, s.knownHosts().size)
        s.forget("pi.local")
        assertEquals(listOf("[pi.local]:2222"), s.knownHosts().map { it.hostPort })
    }

    @Test fun validation() {
        assertTrue(SshStore.validHost("example.com"))
        assertTrue(SshStore.validHost("fe80::1"))
        assertFalse(SshStore.validHost("-oProxyCommand=x"))
        assertFalse(SshStore.validHost("a b"))
        assertFalse(SshStore.validHost(""))
        assertTrue(SshStore.validUser("root"))
        assertFalse(SshStore.validUser("a@b"))
        assertFalse(SshStore.validUser(""))
    }

    @Test fun corruptFilesReadAsEmpty() {
        val (dir, s) = store()
        dir.resolve("hosts.json").writeText("{not json")
        assertTrue(s.hosts().isEmpty())
    }

    @Test fun publicKeyIsRecognized() {
        assertTrue(SshStore.looksLikePublicKey("ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIAXL user@host\n"))
        assertTrue(SshStore.looksLikePublicKey("ecdsa-sha2-nistp256 AAAAE2VjZHNh"))
        assertTrue(SshStore.looksLikePublicKey("sk-ssh-ed25519@openssh.com AAAAGnNr"))
        assertTrue(SshStore.looksLikePublicKey("-----BEGIN PUBLIC KEY-----\nMIIB\n-----END PUBLIC KEY-----"))
        assertTrue(SshStore.looksLikePublicKey("---- BEGIN SSH2 PUBLIC KEY ----\nAAAA\n---- END SSH2 PUBLIC KEY ----"))
        assertFalse(SshStore.looksLikePublicKey("-----BEGIN OPENSSH PRIVATE KEY-----\nb3Bl\n-----END OPENSSH PRIVATE KEY-----"))
        assertFalse(SshStore.looksLikePublicKey("PuTTY-User-Key-File-3: ssh-ed25519\nEncryption: none"))
        assertFalse(SshStore.looksLikePublicKey("this is not a key"))
        assertFalse(SshStore.looksLikePublicKey(""))
    }

    @Test fun shortAlgorithmNames() {
        assertEquals("ed25519", SshStore.shortAlgorithm("ssh-ed25519"))
        assertEquals("rsa", SshStore.shortAlgorithm("ssh-rsa"))
        assertEquals("ecdsa-p256", SshStore.shortAlgorithm("ecdsa-sha2-nistp256"))
        assertEquals("ed25519-sk", SshStore.shortAlgorithm("sk-ssh-ed25519@openssh.com"))
        assertEquals("ecdsa-p256-sk", SshStore.shortAlgorithm("sk-ecdsa-sha2-nistp256@openssh.com"))
    }
}
