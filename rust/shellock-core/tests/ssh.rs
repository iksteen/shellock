//! SSH sessions against the installed OpenSSH server.

mod common;

use common::{Client, SIZE, Sshd, config, key_login, user};
use shellock_core::keys::{KeySpec, generate_key};
use shellock_core::session::{
    CloseReason, Credentials, PromptKind, Session, SessionEvent, TerminalSize,
};

#[test]
fn logs_in_with_every_key_type() {
    let keys: Vec<_> = [
        KeySpec::Ed25519,
        KeySpec::MlDsa44Ed25519,
        KeySpec::EcdsaP256,
        KeySpec::EcdsaP384,
        KeySpec::EcdsaP521,
        KeySpec::Rsa { bits: 3072 },
    ]
    .into_iter()
    .map(|spec| generate_key(spec).unwrap())
    .collect();
    let lines: Vec<_> = keys.iter().map(|key| key.line()).collect();
    let public: Vec<_> = lines.iter().map(String::as_str).collect();
    let server = Sshd::start(&public, &["ed25519"]);
    for key in &keys {
        let session = Session::connect_ssh(
            server.config(),
            key_login(&key.private_key),
            vec![],
            SIZE,
            vec![],
        );
        let mut client = Client::new(session);
        client.accept_host_key();
        client.expect_connected();
        client.wait_for("READY> ");
        client.type_line("exit 3");
        let (reason, detail) = client.expect_closed();
        assert_eq!(reason, CloseReason::RemoteExit, "{}", key.algorithm);
        assert_eq!(detail, "exit status 3");
    }
    let log = server.log();
    for key in &keys {
        assert!(log.contains(&key.fingerprint), "{}", key.algorithm);
    }
}

#[test]
fn verifies_every_host_key_type_and_prefers_the_known_one() {
    let key = generate_key(KeySpec::Ed25519).unwrap();
    let server = Sshd::start(
        &[&key.line()],
        &["ed25519", "mldsa44-ed25519", "ecdsa", "rsa"],
    );
    let mut presented = Vec::new();
    for known in [
        "",
        "ssh-ed25519",
        "ssh-mldsa44-ed25519",
        "ecdsa-sha2-nistp256",
        "ssh-rsa",
    ] {
        let mut config = server.config();
        config.known_host_algorithms = vec![known.to_owned()];
        let session =
            Session::connect_ssh(config, key_login(&key.private_key), vec![], SIZE, vec![]);
        let mut client = Client::new(session);
        let host_key = client.accept_host_key();
        client.expect_connected();
        client.session.disconnect();
        assert_eq!(client.expect_closed().0, CloseReason::LocalClose);
        let short = host_key.algorithm.trim_start_matches("ssh-");
        let file = match short {
            "ecdsa-sha2-nistp256" => "ecdsa",
            other => other,
        };
        let public = common::path(server.directory.path(), &format!("host_{file}.pub"));
        let expected = std::fs::read_to_string(&public).unwrap();
        assert!(expected.starts_with(&host_key.public_key), "{known}");
        assert!(common::keygen(&["-l", "-f", &public]).contains(&host_key.fingerprint));
        presented.push(host_key.algorithm);
    }
    assert_eq!(
        presented,
        [
            "ssh-mldsa44-ed25519",
            "ssh-ed25519",
            "ssh-mldsa44-ed25519",
            "ecdsa-sha2-nistp256",
            "ssh-rsa"
        ]
    );
}

#[test]
fn refusing_the_host_key_sends_no_credentials() {
    let key = generate_key(KeySpec::Ed25519).unwrap();
    let server = Sshd::start(&[&key.line()], &["ed25519"]);
    let session = Session::connect_ssh(
        server.config(),
        key_login(&key.private_key),
        vec![],
        SIZE,
        vec![],
    );
    let mut client = Client::new(session);
    assert!(matches!(client.next(), SessionEvent::VerifyHostKey { .. }));
    client.session.answer_host_key(false);
    assert_eq!(client.expect_closed().0, CloseReason::HostKeyRejected);
    assert!(!server.log().contains(&key.fingerprint));
}

#[test]
fn resizes_and_runs_snippets_in_order() {
    let key = generate_key(KeySpec::Ed25519).unwrap();
    let server = Sshd::start(&[&key.line()], &["ed25519"]);
    let snippets = vec!["X=one\r".to_owned(), "echo \"<$X>\"; X=two\r".to_owned()];
    let session = Session::connect_ssh(
        server.config(),
        key_login(&key.private_key),
        vec![],
        SIZE,
        snippets,
    );
    let mut client = Client::new(session);
    client.accept_host_key();
    client.expect_connected();
    client.wait_for("<one>");
    client.type_line("echo \"<$X>\" $(stty size)");
    client.wait_for("<two> 24 80");
    client.session.resize(TerminalSize {
        columns: 132,
        rows: 50,
    });
    client.type_line("echo $(stty size) $TERM");
    client.wait_for("50 132 xterm-256color");
    client.session.disconnect();
    assert_eq!(client.expect_closed().0, CloseReason::LocalClose);
    assert!(client.session.next_event().is_none());
}

#[test]
fn large_transfers_in_both_directions_do_not_stall() {
    let key = generate_key(KeySpec::Ed25519).unwrap();
    let server = Sshd::start(&[&key.line()], &["ed25519"]);
    let session = Session::connect_ssh(
        server.config(),
        key_login(&key.private_key),
        vec![],
        SIZE,
        vec![],
    );
    let mut client = Client::new(session);
    client.accept_host_key();
    client.expect_connected();
    client.wait_for("READY> ");
    // Far more than any window or buffer, once the terminal no longer works by line.
    client.type_line("stty raw -echo; echo G''O; head -c 4000000 | wc -c; stty sane; echo DO''NE");
    client.wait_for("GO");
    for _ in 0..400 {
        client.session.write(vec![b'x'; 10_000]);
    }
    client.wait_for("4000000");
    client.wait_for("DONE");
    client.type_line("head -c 8000000 /dev/zero | tr '\\0' y; echo; echo FIN''ISHED");
    client.wait_for("FINISHED");
}

#[test]
fn reports_connection_problems() {
    let nobody = || Credentials {
        username: Some(user()),
        password: None,
        private_key: None,
    };
    let refused = Session::connect_ssh(config("127.0.0.1", 1), nobody(), vec![], SIZE, vec![]);
    assert_eq!(Client::new(refused).expect_closed().0, CloseReason::Network);
    let unknown = Session::connect_ssh(config("host.invalid", 22), nobody(), vec![], SIZE, vec![]);
    let (reason, detail) = Client::new(unknown).expect_closed();
    assert_eq!(reason, CloseReason::Network);
    assert_eq!(detail, "cannot find host host.invalid");

    let server = Sshd::start(&[], &["ed25519"]);
    let mut client = Client::new(Session::connect_ssh(
        server.config(),
        nobody(),
        vec![],
        SIZE,
        vec![],
    ));
    client.accept_host_key();
    // This server only takes keys, so one can be chosen on the spot.
    let only_a_key = PromptKind::Login {
        password: false,
        key: true,
    };
    let key = generate_key(KeySpec::Ed25519).unwrap();
    for _ in 0..3 {
        assert!(matches!(client.next(), SessionEvent::Prompt { kind, .. } if kind == only_a_key));
        client.session.answer_key(key.private_key.clone());
    }
    let (reason, detail) = client.expect_closed();
    assert_eq!(reason, CloseReason::AuthenticationFailed);
    assert_eq!(detail, "the server did not accept the key");
    let wrong = Session::connect_ssh(
        server.config(),
        key_login(&key.private_key),
        vec![],
        SIZE,
        vec![],
    );
    let mut client = Client::new(wrong);
    client.accept_host_key();
    assert!(matches!(
        client.next(),
        SessionEvent::Prompt {
            problem: Some(_),
            ..
        }
    ));
    client.session.answer_prompt(None);
    assert_eq!(client.expect_closed().0, CloseReason::AuthenticationFailed);
}

#[test]
fn a_dying_server_ends_the_session() {
    let key = generate_key(KeySpec::Ed25519).unwrap();
    let server = Sshd::start(&[&key.line()], &["ed25519"]);
    let session = Session::connect_ssh(
        server.config(),
        key_login(&key.private_key),
        vec![],
        SIZE,
        vec![],
    );
    let mut client = Client::new(session);
    client.accept_host_key();
    client.expect_connected();
    client.wait_for("READY> ");
    // The session's own sshd process is the parent of the shell.
    client.type_line("kill -9 $PPID");
    assert_eq!(client.expect_closed().0, CloseReason::Network);
}
