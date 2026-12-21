//! Mosh sessions, started over the installed OpenSSH and mosh servers.

mod common;

use std::time::Duration;

use common::{Client, SIZE, Sshd, key_login};
use shellock_core::keys::{KeyMaterial, KeySpec, generate_key};
use shellock_core::mosh::{LocalEcho, MoshConfig};
use shellock_core::session::{CloseReason, Session, TerminalSize};

fn mosh_config() -> MoshConfig {
    MoshConfig {
        server_command: None,
        port_range: Some("60100:60199".to_owned()),
        local_echo: LocalEcho::Adaptive,
    }
}

fn server() -> (Sshd, KeyMaterial) {
    let key = generate_key(KeySpec::Ed25519).unwrap();
    (Sshd::start(&[&key.line()], &["ed25519"]), key)
}

/// `mosh-server` runs the user's login shell; `exec` replaces it with a known one.
const PLAIN_SHELL: &str = "exec env PS1='READY> ' /bin/sh -i\r";

#[test]
fn pauses_resumes_and_survives_the_loss_of_the_process() {
    let (server, key) = server();
    let session = Session::connect_mosh(
        server.config(),
        mosh_config(),
        key_login(&key.private_key),
        vec![],
        SIZE,
        vec![PLAIN_SHELL.to_owned(), "X=kept\r".to_owned()],
    );
    let mut client = Client::new(session);
    client.accept_host_key();
    client.expect_connected();
    client.wait_for("X=kept");
    client.type_line("echo \"<$X>\"");
    client.wait_for("<kept>");

    // Paused and resumed within the same process.
    assert!(client.session.suspend().is_some());
    std::thread::sleep(Duration::from_millis(500));
    client.session.resume();
    client.type_line("echo AG''AIN");
    client.wait_for("AGAIN");
    client.session.network_changed();
    client.type_line("echo MOV''ED");
    client.wait_for("MOVED");

    // The process disappears without saying goodbye to the server.
    let snapshot = client.session.suspend().unwrap();
    std::mem::forget(client);
    let size = TerminalSize {
        columns: 100,
        rows: 30,
    };
    let mut client = Client::new(Session::restore_mosh(snapshot, mosh_config(), size));
    client.expect_connected();
    client.wait_for("<kept>");
    client.type_line("echo \"[$X]\" $(stty size)");
    client.wait_for("[kept] 30 100");
    client.type_line("exit");
    assert_eq!(client.expect_closed().0, CloseReason::RemoteExit);
}

#[test]
fn a_pause_while_starting_gives_a_snapshot_once_connected() {
    let (server, key) = server();
    let login = key_login(&key.private_key);
    let session =
        Session::connect_mosh(server.config(), mosh_config(), login, vec![], SIZE, vec![]);
    let mut client = Client::new(session);
    client.accept_host_key();
    assert!(client.session.suspend().is_none(), "nothing to save yet");
    client.expect_connected();
    // The app asks again on that event, also when it is still in the background.
    let snapshot = client.session.suspend().expect("a snapshot");
    std::mem::forget(client);
    let mut client = Client::new(Session::restore_mosh(snapshot, mosh_config(), SIZE));
    client.expect_connected();
    client.type_line("exec env PS1='READY> ' /bin/sh -i");
    client.type_line("echo AL''IVE");
    client.wait_for("ALIVE");
    client.type_line("exit");
    assert_eq!(client.expect_closed().0, CloseReason::RemoteExit);
}

#[test]
fn closing_ends_the_remote_server() {
    let (server, key) = server();
    let snippets = vec![PLAIN_SHELL.to_owned(), "echo \"<$PPID>\"\r".to_owned()];
    let session = Session::connect_mosh(
        server.config(),
        mosh_config(),
        key_login(&key.private_key),
        vec![],
        SIZE,
        snippets,
    );
    let mut client = Client::new(session);
    client.accept_host_key();
    client.expect_connected();
    client.wait_for("\"<$PPID>\"");
    client.wait_for("<");
    client.wait_for(">");
    client.session.disconnect();
    assert_eq!(client.expect_closed().0, CloseReason::LocalClose);
}

#[test]
fn explains_a_missing_mosh_server() {
    let (server, key) = server();
    let config = MoshConfig {
        server_command: Some("/nonexistent/mosh-server".to_owned()),
        ..mosh_config()
    };
    let login = key_login(&key.private_key);
    let session = Session::connect_mosh(server.config(), config, login, vec![], SIZE, vec![]);
    let mut client = Client::new(session);
    client.accept_host_key();
    let (reason, detail) = client.expect_closed();
    assert_eq!(reason, CloseReason::MoshUnavailable);
    assert!(detail.contains("not installed"), "{detail}");
}
