//! Key handling, checked against `ssh-keygen`.

mod common;

use common::{keygen, path};
use shellock_core::keys::{KeyError, KeySpec, export_key, generate_key, import_key};
use tempfile::TempDir;

const SPECS: [(KeySpec, &str); 6] = [
    (KeySpec::Ed25519, "ssh-ed25519"),
    (KeySpec::MlDsa44Ed25519, "ssh-mldsa44-ed25519"),
    (KeySpec::EcdsaP256, "ecdsa-sha2-nistp256"),
    (KeySpec::EcdsaP384, "ecdsa-sha2-nistp384"),
    (KeySpec::EcdsaP521, "ecdsa-sha2-nistp521"),
    (KeySpec::Rsa { bits: 3072 }, "ssh-rsa"),
];

fn write_key(file: &str, contents: &[u8]) {
    use std::os::unix::fs::OpenOptionsExt;
    let mut options = std::fs::OpenOptions::new();
    let mut file = options
        .write(true)
        .create_new(true)
        .mode(0o600)
        .open(file)
        .unwrap();
    std::io::Write::write_all(&mut file, contents).unwrap();
}

#[test]
fn openssh_reads_generated_and_exported_keys() {
    let directory = TempDir::new().unwrap();
    for (spec, algorithm) in SPECS {
        let key = generate_key(spec, "phone".to_owned()).unwrap();
        assert_eq!(key.algorithm, algorithm);
        assert_eq!(key.comment, "phone");
        let file = path(directory.path(), algorithm);
        write_key(&file, &key.private_key);
        assert_eq!(keygen(&["-y", "-f", &file]).trim(), key.public_key.trim());
        assert!(keygen(&["-l", "-f", &file]).contains(&key.fingerprint));

        let exported = export_key(key.private_key.clone(), "geheim".to_owned()).unwrap();
        let file = format!("{file}.exported");
        write_key(&file, exported.as_bytes());
        let public = keygen(&["-y", "-P", "geheim", "-f", &file]);
        assert_eq!(public.trim(), key.public_key.trim());

        let import = |passphrase: Option<&str>| {
            import_key(exported.clone().into_bytes(), passphrase.map(str::to_owned))
        };
        assert_eq!(import(None).err(), Some(KeyError::PassphraseRequired));
        assert_eq!(import(Some("nee")).err(), Some(KeyError::WrongPassphrase));
        let again = import(Some("geheim")).unwrap();
        assert_eq!(again.fingerprint, key.fingerprint);
        assert_eq!(again.comment, "phone");
    }
}

#[test]
fn imports_keys_made_by_openssh_in_every_format() {
    let directory = TempDir::new().unwrap();
    let cases: &[(&str, &[&str])] = &[
        ("ed25519", &["-t", "ed25519"]),
        ("mldsa", &["-t", "mldsa44-ed25519"]),
        ("rsa", &["-t", "rsa", "-b", "2048"]),
        ("rsa-pem", &["-t", "rsa", "-b", "2048", "-m", "PEM"]),
        ("rsa-pkcs8", &["-t", "rsa", "-b", "2048", "-m", "PKCS8"]),
        ("ecdsa", &["-t", "ecdsa", "-b", "256"]),
        ("ecdsa-pem", &["-t", "ecdsa", "-b", "384", "-m", "PEM"]),
        ("ecdsa-pkcs8", &["-t", "ecdsa", "-b", "521", "-m", "PKCS8"]),
    ];
    let mut failures = Vec::new();
    for (name, arguments) in cases {
        for passphrase in ["", "geheim"] {
            let file = path(directory.path(), &format!("{name}{passphrase}"));
            let fixed = ["-q", "-C", "laptop", "-N", passphrase, "-f", &file];
            keygen(&[&fixed[..], arguments].concat());
            let expected = keygen(&["-l", "-f", &format!("{file}.pub")]);
            let contents = std::fs::read_to_string(&file).unwrap();
            // As pasted on a phone.
            let contents = format!("  \n{}", contents.replace('\n', "\r\n")).into_bytes();
            if *name == "ecdsa-pem" && !passphrase.is_empty() {
                let error = import_key(contents, Some(passphrase.to_owned())).err();
                assert_eq!(error, Some(KeyError::UnsupportedProtection));
                continue;
            }
            if !passphrase.is_empty() {
                let error = import_key(contents.clone(), None).err();
                assert_eq!(error, Some(KeyError::PassphraseRequired), "{name}");
            }
            match import_key(contents, Some(passphrase.to_owned())) {
                Ok(key) => assert!(expected.contains(&key.fingerprint), "{name}"),
                Err(error) => failures.push(format!("{name} {passphrase:?}: {error}")),
            }
        }
    }
    assert!(failures.is_empty(), "{failures:#?}");
}

#[test]
fn rejects_weak_unsupported_and_damaged_keys() {
    let directory = TempDir::new().unwrap();
    let file = path(directory.path(), "weak");
    keygen(&["-q", "-t", "rsa", "-b", "1024", "-N", "", "-f", &file]);
    let import = |contents: Vec<u8>| import_key(contents, None).err();
    assert_eq!(
        import(std::fs::read(&file).unwrap()),
        Some(KeyError::TooWeak { bits: 1024 })
    );
    let public = std::fs::read(format!("{file}.pub")).unwrap();
    assert_eq!(import(public), Some(KeyError::UnknownFormat));
    assert_eq!(import(b"hello".to_vec()), Some(KeyError::UnknownFormat));
    assert_eq!(import(vec![0xff; 40]), Some(KeyError::UnknownFormat));

    let weak = generate_key(KeySpec::Rsa { bits: 2048 }, String::new()).err();
    assert_eq!(weak, Some(KeyError::TooWeak { bits: 2048 }));
    let key = generate_key(KeySpec::Ed25519, String::new()).unwrap();
    let unprotected = export_key(key.private_key, String::new()).err();
    assert_eq!(unprotected, Some(KeyError::EmptyPassphrase));
}
