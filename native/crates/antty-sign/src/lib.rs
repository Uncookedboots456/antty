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

/// 验证 [data] 的 minisign 签名 [sig_text]（.minisig 的全文），成功返回可信注释。
pub fn verify(pubkey_b64: &str, data: &[u8], sig_text: &str) -> Result<String, Error> {
    let pk = b64(pubkey_b64).ok_or(Error::BadPublicKey)?;
    if pk.len() != 42 || &pk[..2] != b"Ed" {
        return Err(Error::BadPublicKey);
    }
    let (key_id, public) = (&pk[2..10], &pk[10..]);
    let public = PublicKey::from_slice(public).map_err(|_| Error::BadPublicKey)?;

    let lines: Vec<&str> = sig_text.lines().collect();
    if lines.len() < 4 {
        return Err(Error::BadSignatureFile);
    }
    let trusted = lines[2].strip_prefix("trusted comment: ").ok_or(Error::BadSignatureFile)?;
    let sig = b64(lines[1]).ok_or(Error::BadSignatureFile)?;
    if sig.len() != 74 {
        return Err(Error::BadSignatureFile);
    }
    if &sig[2..10] != key_id {
        return Err(Error::KeyIdMismatch);
    }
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
}
