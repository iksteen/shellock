//! Runs the installed OpenSSH server as the current user, with throwaway keys.
#![allow(dead_code)]

use std::net::TcpListener;
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::Arc;
use std::time::{Duration, Instant};

use shellock_core::session::{CloseReason, Credentials, Session, SessionEvent, TerminalSize};
use shellock_core::ssh::SshConfig;
use tempfile::TempDir;

pub const SIZE: TerminalSize = TerminalSize {
    columns: 80,
    rows: 24,
};

pub struct Sshd {
    pub port: u16,
    pub directory: TempDir,
    process: Child,
}

impl Drop for Sshd {
    fn drop(&mut self) {
        let _ = self.process.kill();
        let _ = self.process.wait();
    }
}

pub fn keygen(arguments: &[&str]) -> String {
    let output = Command::new("ssh-keygen").args(arguments).output().unwrap();
    assert!(
        output.status.success(),
        "ssh-keygen {arguments:?}: {}",
        String::from_utf8_lossy(&output.stderr)
    );
    String::from_utf8(output.stdout).unwrap()
}

pub fn path(directory: &Path, name: &str) -> String {
    directory.join(name).to_str().unwrap().to_owned()
}

fn free_port() -> u16 {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    listener.local_addr().unwrap().port()
}

impl Sshd {
    pub fn start(authorized_keys: &[&str], host_key_types: &[&str]) -> Self {
        Self::start_with(authorized_keys, host_key_types, "")
    }

    /// `extra`: more lines for `sshd_config`.
    pub fn start_with(authorized_keys: &[&str], host_key_types: &[&str], extra: &str) -> Self {
        let directory = TempDir::new().unwrap();
        let root = directory.path();
        std::fs::write(root.join("authorized_keys"), authorized_keys.join("\n")).unwrap();
        // As in a real home directory, but never the one of whoever runs the tests.
        std::fs::create_dir_all(root.join("home/.ssh")).unwrap();
        std::os::unix::fs::symlink(
            root.join("authorized_keys"),
            root.join("home/.ssh/authorized_keys"),
        )
        .unwrap();
        // A predictable shell, independent of the user's own configuration.
        let home = format!("#!/bin/sh\nexport HOME='{}/home'\n", root.display());
        std::fs::write(
            root.join("shell"),
            home + "cd /\ncase \"$SSH_ORIGINAL_COMMAND\" in */sftp-server) cd \"$HOME\";; esac\nif [ -n \"$SSH_ORIGINAL_COMMAND\" ]; then exec /bin/sh -c \"$SSH_ORIGINAL_COMMAND\"; fi\nPS1='READY> ' exec /bin/sh -i\n",
        )
        .unwrap();
        let mut config = format!(
            "ListenAddress 127.0.0.1\nListenAddress ::1\nPidFile none\n\
             AuthorizedKeysFile {0}/authorized_keys\nStrictModes no\nUsePAM no\n\
             PasswordAuthentication no\nKbdInteractiveAuthentication no\n\
             ForceCommand /bin/sh {0}/shell\n",
            root.display()
        );
        // The forced shell runs it, as SSH_ORIGINAL_COMMAND. `extra` may bring its own.
        if !extra.contains("Subsystem sftp")
            && let Some(sftp) = [
                "/usr/lib/ssh/sftp-server",
                "/usr/libexec/openssh/sftp-server",
                "/usr/lib/openssh/sftp-server",
            ]
            .into_iter()
            .find(|program| Path::new(program).exists())
        {
            config.push_str(&format!("Subsystem sftp {sftp}\n"));
        }
        for kind in host_key_types {
            let file = path(root, &format!("host_{kind}"));
            keygen(&["-q", "-t", kind, "-N", "", "-f", &file]);
            config.push_str(&format!("HostKey {file}\n"));
        }
        config.push_str(extra);
        let program = ["/usr/bin/sshd", "/usr/sbin/sshd"]
            .into_iter()
            .map(PathBuf::from)
            .find(|program| program.exists())
            .expect("sshd is installed");
        // Another test may take the same free port before sshd does; then try another.
        for _ in 0..10 {
            let port = free_port();
            std::fs::write(root.join("sshd_config"), format!("{config}Port {port}\n")).unwrap();
            let mut process = Command::new(&program)
                .args(["-D", "-e", "-f", &path(root, "sshd_config")])
                .stderr(Stdio::from(
                    std::fs::File::create(root.join("log")).unwrap(),
                ))
                .spawn()
                .unwrap();
            // Its own message, as a connection might reach another test's server.
            let listening = format!("Server listening on 127.0.0.1 port {port}.");
            let deadline = Instant::now() + Duration::from_secs(5);
            loop {
                let log = std::fs::read_to_string(root.join("log")).unwrap_or_default();
                if log.contains(&listening) {
                    return Self {
                        port,
                        directory,
                        process,
                    };
                }
                // It goes on with only one of its addresses.
                if log.contains("Address already in use") {
                    let _ = process.kill();
                }
                if process.try_wait().unwrap().is_some() {
                    break;
                }
                assert!(Instant::now() < deadline, "sshd did not start: {log}");
                std::thread::sleep(Duration::from_millis(20));
            }
        }
        panic!("sshd did not find a free port")
    }

    pub fn log(&self) -> String {
        std::fs::read_to_string(self.directory.path().join("log")).unwrap_or_default()
    }

    pub fn config(&self) -> SshConfig {
        config("127.0.0.1", self.port)
    }
}

pub fn config(host: &str, port: u16) -> SshConfig {
    SshConfig {
        host: host.to_owned(),
        port,
        known_host_algorithms: Vec::new(),
    }
}

pub fn key_login(private_key: &[u8]) -> Credentials {
    Credentials {
        username: Some(user()),
        password: None,
        private_key: Some(private_key.to_vec()),
    }
}

pub fn user() -> String {
    let output = Command::new("id").arg("-un").output().unwrap();
    String::from_utf8(output.stdout).unwrap().trim().to_owned()
}

/// Reads events on a thread of its own, as the app does.
pub struct Client {
    pub session: Arc<Session>,
    events: std::sync::mpsc::Receiver<SessionEvent>,
    pub output: String,
}

impl Client {
    pub fn new(session: Arc<Session>) -> Self {
        let (sender, events) = std::sync::mpsc::channel();
        let source = session.clone();
        std::thread::spawn(move || {
            while let Some(event) = source.next_event() {
                if sender.send(event).is_err() {
                    return;
                }
            }
        });
        Self {
            session,
            events,
            output: String::new(),
        }
    }

    /// The next event that is not output or a status message.
    pub fn next(&mut self) -> SessionEvent {
        loop {
            match self.event(Duration::from_secs(20)) {
                SessionEvent::Output { data } => {
                    self.output.push_str(&String::from_utf8_lossy(&data));
                }
                SessionEvent::Status { .. } => {}
                other => return other,
            }
        }
    }

    fn event(&mut self, timeout: Duration) -> SessionEvent {
        self.events
            .recv_timeout(timeout)
            .unwrap_or_else(|_| panic!("no event; output so far: {:?}", self.output))
    }

    pub fn accept_host_key(&mut self) -> shellock_core::session::HostKey {
        match self.next() {
            SessionEvent::VerifyHostKey { key, .. } => {
                self.session.answer_host_key(true);
                key
            }
            other => panic!("expected a host key, got {other:?}"),
        }
    }

    pub fn expect_connected(&mut self) {
        let event = self.next();
        assert_eq!(event, SessionEvent::Connected);
    }

    pub fn expect_closed(&mut self) -> (CloseReason, String) {
        match self.next() {
            SessionEvent::Closed { reason, detail } => (reason, detail),
            other => panic!("expected the end, got {other:?}"),
        }
    }

    /// Waits until `text` shows up, and forgets everything up to and including it.
    pub fn wait_for(&mut self, text: &str) {
        self.read_until(text);
    }

    /// Like [`Self::wait_for`], and returns what came before `text`.
    pub fn read_until(&mut self, text: &str) -> String {
        let deadline = Instant::now() + Duration::from_secs(20);
        loop {
            if let Some(index) = self.output.find(text) {
                let before = self.output[..index].to_owned();
                self.output.drain(..index + text.len());
                return before;
            }
            match self.event(deadline.saturating_duration_since(Instant::now())) {
                SessionEvent::Output { data } => {
                    self.output.push_str(&String::from_utf8_lossy(&data));
                }
                SessionEvent::Closed { reason, detail } => panic!(
                    "closed ({reason:?}, {detail}) while waiting for {text:?}: {:?}",
                    self.output
                ),
                _ => {}
            }
        }
    }

    pub fn type_line(&self, line: &str) {
        self.session.write(format!("{line}\r").into_bytes());
    }
}
