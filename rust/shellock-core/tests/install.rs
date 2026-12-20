//! Adding a public key to an account, against the real OpenSSH server.

mod common;

use common::{Client, SIZE, Sshd, key_login};
use shellock_core::keys::{KeyMaterial, KeySpec, generate_key};
use shellock_core::session::{CloseReason, Session, SessionEvent};

fn key() -> KeyMaterial {
    generate_key(KeySpec::Ed25519, "a 'quoted' $(comment)".to_owned()).unwrap()
}

fn install(server: &Sshd, login: &KeyMaterial, public_key: &str) -> Client {
    let credentials = key_login(&login.private_key);
    let mut client = Client::new(Session::install_key(
        server.config(),
        credentials,
        public_key.to_owned(),
    ));
    client.accept_host_key();
    client
}

fn expect_installed(client: &mut Client, already: bool) {
    expect_result(client, already, Some(true));
}

fn expect_result(client: &mut Client, already: bool, accepted: Option<bool>) {
    let expected = SessionEvent::KeyInstalled { already, accepted };
    assert_eq!(client.next(), expected);
    assert_eq!(client.expect_closed().0, CloseReason::LocalClose);
}

fn authorized_keys(server: &Sshd) -> String {
    std::fs::read_to_string(server.directory.path().join("authorized_keys")).unwrap()
}

#[test]
fn an_installed_key_can_log_in() {
    let (old, new) = (key(), key());
    let server = Sshd::start(&[&old.public_key], &["ed25519"]);
    // The file has no newline at the end, which must not garble either line.
    assert!(!authorized_keys(&server).ends_with('\n'));
    expect_installed(&mut install(&server, &old, &new.public_key), false);
    let expected = format!("{}\n{}\n", old.public_key.trim(), new.public_key.trim());
    assert_eq!(authorized_keys(&server), expected);

    // With the new key, which is not added twice.
    expect_installed(&mut install(&server, &new, &new.public_key), true);
    assert_eq!(authorized_keys(&server), expected);

    let credentials = key_login(&new.private_key);
    let session = Session::connect_ssh(server.config(), credentials, SIZE, vec![]);
    let mut client = Client::new(session);
    client.accept_host_key();
    client.expect_connected();
}

#[test]
fn not_knowing_the_new_key_yet_is_no_problem() {
    let (old, new) = (key(), key());
    let server = Sshd::start(&[&old.public_key], &["ed25519"]);
    // The connection is already set to use the key that is being installed.
    let mut client = install(&server, &new, &new.public_key);
    let SessionEvent::Prompt { problem, .. } = client.next() else {
        panic!("expected a prompt");
    };
    assert_eq!(problem, None);
    // Any other key is a real problem.
    client.session.answer_key(key().private_key);
    let SessionEvent::Prompt { problem, .. } = client.next() else {
        panic!("expected a prompt");
    };
    assert_eq!(
        problem.as_deref(),
        Some("The server did not accept the key")
    );
    client.session.answer_key(old.private_key.clone());
    expect_installed(&mut client, false);
}

#[test]
fn every_type_of_key_can_be_checked() {
    let old = key();
    let server = Sshd::start(&[&old.public_key], &["ed25519"]);
    for spec in [
        KeySpec::Rsa { bits: 3072 },
        KeySpec::EcdsaP256,
        KeySpec::MlDsa44Ed25519,
    ] {
        let new = generate_key(spec, String::new()).unwrap();
        expect_installed(&mut install(&server, &old, &new.public_key), false);
    }
}

#[test]
fn a_disabled_line_does_not_count() {
    let (old, new) = (key(), key());
    let disabled = format!("# {}", new.public_key.trim());
    let server = Sshd::start(&[&old.public_key, &disabled], &["ed25519"]);
    expect_installed(&mut install(&server, &old, &new.public_key), false);
    assert!(authorized_keys(&server).ends_with(&format!("\n{}\n", new.public_key.trim())));
}

#[test]
fn creates_the_directory_when_there_is_none() {
    let (old, new) = (key(), key());
    let server = Sshd::start(&[&old.public_key], &["ed25519"]);
    let directory = server.directory.path().join("home/.ssh");
    std::fs::remove_dir_all(&directory).unwrap();
    // This server reads another file now, which only asking it can reveal.
    let mut client = install(&server, &old, &new.public_key);
    expect_result(&mut client, false, Some(false));
    let written = std::fs::read_to_string(directory.join("authorized_keys")).unwrap();
    assert_eq!(written, format!("{}\n", new.public_key.trim()));
    use std::os::unix::fs::PermissionsExt;
    let mode = |path| std::fs::metadata(path).unwrap().permissions().mode() & 0o777;
    assert_eq!(mode(directory.clone()), 0o700);
    assert_eq!(mode(directory.join("authorized_keys")), 0o600);
}

#[test]
fn explains_what_went_wrong() {
    let old = key();
    let server = Sshd::start(&[&old.public_key], &["ed25519"]);
    let directory = server.directory.path().join("home/.ssh");
    std::fs::remove_dir_all(&directory).unwrap();
    std::fs::write(&directory, "in the way").unwrap();
    let (reason, detail) = install(&server, &old, &key().public_key).expect_closed();
    assert_eq!(reason, CloseReason::Protocol);
    assert!(
        detail.starts_with("the key could not be added: "),
        "{detail}"
    );
    assert!(detail.contains(".ssh"), "{detail}");

    // Refused before connecting: this would add two lines.
    let two = format!("{}\n{}", old.public_key.trim(), key().public_key);
    for wrong in ["", "nonsense", &two] {
        let credentials = key_login(&old.private_key);
        let session = Session::install_key(server.config(), credentials, wrong.to_owned());
        let (_, detail) = Client::new(session).expect_closed();
        assert_eq!(detail, "this is not a public key");
    }
}
