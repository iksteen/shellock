//! Generating, importing and exporting SSH keys.

use russh::keys::key::safe_rng;
use russh::keys::ssh_key::LineEnding;
use russh::keys::ssh_key::private::{KeypairData, RsaKeypair};
use russh::keys::{Algorithm, EcdsaCurve, HashAlg, PrivateKey, decode_secret_key};
use zeroize::Zeroizing;

/// Smallest RSA key we generate.
const MIN_GENERATED_RSA_BITS: u32 = 3072;
const MAX_GENERATED_RSA_BITS: u32 = 8192;
/// Smallest RSA key we accept from elsewhere.
const MIN_IMPORTED_RSA_BITS: u32 = 2048;

#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum KeySpec {
    Ed25519,
    /// Post-quantum hybrid; needs OpenSSH 10.6 or newer on the server.
    MlDsa44Ed25519,
    EcdsaP256,
    EcdsaP384,
    EcdsaP521,
    Rsa {
        bits: u32,
    },
}

/// A usable private key with everything the app shows about it.
#[derive(uniffi::Record)]
pub struct KeyMaterial {
    /// Unencrypted OpenSSH format, without a comment. The app must only store this encrypted.
    pub private_key: Vec<u8>,
    pub algorithm: String,
    /// Base64 of the key alone: the part between the algorithm and the comment.
    pub public_key: String,
    /// Only for RSA, where it varies.
    pub bits: Option<u32>,
    pub fingerprint: String,
    /// What an imported key was called.
    pub comment: String,
}

impl KeyMaterial {
    /// The line for `authorized_keys`.
    pub fn line(&self) -> String {
        format!("{} {} {}", self.algorithm, self.public_key, self.comment)
            .trim_end()
            .to_owned()
    }
}

#[derive(Debug, PartialEq, Eq, thiserror::Error, uniffi::Error)]
pub enum KeyError {
    #[error("this key is protected by a passphrase")]
    PassphraseRequired,
    #[error("the passphrase is not correct")]
    WrongPassphrase,
    #[error("this is not a private key in a supported format")]
    UnknownFormat,
    #[error("this old passphrase protection is not supported; convert the key with ssh-keygen -p")]
    UnsupportedProtection,
    #[error("{algorithm} keys are not supported")]
    UnsupportedAlgorithm { algorithm: String },
    #[error("a {bits}-bit RSA key is too weak")]
    TooWeak { bits: u32 },
    #[error("a passphrase is required for export")]
    EmptyPassphrase,
    #[error("the key could not be processed")]
    Internal,
}

fn rsa_bits(key: &PrivateKey) -> Option<u32> {
    match key.key_data() {
        KeypairData::Rsa(pair) => Some(pair.key_size()),
        _ => None,
    }
}

fn describe(mut key: PrivateKey) -> Result<KeyMaterial, KeyError> {
    let internal = |_| KeyError::Internal;
    let comment = key.public_key().comment().to_string();
    key.set_comment("");
    let line = key.public_key().to_openssh().map_err(internal)?;
    let (algorithm, data) = line.trim_end().split_once(' ').ok_or(KeyError::Internal)?;
    Ok(KeyMaterial {
        private_key: key
            .to_openssh(LineEnding::LF)
            .map_err(internal)?
            .as_bytes()
            .to_vec(),
        algorithm: algorithm.to_owned(),
        public_key: data.to_owned(),
        bits: rsa_bits(&key),
        fingerprint: key.fingerprint(HashAlg::Sha256).to_string(),
        comment,
    })
}

/// Generates a new key. Slow for RSA: call it off the main thread.
#[uniffi::export]
pub fn generate_key(spec: KeySpec) -> Result<KeyMaterial, KeyError> {
    let mut rng = safe_rng();
    let algorithm = match spec {
        KeySpec::Ed25519 => Algorithm::Ed25519,
        KeySpec::MlDsa44Ed25519 => Algorithm::MlDsa44Ed25519,
        KeySpec::EcdsaP256 => Algorithm::Ecdsa {
            curve: EcdsaCurve::NistP256,
        },
        KeySpec::EcdsaP384 => Algorithm::Ecdsa {
            curve: EcdsaCurve::NistP384,
        },
        KeySpec::EcdsaP521 => Algorithm::Ecdsa {
            curve: EcdsaCurve::NistP521,
        },
        KeySpec::Rsa { bits } => {
            if !(MIN_GENERATED_RSA_BITS..=MAX_GENERATED_RSA_BITS).contains(&bits) {
                return Err(KeyError::TooWeak { bits });
            }
            let pair =
                RsaKeypair::random(&mut rng, bits as usize).map_err(|_| KeyError::Internal)?;
            let key =
                PrivateKey::new(KeypairData::Rsa(pair), "").map_err(|_| KeyError::Internal)?;
            return describe(key);
        }
    };
    describe(PrivateKey::random(&mut rng, algorithm).map_err(|_| KeyError::Internal)?)
}

fn needs_passphrase(text: &str) -> bool {
    if let Ok(key) = PrivateKey::from_openssh(text) {
        return key.is_encrypted();
    }
    text.contains("BEGIN ENCRYPTED PRIVATE KEY")
        || text.contains("Proc-Type: 4,ENCRYPTED")
        || text.lines().any(|line| {
            line.strip_prefix("Encryption:")
                .is_some_and(|cipher| cipher.trim() != "none")
        })
}

/// The text of a key file, the way the key reader wants it.
fn key_text(data: Vec<u8>) -> Result<Zeroizing<String>, KeyError> {
    let data = Zeroizing::new(data);
    let text = std::str::from_utf8(&data)
        .map_err(|_| KeyError::UnknownFormat)?
        .trim_start_matches('\u{feff}')
        .trim();
    // Pasted keys often have CRLF line endings, which the PEM reader does not accept.
    let text = Zeroizing::new(text.replace("\r\n", "\n") + "\n");
    if !text.contains("PRIVATE KEY") && !text.starts_with("PuTTY-User-Key-File-") {
        return Err(KeyError::UnknownFormat);
    }
    Ok(text)
}

/// Whether importing this key takes a passphrase. Quick, and false for anything that is not a key.
#[uniffi::export]
pub fn key_needs_passphrase(data: Vec<u8>) -> bool {
    key_text(data).is_ok_and(|text| needs_passphrase(&text))
}

/// Reads an OpenSSH, PEM, PKCS#8 or PuTTY private key.
#[uniffi::export]
pub fn import_key(data: Vec<u8>, passphrase: Option<String>) -> Result<KeyMaterial, KeyError> {
    let text = key_text(data)?;
    let passphrase = passphrase
        .filter(|text| !text.is_empty())
        .map(Zeroizing::new);
    let encrypted = needs_passphrase(&text);
    // The pre-PKCS#8 OpenSSL scheme, which the key reader only knows for RSA and AES-128.
    if text.contains("Proc-Type: 4,ENCRYPTED")
        && !(text.contains("BEGIN RSA PRIVATE KEY") && text.contains("DEK-Info: AES-128-CBC,"))
    {
        return Err(KeyError::UnsupportedProtection);
    }
    if encrypted && passphrase.is_none() {
        return Err(KeyError::PassphraseRequired);
    }
    let passphrase = passphrase.filter(|_| encrypted);
    let key =
        decode_secret_key(&text, passphrase.as_ref().map(|text| text.as_str())).map_err(|_| {
            if encrypted {
                KeyError::WrongPassphrase
            } else {
                KeyError::UnknownFormat
            }
        })?;

    match key.algorithm() {
        Algorithm::Ed25519
        | Algorithm::Ecdsa { .. }
        | Algorithm::MlDsa44Ed25519
        | Algorithm::MlDsa87P384 => {}
        Algorithm::Rsa { .. } => {
            let bits = rsa_bits(&key).ok_or(KeyError::Internal)?;
            if bits < MIN_IMPORTED_RSA_BITS {
                return Err(KeyError::TooWeak { bits });
            }
        }
        other => {
            return Err(KeyError::UnsupportedAlgorithm {
                algorithm: other.to_string(),
            });
        }
    }
    describe(key)
}

/// Returns the key as a passphrase-protected OpenSSH file.
#[uniffi::export]
pub fn export_key(
    private_key: Vec<u8>,
    passphrase: String,
    comment: String,
) -> Result<String, KeyError> {
    let private_key = Zeroizing::new(private_key);
    let passphrase = Zeroizing::new(passphrase);
    if passphrase.is_empty() {
        return Err(KeyError::EmptyPassphrase);
    }
    let mut key =
        PrivateKey::from_openssh(private_key.as_slice()).map_err(|_| KeyError::UnknownFormat)?;
    // Replaces any that an older version of the app stored with the key.
    key.set_comment(comment);
    let encrypted = key
        .encrypt(&mut safe_rng(), passphrase.as_bytes())
        .map_err(|_| KeyError::Internal)?;
    let text = encrypted
        .to_openssh(LineEnding::LF)
        .map_err(|_| KeyError::Internal)?;
    Ok(text.to_string())
}
