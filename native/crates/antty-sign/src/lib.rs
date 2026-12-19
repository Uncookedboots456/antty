//! minisign 签名验证（含可信注释的全局签名）。
//!
//! 格式见 minisign：公钥是 base64("Ed" + key id(8) + 公钥(32))；签名文件四行：
//! 不可信注释、base64(算法(2) + key id(8) + 签名(64))、`trusted comment: …`、base64(全局签名(64))。
//! 算法 `Ed` 直接签文件，`ED` 签文件的 BLAKE2b-512 摘要。全局签名签的是「文件签名 + 可信注释」。
//! 目录文件的可信注释一起被签了，所以不能被换成别的内容。

use ed25519_compact::{PublicKey, Signature};

/// 验证失败的原因（机器码，不翻译）。
#[derive(Debug, PartialEq, Eq, Clone, Copy)]
pub enum Error {
    BadPublicKey,
    BadSignatureFile,
    KeyIdMismatch,
    UnknownAlgorithm,
    InvalidSignature,
    InvalidTrustedComment,
}

impl Error {
    pub fn code(self) -> &'static str {
        match self {
            Error::BadPublicKey => "bad_public_key",
            Error::BadSignatureFile => "bad_signature_file",
            Error::KeyIdMismatch => "key_id_mismatch",
            Error::UnknownAlgorithm => "unknown_algorithm",
            Error::InvalidSignature => "invalid_signature",
            Error::InvalidTrustedComment => "invalid_trusted_comment",
        }
    }
}

fn b64(s: &str) -> Option<Vec<u8>> {
    // 标准 base64（带 =），自己解，省一个依赖
    let mut out = Vec::with_capacity(s.len() * 3 / 4);
    let (mut acc, mut bits) = (0u32, 0u32);
    let s = s.trim();
    let body = s.trim_end_matches('=');
    if s.len() - body.len() > 2 {
        return None;
    }
    for c in body.bytes() {
        let v = match c {
            b'A'..=b'Z' => c - b'A',
            b'a'..=b'z' => c - b'a' + 26,
            b'0'..=b'9' => c - b'0' + 52,
            b'+' => 62,
            b'/' => 63,
            _ => return None,
        } as u32;
        acc = (acc << 6) | v;
        bits += 6;
        if bits >= 8 {
            bits -= 8;
            out.push((acc >> bits) as u8);
            acc &= (1 << bits) - 1;
        }
    }
    Some(out)
}

/// 解析 minisign 公钥（base64("Ed" + key id + 公钥)），返回 key id 和公钥。
fn parse_public_key(pubkey_b64: &str) -> Result<([u8; 8], PublicKey), Error> {
    let pk = b64(pubkey_b64).ok_or(Error::BadPublicKey)?;
    if pk.len() != 42 || &pk[..2] != b"Ed" {
        return Err(Error::BadPublicKey);
    }
    let mut id = [0u8; 8];
    id.copy_from_slice(&pk[2..10]);
    let public = PublicKey::from_slice(&pk[10..]).map_err(|_| Error::BadPublicKey)?;
    Ok((id, public))
}

/// 验证 [data] 的 minisign 签名 [sig_text]（.minisig 的全文），成功返回可信注释。
pub fn verify(pubkey_b64: &str, data: &[u8], sig_text: &str) -> Result<String, Error> {
    verify_any(&[pubkey_b64], data, sig_text)
}

/// 和 [verify] 一样，但接受一组受信公钥（换钥期间：当前一把 + 下一把）：按签名里的 key id 挑对应的那把来验。
/// 没有一把的 key id 对得上 → [Error::KeyIdMismatch]（未知的钥）；任何一把公钥本身不合法 → [Error::BadPublicKey]。
pub fn verify_any(pubkeys: &[&str], data: &[u8], sig_text: &str) -> Result<String, Error> {
    if pubkeys.is_empty() {
        return Err(Error::BadPublicKey);
    }
    let keys = pubkeys.iter().map(|k| parse_public_key(k)).collect::<Result<Vec<_>, _>>()?;

    let lines: Vec<&str> = sig_text.lines().collect();
    if lines.len() < 4 {
        return Err(Error::BadSignatureFile);
    }
    let trusted = lines[2].strip_prefix("trusted comment: ").ok_or(Error::BadSignatureFile)?;
    let sig = b64(lines[1]).ok_or(Error::BadSignatureFile)?;
    if sig.len() != 74 {
        return Err(Error::BadSignatureFile);
    }
    let public = keys.iter().find(|(id, _)| id[..] == sig[2..10]).map(|(_, k)| k).ok_or(Error::KeyIdMismatch)?;
    let signature = Signature::from_slice(&sig[10..]).map_err(|_| Error::BadSignatureFile)?;
    match &sig[..2] {
        b"ED" => {
            let digest = blake2b_simd::Params::new().hash_length(64).hash(data);
            public.verify(digest.as_bytes(), &signature)
        }
        b"Ed" => public.verify(data, &signature),
        _ => return Err(Error::UnknownAlgorithm),
    }
    .map_err(|_| Error::InvalidSignature)?;

    let global = b64(lines[3]).ok_or(Error::BadSignatureFile)?;
    let global = Signature::from_slice(&global).map_err(|_| Error::BadSignatureFile)?;
    let mut msg = Vec::with_capacity(64 + trusted.len());
    msg.extend_from_slice(&sig[10..]);
    msg.extend_from_slice(trusted.as_bytes());
    public.verify(&msg, &global).map_err(|_| Error::InvalidTrustedComment)?;
    Ok(trusted.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    // tools/distros/minisign.py 用测试用的一次性密钥签出来的（和正式密钥无关），三份都用 tools/minisign-verify.py 互验过
    const PUB: &str = include_str!("../testdata/pub.txt");
    const DATA: &[u8] = include_bytes!("../testdata/data.txt");
    const SIG_ED: &str = include_str!("../testdata/data.txt.minisig");
    const SIG_LEGACY: &str = include_str!("../testdata/legacy.minisig");

    #[test]
    fn verifies_prehashed_and_legacy() {
        let t = verify(PUB.trim(), DATA, SIG_ED).unwrap();
        assert!(t.starts_with("timestamp:"), "{t}");
        assert!(verify(PUB.trim(), DATA, SIG_LEGACY).is_ok());
    }

    #[test]
    fn rejects_tampered_data() {
        let mut d = DATA.to_vec();
        d[0] ^= 1;
        assert_eq!(verify(PUB.trim(), &d, SIG_ED), Err(Error::InvalidSignature));
        assert_eq!(verify(PUB.trim(), &d, SIG_LEGACY), Err(Error::InvalidSignature));
        assert_eq!(verify(PUB.trim(), &DATA[1..], SIG_ED), Err(Error::InvalidSignature));
    }

    #[test]
    fn rejects_tampered_signature() {
        // 改签名行里的一个字符
        let lines: Vec<&str> = SIG_ED.lines().collect();
        let mut sig = lines[1].to_string();
        let i = 40;
        let c = if sig.as_bytes()[i] == b'A' { 'B' } else { 'A' };
        sig.replace_range(i..i + 1, &c.to_string());
        let bad = format!("{}\n{}\n{}\n{}\n", lines[0], sig, lines[2], lines[3]);
        assert!(verify(PUB.trim(), DATA, &bad).is_err());
    }

    #[test]
    fn rejects_tampered_trusted_comment() {
        let bad = SIG_ED.replace("timestamp:", "timestamp:9");
        assert_eq!(verify(PUB.trim(), DATA, &bad), Err(Error::InvalidTrustedComment));
    }

    #[test]
    fn rejects_other_key() {
        // 换一把公钥：key id 对不上
        let other = "RWSviCSvn1Mulq2IKjwXfE5w35QKk1oqroAC77pamcrqsIEa9eYqqcj8";
        assert_eq!(verify(other, DATA, SIG_ED), Err(Error::KeyIdMismatch));
    }

    #[test]
    fn rejects_garbage() {
        assert_eq!(verify("xx", DATA, SIG_ED), Err(Error::BadPublicKey));
        assert_eq!(verify(PUB.trim(), DATA, ""), Err(Error::BadSignatureFile));
        assert_eq!(verify(PUB.trim(), DATA, "a\nb\nc\nd\n"), Err(Error::BadSignatureFile));
    }

    // ---- 换钥（受信公钥一组）：测试里用固定种子现签，不落任何私钥文件 ----

    fn b64e(data: &[u8]) -> String {
        const T: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        let mut out = String::new();
        for c in data.chunks(3) {
            let n = (c[0] as u32) << 16 | (*c.get(1).unwrap_or(&0) as u32) << 8 | *c.get(2).unwrap_or(&0) as u32;
            for i in 0..4 {
                if i <= c.len() {
                    out.push(T[(n >> (18 - 6 * i) & 63) as usize] as char);
                } else {
                    out.push('=');
                }
            }
        }
        out
    }

    /// 种子 → (minisign 公钥文本, 签名函数)。key id 取种子第一个字节重复 8 次。
    fn test_key(seed: u8) -> (String, impl Fn(&[u8], &str) -> String) {
        let kp = ed25519_compact::KeyPair::from_seed(ed25519_compact::Seed::new([seed; 32]));
        let id = [seed; 8];
        let mut pk = b"Ed".to_vec();
        pk.extend_from_slice(&id);
        pk.extend_from_slice(&kp.pk[..]);
        let sk = kp.sk.clone();
        let sign = move |data: &[u8], trusted: &str| {
            let digest = blake2b_simd::Params::new().hash_length(64).hash(data);
            let sig = sk.sign(digest.as_bytes(), None);
            let mut line = b"ED".to_vec();
            line.extend_from_slice(&id);
            line.extend_from_slice(&sig[..]);
            let mut g = sig[..].to_vec();
            g.extend_from_slice(trusted.as_bytes());
            let global = sk.sign(&g, None);
            format!("untrusted comment: test\n{}\ntrusted comment: {trusted}\n{}\n", b64e(&line), b64e(&global[..]))
        };
        (b64e(&pk), sign)
    }

    #[test]
    fn test_key_roundtrips_through_b64() {
        let (pk, sign) = test_key(1);
        let sig = sign(b"x", "antty distros serial:1");
        assert_eq!(verify(&pk, b"x", &sig).unwrap(), "antty distros serial:1");
    }

    #[test]
    fn accepts_next_key_in_trusted_set() {
        let (current, _) = test_key(1);
        let (next, sign_next) = test_key(2);
        let doc = br#"{"version":1,"serial":2,"distros":[]}"#;
        let sig = sign_next(doc, "antty distros serial:2");
        // 只认当前钥的老 App：拒绝
        assert_eq!(verify(&current, doc, &sig), Err(Error::KeyIdMismatch));
        // 受信公钥里有下一把：接受，顺序无关
        assert!(verify_any(&[&current, &next], doc, &sig).is_ok());
        assert!(verify_any(&[&next, &current], doc, &sig).is_ok());
    }

    #[test]
    fn rejects_unknown_key_even_with_several_trusted() {
        let (current, _) = test_key(1);
        let (next, _) = test_key(2);
        let (_, sign_evil) = test_key(3);
        let doc = b"data";
        assert_eq!(verify_any(&[&current, &next], doc, &sign_evil(doc, "c")), Err(Error::KeyIdMismatch));
    }

    #[test]
    fn same_key_id_but_other_key_is_rejected() {
        // 冒用受信钥的 key id 也没用：按 id 挑出来的公钥验不过
        let (current, _) = test_key(1);
        let (_, sign_evil) = test_key(3);
        let evil = sign_evil(b"data", "c");
        let lines: Vec<&str> = evil.lines().collect();
        let mut raw = b64(lines[1]).unwrap();
        raw[2..10].copy_from_slice(&[1u8; 8]);
        let forged = format!("{}\n{}\n{}\n{}\n", lines[0], b64e(&raw), lines[2], lines[3]);
        assert_eq!(verify_any(&[&current], b"data", &forged), Err(Error::InvalidSignature));
    }

    #[test]
    fn bad_key_in_trusted_set_is_an_error() {
        let (current, sign) = test_key(1);
        assert_eq!(verify_any(&[&current, "xx"], b"d", &sign(b"d", "c")), Err(Error::BadPublicKey));
        assert_eq!(verify_any(&[], b"d", &sign(b"d", "c")), Err(Error::BadPublicKey));
    }
}
