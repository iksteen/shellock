//! Mosh sessions, started over the installed OpenSSH and mosh servers.

mod common;

use std::process::Command;
use std::time::{Duration, Instant};

use common::{Client, SIZE, Sshd, key_login};
use shellock_core::keys::{KeyMaterial, KeySpec, generate_key};
use shellock_core::mosh::{LocalEcho, MoshConfig};
use shellock_core::session::{CloseReason, Session, SessionEvent, TerminalSize};

fn mosh_config() -> MoshConfig {
    MoshConfig {
        server_command: None,
        port_range: Some("60100:60199".to_owned()),
        all_addresses: false,
        timeout_hours: None,
        command: None,
        local_echo: LocalEcho::Adaptive,
    }
}

fn server() -> (Sshd, KeyMaterial) {
    let key = generate_key(KeySpec::Ed25519).unwrap();
    (Sshd::start(&[&key.line()], &["ed25519"]), key)
}

/// `mosh-server` runs the user's login shell; `exec` replaces it with a known one.
const PLAIN_SHELL: &str = "exec env PS1='READY> ' /bin/sh -i\r";

/// Shows the process ID of `mosh-server`, for [`MoshServer::of`].
const SHOW_SERVER: &str = "echo \"<$PPID>\"\r";

/// The `mosh-server` process of a session. Killed at the end of the test if it is still there.
struct MoshServer(u32);

impl MoshServer {
    fn of(client: &mut Client) -> Self {
        client.wait_for("\"<$PPID>\"");
        client.wait_for("<");
        let server = Self(client.read_until(">").parse().unwrap());
        assert!(server.is_running());
        server
    }

    /// Also checks the name, in case the ID was given to another process.
    fn is_running(&self) -> bool {
        std::fs::read_to_string(format!("/proc/{}/stat", self.0))
            .is_ok_and(|stat| stat.contains("(mosh-server)") && !stat.contains(") Z "))
    }

    fn signal(&self, signal: &str) {
        let id = self.0.to_string();
        let status = Command::new("kill").args(["-s", signal, &id]).status();
        assert!(status.unwrap().success());
    }

    fn expect_exit(&self) {
        let deadline = Instant::now() + Duration::from_secs(5);
        while self.is_running() {
            assert!(Instant::now() < deadline, "mosh-server is still running");
            std::thread::sleep(Duration::from_millis(20));
        }
    }
}

impl Drop for MoshServer {
    fn drop(&mut self) {
        if self.is_running() {
            self.signal("KILL");
        }
    }
}

/// All addresses of this process's UDP sockets, as `/proc/net/udp` and `udp6` write them.
fn udp_addresses(process: u32) -> Vec<String> {
    let sockets: Vec<String> = std::fs::read_dir(format!("/proc/{process}/fd"))
        .unwrap()
        .filter_map(|entry| std::fs::read_link(entry.ok()?.path()).ok())
        .filter_map(|link| {
            let link = link.to_str()?.strip_prefix("socket:[")?;
            Some(link.strip_suffix(']')?.to_owned())
        })
        .collect();
    ["/proc/net/udp", "/proc/net/udp6"]
        .iter()
        .flat_map(|table| {
            let table = std::fs::read_to_string(table).unwrap();
            let rows = table.lines().skip(1).map(str::to_owned);
            rows.collect::<Vec<_>>()
        })
        .filter_map(|row| {
            let columns: Vec<&str> = row.split_whitespace().collect();
            let ours = sockets.iter().any(|socket| socket == columns[9]);
            ours.then(|| columns[1].split(':').next().unwrap().to_owned())
        })
        .collect()
}

#[test]
fn listens_everywhere_with_a_time_limit_and_a_command() {
    let (server, key) = server();
    let config = MoshConfig {
        all_addresses: true,
        timeout_hours: Some(2),
        command: Some("X='a  b'; echo \"[$X]\"; exec env PS1='READY> ' /bin/sh -i".to_owned()),
        ..mosh_config()
    };
    let login = key_login(&key.private_key);
    let snippets = vec![SHOW_SERVER.to_owned()];
    let session = Session::connect_mosh(server.config(), config, login, vec![], SIZE, snippets);
    let mut client = Client::new(session);
    client.accept_host_key();
    client.expect_connected();
    client.wait_for("[a  b]");
    let mosh_server = MoshServer::of(&mut client);
    assert_eq!(udp_addresses(mosh_server.0), ["0".repeat(32)]);
    let environment = std::fs::read(format!("/proc/{}/environ", mosh_server.0)).unwrap();
    let environment = String::from_utf8_lossy(&environment).into_owned();
    assert!(
        environment
            .split('\0')
            .any(|variable| variable == "MOSH_SERVER_NETWORK_TMOUT=7200")
    );
    client.session.disconnect();
    assert_eq!(client.expect_closed().0, CloseReason::LocalClose);
    mosh_server.expect_exit();
}

#[test]
fn follows_the_server_to_another_address() {
    let (server, key) = server();
    // On the first server only one address works, on the second all do.
    for all_addresses in [false, true] {
        let config = MoshConfig {
            all_addresses,
            ..mosh_config()
        };
        let mut client = Client::new(Session::connect_mosh(
            server.config(),
            config.clone(),
            key_login(&key.private_key),
            vec![],
            SIZE,
            vec![PLAIN_SHELL.to_owned(), SHOW_SERVER.to_owned()],
        ));
        client.accept_host_key();
        client.expect_connected();
        let mosh_server = MoshServer::of(&mut client);
        client.session.follow("127.0.0.2".to_owned());
        client.type_line("echo FOLL''OWED");
        client.wait_for("FOLLOWED");

        // The same for a saved session, also if it is only restored to be closed.
        let snapshot = client.session.suspend().unwrap();
        std::mem::forget(client);
        let host = Some("127.0.0.3".to_owned());
        let session = Session::restore_mosh(snapshot, config, host, SIZE);
        session.disconnect();
        assert_eq!(closed(&mut Client::new(session)), CloseReason::LocalClose);
        mosh_server.expect_exit();
    }
}

/// Why the session ended, whether or not it was still connecting.
fn closed(client: &mut Client) -> CloseReason {
    loop {
        match client.next() {
            SessionEvent::Closed { reason, .. } => return reason,
            SessionEvent::Connected | SessionEvent::Reachable { .. } => {}
            other => panic!("expected the end, got {other:?}"),
        }
    }
}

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
    let mut client = Client::new(Session::restore_mosh(snapshot, mosh_config(), None, size));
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
    let mut client = Client::new(Session::restore_mosh(snapshot, mosh_config(), None, SIZE));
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
    let snippets = vec![PLAIN_SHELL.to_owned(), SHOW_SERVER.to_owned()];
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
    let mosh_server = MoshServer::of(&mut client);
    client.session.disconnect();
    assert_eq!(client.expect_closed().0, CloseReason::LocalClose);
    mosh_server.expect_exit();
}

#[test]
fn closing_a_restored_session_ends_the_remote_server() {
    let (server, key) = server();
    let mut client = Client::new(Session::connect_mosh(
        server.config(),
        mosh_config(),
        key_login(&key.private_key),
        vec![],
        SIZE,
        vec![PLAIN_SHELL.to_owned(), SHOW_SERVER.to_owned()],
    ));
    client.accept_host_key();
    client.expect_connected();
    let mosh_server = MoshServer::of(&mut client);
    let snapshot = client.session.suspend().unwrap();
    std::mem::forget(client);

    // At once, as the app does: without waiting until it is connected.
    let session = Session::restore_mosh(snapshot, mosh_config(), None, SIZE);
    session.disconnect();
    assert_eq!(closed(&mut Client::new(session)), CloseReason::LocalClose);
    mosh_server.expect_exit();
}

#[test]
fn closing_tells_when_the_remote_server_does_not_answer() {
    let (server, key) = server();
    let mut client = Client::new(Session::connect_mosh(
        server.config(),
        mosh_config(),
        key_login(&key.private_key),
        vec![],
        SIZE,
        vec![PLAIN_SHELL.to_owned(), SHOW_SERVER.to_owned()],
    ));
    client.accept_host_key();
    client.expect_connected();
    let mosh_server = MoshServer::of(&mut client);
    mosh_server.signal("STOP");
    client.session.disconnect();
    assert_eq!(closed(&mut client), CloseReason::LocalCloseUnconfirmed);
    assert!(mosh_server.is_running());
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
