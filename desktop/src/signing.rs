//! The phone's signature on MacroPads actions.
//!
//! The link to the phone is plain HTTP, so anyone on the path could otherwise slip actions into
//! the event stream. At pairing the phone shows its key's fingerprint next to the code; this
//! computer checks the key it receives against it and keeps the key. From then on an action
//! runs only if that key signed it, for this phone, this computer, and the nonce this computer
//! chose for the current event stream (so it can't be replayed on a later connection).
use crate::http::invalid;
use p256::ecdsa::{signature::Verifier, Signature, VerifyingKey};
use serde_json::Value;
use sha2::{Digest, Sha256};
use std::io;

const CROCKFORD: &[u8; 32] = b"0123456789ABCDEFGHJKMNPQRSTVWXYZ";

pub fn unhex(s: &str) -> Option<Vec<u8>> {
    if !s.len().is_multiple_of(2) || !s.bytes().all(|c| c.is_ascii_hexdigit()) {
        return None;
    }
    (0..s.len())
        .step_by(2)
        .map(|i| u8::from_str_radix(&s[i..i + 2], 16).ok())
        .collect()
}

/// The phone key from its uncompressed point in hex (130 characters).
pub fn key(point_hex: &str) -> io::Result<VerifyingKey> {
    unhex(point_hex)
        .filter(|p| p.len() == 65 && p[0] == 4)
        .and_then(|p| VerifyingKey::from_sec1_bytes(&p).ok())
        .ok_or_else(|| invalid("The phone sent an invalid signing key"))
}

/// The first 80 bits of SHA-256(point) in Crockford base32, in four groups, as the phone shows it.
pub fn fingerprint(point: &[u8]) -> String {
    let digest = Sha256::digest(point);
    let mut bits = digest[..10]
        .iter()
        .fold(0u128, |a, b| (a << 8) | *b as u128);
    let mut chars = [0u8; 16];
    for c in chars.iter_mut().rev() {
        *c = CROCKFORD[(bits & 31) as usize];
        bits >>= 5;
    }
    let s = String::from_utf8_lossy(&chars).into_owned();
    format!("{}-{}-{}-{}", &s[..4], &s[4..8], &s[8..12], &s[12..])
}

/// A fingerprint as someone typed it: any case, with or without dashes or spaces, and the
/// letters Crockford base32 reads as digits (O → 0, I and L → 1). None if it can't be one.
pub fn normalize_fingerprint(typed: &str) -> Option<String> {
    let mut out = String::new();
    for c in typed.chars() {
        let c = match c.to_ascii_uppercase() {
            '-' | ' ' => continue,
            'O' => '0',
            'I' | 'L' => '1',
            c => c,
        };
        if !CROCKFORD.contains(&(c as u8)) || !c.is_ascii() {
            return None;
        }
        out.push(c);
    }
    (out.len() == 16).then(|| {
        format!(
            "{}-{}-{}-{}",
            &out[..4],
            &out[4..8],
            &out[8..12],
            &out[12..]
        )
    })
}

/// What a signed action must say about where it came from and where it goes.
pub struct Expect<'a> {
    pub phone_id: &'a str,
    pub computer_id: &'a str,
    pub nonce: &'a str,
    pub id: &'a str,
}

/// The action inside [signed], if [sig] (raw r ‖ s, hex) is the phone's signature of exactly
/// those bytes and they name this phone, this computer, this stream's nonce and this id.
pub fn verify(key: &VerifyingKey, signed: &str, sig: &str, expect: &Expect) -> io::Result<Value> {
    let refused = |why: &str| {
        invalid(format!(
            "Refused an action not signed by your phone ({why})"
        ))
    };
    let sig = unhex(sig)
        .filter(|s| s.len() == 64)
        .and_then(|s| Signature::from_slice(&s).ok())
        .ok_or_else(|| refused("no valid signature"))?;
    key.verify(signed.as_bytes(), &sig)
        .map_err(|_| refused("the signature doesn't match"))?;
    let payload: Value = serde_json::from_str(signed).map_err(|_| refused("unreadable"))?;
    let field = |k: &str| payload[k].as_str().unwrap_or_default();
    if payload["v"] != 1 {
        return Err(refused("unknown version"));
    }
    if field("phone") != expect.phone_id || field("computer") != expect.computer_id {
        return Err(refused("meant for another computer"));
    }
    if field("nonce") != expect.nonce || field("id") != expect.id {
        return Err(refused("replayed"));
    }
    match payload.get("action") {
        Some(a) if a.is_object() => Ok(a.clone()),
        _ => Err(refused("no action")),
    }
}

/// A random nonce for one event stream (32 hex characters).
pub fn nonce() -> io::Result<String> {
    Ok(crate::platform::random_token()?[..32].to_owned())
}

#[cfg(test)]
mod tests {
    use super::*;

    // Made with the JDK's EC code; the phone's tests check the same vector
    // (app/src/test/java/dev/homedroid/DesktopSigningCoreTest.kt).
    const POINT: &str = "0490a4836efa00e65375f82d8188951880c43f8b4a2d50cf31a6ed8e4c02f3ab2e95d49f1e5ff5acb0fba8b5c87c32e413d959bbc19e5f0bed86e1f0f589ee3d7c";
    const SIG: &str = "a2b5901c35a531cbf98215ffee506a17446c719d256b9919c284a5fc30f01867195d9bad54550daa9fc466474047c2e1479ba1153e980ac9c2816e25cb32fb00";
    const SIGNED: &str = "{\"v\":1,\"phone\":\"p-1\",\"computer\":\"c-1\",\"nonce\":\"00112233445566778899aabbccddeeff\",\"id\":\"a-1\",\"action\":{\"kind\":\"text\",\"text\":\"h\u{e9}\"}}";
    const OK: Expect = Expect {
        phone_id: "p-1",
        computer_id: "c-1",
        nonce: "00112233445566778899aabbccddeeff",
        id: "a-1",
    };

    #[test]
    fn the_phones_signature_and_fingerprint_check_out() {
        let k = key(POINT).unwrap();
        assert_eq!(fingerprint(&unhex(POINT).unwrap()), "KFYQ-DE4Z-0XCM-W9NG");
        let action = verify(&k, SIGNED, SIG, &OK).unwrap();
        assert_eq!(action["text"], "h\u{e9}");
    }

    #[test]
    fn anything_else_is_refused() {
        let k = key(POINT).unwrap();
        let err = |signed: &str, sig: &str, e: &Expect| {
            verify(&k, signed, sig, e).unwrap_err().to_string()
        };
        assert!(err(&SIGNED.replace("h\u{e9}", "he"), SIG, &OK).contains("doesn't match"));
        let mut flipped = SIG.to_owned();
        flipped.replace_range(0..1, "b");
        assert!(err(SIGNED, &flipped, &OK).contains("doesn't match"));
        assert!(err(SIGNED, "", &OK).contains("no valid signature"));
        assert!(err(
            SIGNED,
            SIG,
            &Expect {
                computer_id: "c-2",
                ..OK
            }
        )
        .contains("another computer"));
        assert!(err(
            SIGNED,
            SIG,
            &Expect {
                phone_id: "p-2",
                ..OK
            }
        )
        .contains("another computer"));
        assert!(err(
            SIGNED,
            SIG,
            &Expect {
                nonce: "ffeeddccbbaa99887766554433221100",
                ..OK
            }
        )
        .contains("replayed"));
        assert!(err(SIGNED, SIG, &Expect { id: "a-2", ..OK }).contains("replayed"));
        assert!(key("04").is_err() && key(&"0".repeat(130)).is_err());
    }

    #[test]
    fn fingerprints_can_be_typed_loosely() {
        assert_eq!(
            normalize_fingerprint("kfyq de4z oxcm w9ng").as_deref(),
            Some("KFYQ-DE4Z-0XCM-W9NG")
        );
        assert_eq!(
            normalize_fingerprint("KFYQDE4Z0XCMW9NG").as_deref(),
            Some("KFYQ-DE4Z-0XCM-W9NG")
        );
        assert_eq!(
            normalize_fingerprint("ilIL-0000-0000-0000").as_deref(),
            Some("1111-0000-0000-0000")
        );
        for bad in [
            "",
            "KFYQ-DE4Z-0XCM",
            "KFYQ-DE4Z-0XCM-W9NG-1",
            "KFYU-DE4Z-0XCM-W9NG",
            "KFYQ-DE4Z-0XCM-W9N\u{e9}",
        ] {
            assert_eq!(normalize_fingerprint(bad), None, "{bad}");
        }
    }
}
