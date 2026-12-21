//! Connections through jump hosts and proxies, against the installed OpenSSH and mosh servers.

mod common;

use std::io::{BufRead, BufReader, Read, Write};
use std::net::{TcpListener, TcpStream};
use std::os::unix::fs::PermissionsExt;
use std::process::{Child, Command, Stdio};
use std::time::{Duration, Instant};

use common::{Client, SIZE, Sshd, config, key_login, path, user};
use shellock_core::hops::Hop;
use shellock_core::keys::{KeyMaterial, KeySpec, generate_key};
use shellock_core::mosh::{LocalEcho, MoshConfig};
use shellock_core::session::{CloseReason, Credentials, Session, SessionEvent};
use shellock_core::telnet::TelnetConfig;

fn servers(count: usize) -> (Vec<Sshd>, KeyMaterial) {
    let key = generate_key(KeySpec::Ed25519).unwrap();
    let line = key.line();
    let servers = (0..count)
        .map(|_| Sshd::start(&[&line], &["ed25519"]))
        .collect();
    (servers, key)
}

fn jump(server: &Sshd, key: &KeyMaterial) -> Hop {
    Hop::Ssh {
        config: server.config(),
        credentials: key_login(&key.private_key),
    }
}

/// Accepts the next host key, which must be that of hop `hop` on `port`.
fn accept_host_key(client: &mut Client, expected_hop: u32, port: u16) {
    match client.next() {
        SessionEvent::VerifyHostKey { hop, key } => {
            assert_eq!((hop, key.port), (expected_hop, port));
            client.session.answer_host_key(true);
        }
        other => panic!("expected the host key of hop {expected_hop}, got {other:?}"),
    }
}

#[test]
fn reaches_a_shell_through_two_jump_hosts() {
    let (servers, key) = servers(3);
    let hops = vec![jump(&servers[0], &key), jump(&servers[1], &key)];
    let session = Session::connect_ssh(
        servers[2].config(),
        key_login(&key.private_key),
        hops,
        SIZE,
        vec![],
    );
    let mut client = Client::new(session);
    for (hop, server) in servers.iter().enumerate() {
        accept_host_key(&mut client, hop as u32, server.port);
    }
    client.expect_connected();
    client.wait_for("READY> ");
    // The shell runs on the last server, which has its own home directory.
    client.type_line("echo \"[$HOME]\"");
    let home = servers[2].directory.path().join("home");
    client.wait_for(&format!("[{}]", home.display()));
    client.type_line("exit");
    assert_eq!(client.expect_closed().0, CloseReason::RemoteExit);
}

#[test]
fn stops_at_a_jump_host_whose_key_is_refused() {
    let (servers, key) = servers(2);
    let session = Session::connect_ssh(
        servers[1].config(),
        key_login(&key.private_key),
        vec![jump(&servers[0], &key)],
        SIZE,
        vec![],
    );
    let mut client = Client::new(session);
    match client.next() {
        SessionEvent::VerifyHostKey { hop: 0, .. } => client.session.answer_host_key(false),
        other => panic!("expected the jump host's key, got {other:?}"),
    }
    assert_eq!(client.expect_closed().0, CloseReason::HostKeyRejected);
}

#[test]
fn explains_a_jump_host_that_allows_no_tunnels() {
    let key = generate_key(KeySpec::Ed25519).unwrap();
    let strict = Sshd::start_with(&[&key.line()], &["ed25519"], "AllowTcpForwarding no\n");
    let target = Sshd::start(&[&key.line()], &["ed25519"]);
    let session = Session::connect_ssh(
        target.config(),
        key_login(&key.private_key),
        vec![jump(&strict, &key)],
        SIZE,
        vec![],
    );
    let mut client = Client::new(session);
    accept_host_key(&mut client, 0, strict.port);
    let (reason, detail) = client.expect_closed();
    assert_eq!(reason, CloseReason::Network);
    assert!(
        detail.starts_with("127.0.0.1 did not open a tunnel to 127.0.0.1"),
        "{detail}"
    );
}

#[test]
fn runs_telnet_through_a_jump_host() {
    let (servers, key) = servers(1);
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let port = listener.local_addr().unwrap().port();
    let server = std::thread::spawn(move || {
        let (mut stream, _) = listener.accept().unwrap();
        stream
            .set_read_timeout(Some(Duration::from_secs(10)))
            .unwrap();
        stream.write_all(b"welcome\r\n").unwrap();
        let mut line = String::new();
        BufReader::new(&stream).read_line(&mut line).unwrap();
        // Not closed yet: ending the session is up to the client.
        (line, stream)
    });
    let config = TelnetConfig {
        host: "127.0.0.1".to_owned(),
        port,
        auto_login: false,
    };
    let nobody = Credentials {
        username: None,
        password: None,
        private_key: None,
    };
    let hops = vec![jump(&servers[0], &key)];
    let mut client = Client::new(Session::connect_telnet(config, nobody, hops, SIZE, vec![]));
    accept_host_key(&mut client, 0, servers[0].port);
    client.expect_connected();
    client.wait_for("welcome");
    client.type_line("hello");
    let (line, _stream) = server.join().unwrap();
    assert_eq!(line.trim_end(), "hello");
    client.session.disconnect();
    assert_eq!(client.expect_closed().0, CloseReason::LocalClose);
}

fn mosh_config() -> MoshConfig {
    MoshConfig {
        server_command: None,
        port_range: Some("60200:60299".to_owned()),
        all_addresses: false,
        timeout_hours: None,
        command: None,
        local_echo: LocalEcho::Adaptive,
    }
}

#[test]
fn starts_mosh_through_a_jump_host() {
    let (servers, key) = servers(2);
    let session = Session::connect_mosh(
        servers[1].config(),
        mosh_config(),
        key_login(&key.private_key),
        vec![jump(&servers[0], &key)],
        SIZE,
        vec!["exec env PS1='READY> ' /bin/sh -i\r".to_owned()],
    );
    let mut client = Client::new(session);
    accept_host_key(&mut client, 0, servers[0].port);
    accept_host_key(&mut client, 1, servers[1].port);
    client.expect_connected();
    client.wait_for("READY> ");
    client.type_line("echo mosh-$((6*7))");
    client.wait_for("mosh-42");
    client.session.disconnect();
    assert_eq!(client.expect_closed().0, CloseReason::LocalClose);
}

#[test]
fn refuses_mosh_through_a_jump_host_to_a_host_this_device_cannot_find() {
    let (servers, key) = servers(1);
    let session = Session::connect_mosh(
        config("host.invalid", 22),
        mosh_config(),
        key_login(&key.private_key),
        vec![jump(&servers[0], &key)],
        SIZE,
        vec![],
    );
    // Before the jump host is contacted: it would ask about its key first.
    let (reason, detail) = Client::new(session).expect_closed();
    assert_eq!(reason, CloseReason::MoshUnavailable);
    assert_eq!(
        detail,
        "mosh reaches host.invalid directly, but this device cannot find it"
    );
}

/// OpenSSH's own SOCKS proxy, `ssh -D`.
struct DynamicForward {
    port: u16,
    process: Child,
}

impl Drop for DynamicForward {
    fn drop(&mut self) {
        let _ = self.process.kill();
        let _ = self.process.wait();
    }
}

impl DynamicForward {
    fn start(server: &Sshd, key: &KeyMaterial) -> Self {
        let key_file = path(server.directory.path(), "client_key");
        std::fs::write(&key_file, &key.private_key).unwrap();
        std::fs::set_permissions(&key_file, std::fs::Permissions::from_mode(0o600)).unwrap();
        let port = TcpListener::bind("127.0.0.1:0")
            .unwrap()
            .local_addr()
            .unwrap()
            .port();
        // Without the user's own configuration and known hosts.
        let process = Command::new("ssh")
            .args(["-F", "/dev/null", "-N", "-i", &key_file])
            .args(["-o", "BatchMode=yes", "-o", "StrictHostKeyChecking=no"])
            .args(["-o", "UserKnownHostsFile=/dev/null", "-o", "LogLevel=ERROR"])
            .args(["-D", &format!("127.0.0.1:{port}")])
            .args(["-p", &server.port.to_string()])
            .arg(format!("{}@127.0.0.1", user()))
            .stdin(Stdio::null())
            .spawn()
            .unwrap();
        let deadline = Instant::now() + Duration::from_secs(10);
        while TcpStream::connect(("127.0.0.1", port)).is_err() {
            assert!(Instant::now() < deadline, "ssh -D did not start");
            std::thread::sleep(Duration::from_millis(20));
        }
        Self { port, process }
    }
}

#[test]
fn connects_through_a_socks5_proxy() {
    let (servers, key) = servers(2);
    let proxy = DynamicForward::start(&servers[0], &key);
    let hops = vec![Hop::Socks5 {
        host: "127.0.0.1".to_owned(),
        port: proxy.port,
        username: None,
        password: None,
    }];
    let session = Session::connect_ssh(
        servers[1].config(),
        key_login(&key.private_key),
        hops,
        SIZE,
        vec![],
    );
    let mut client = Client::new(session);
    // The proxy is hop 0, the server hop 1.
    accept_host_key(&mut client, 1, servers[1].port);
    client.expect_connected();
    client.wait_for("READY> ");
    client.session.disconnect();
    assert_eq!(client.expect_closed().0, CloseReason::LocalClose);
}

/// Copies both ways until either side closes.
fn relay(client: TcpStream, server: TcpStream) {
    let (mut client_reader, mut server_writer) =
        (client.try_clone().unwrap(), server.try_clone().unwrap());
    let (mut server_reader, mut client_writer) = (server, client);
    std::thread::spawn(move || {
        let _ = std::io::copy(&mut client_reader, &mut server_writer);
        let _ = server_writer.shutdown(std::net::Shutdown::Write);
    });
    std::thread::spawn(move || {
        let _ = std::io::copy(&mut server_reader, &mut client_writer);
        let _ = client_writer.shutdown(std::net::Shutdown::Write);
    });
}

/// A SOCKS5 proxy that wants the login `user`/`pass`, for one connection.
fn socks5_with_login() -> u16 {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let port = listener.local_addr().unwrap().port();
    std::thread::spawn(move || {
        let (mut stream, _) = listener.accept().unwrap();
        let mut head = [0; 2];
        stream.read_exact(&mut head).unwrap();
        let mut methods = vec![0; usize::from(head[1])];
        stream.read_exact(&mut methods).unwrap();
        assert!(methods.contains(&2), "{methods:?}");
        stream.write_all(&[5, 2]).unwrap();
        let read_field = |stream: &mut TcpStream| {
            let mut length = [0];
            stream.read_exact(&mut length).unwrap();
            let mut field = vec![0; usize::from(length[0])];
            stream.read_exact(&mut field).unwrap();
            field
        };
        let mut version = [0];
        stream.read_exact(&mut version).unwrap();
        let login = (read_field(&mut stream), read_field(&mut stream));
        let accepted = login == (b"user".to_vec(), b"pass".to_vec());
        stream.write_all(&[1, u8::from(!accepted)]).unwrap();
        if !accepted {
            return;
        }
        let mut request = [0; 4];
        stream.read_exact(&mut request).unwrap();
        assert_eq!(request[3], 1, "an IPv4 address");
        let mut address = [0; 6];
        stream.read_exact(&mut address).unwrap();
        let target_port = u16::from_be_bytes([address[4], address[5]]);
        let target = TcpStream::connect(("127.0.0.1", target_port)).unwrap();
        stream.write_all(&[5, 0, 0, 1, 127, 0, 0, 1, 0, 0]).unwrap();
        relay(stream, target);
    });
    port
}

#[test]
fn logs_in_to_a_socks5_proxy() {
    let (servers, key) = servers(1);
    for (password, works) in [("wrong", false), ("pass", true)] {
        let hops = vec![Hop::Socks5 {
            host: "127.0.0.1".to_owned(),
            port: socks5_with_login(),
            username: Some("user".to_owned()),
            password: Some(password.as_bytes().to_vec()),
        }];
        let login = key_login(&key.private_key);
        let session = Session::connect_ssh(servers[0].config(), login, hops, SIZE, vec![]);
        let mut client = Client::new(session);
        if works {
            accept_host_key(&mut client, 1, servers[0].port);
            client.expect_connected();
            client.session.disconnect();
            assert_eq!(client.expect_closed().0, CloseReason::LocalClose);
        } else {
            let (reason, detail) = client.expect_closed();
            assert_eq!(reason, CloseReason::Network);
            assert_eq!(detail, "the proxy 127.0.0.1 did not accept the login");
        }
    }
}

/// An HTTP proxy that wants the login `user`/`pass`, for one connection.
fn http_proxy_with_login() -> u16 {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let port = listener.local_addr().unwrap().port();
    std::thread::spawn(move || {
        let (stream, _) = listener.accept().unwrap();
        let mut reader = BufReader::new(stream.try_clone().unwrap());
        let mut lines = Vec::new();
        loop {
            let mut line = String::new();
            reader.read_line(&mut line).unwrap();
            if line == "\r\n" {
                break;
            }
            lines.push(line.trim_end().to_owned());
        }
        let mut stream = stream;
        // "user:pass"
        if !lines.contains(&"Proxy-Authorization: Basic dXNlcjpwYXNz".to_owned()) {
            stream
                .write_all(b"HTTP/1.1 407 Proxy Authentication Required\r\n\r\n")
                .unwrap();
            return;
        }
        let target = lines[0]
            .strip_prefix("CONNECT ")
            .and_then(|rest| rest.strip_suffix(" HTTP/1.1"))
            .unwrap()
            .to_owned();
        let target = TcpStream::connect(target).unwrap();
        stream
            .write_all(b"HTTP/1.1 200 Connection established\r\n\r\n")
            .unwrap();
        relay(stream, target);
    });
    port
}

#[test]
fn connects_through_an_http_proxy() {
    let (servers, key) = servers(1);
    for (password, works) in [(None, false), (Some("pass"), true)] {
        let hops = vec![Hop::Http {
            host: "127.0.0.1".to_owned(),
            port: http_proxy_with_login(),
            username: password.map(|_| "user".to_owned()),
            password: password.map(|text| text.as_bytes().to_vec()),
        }];
        let login = key_login(&key.private_key);
        let session = Session::connect_ssh(servers[0].config(), login, hops, SIZE, vec![]);
        let mut client = Client::new(session);
        if works {
            accept_host_key(&mut client, 1, servers[0].port);
            client.expect_connected();
            client.wait_for("READY> ");
            client.session.disconnect();
            assert_eq!(client.expect_closed().0, CloseReason::LocalClose);
        } else {
            let (reason, detail) = client.expect_closed();
            assert_eq!(reason, CloseReason::Network);
            assert_eq!(detail, "the proxy 127.0.0.1 wants a login");
        }
    }
}

#[test]
fn refuses_a_proxy_after_a_jump_host() {
    let (servers, key) = servers(2);
    let hops = vec![
        jump(&servers[0], &key),
        Hop::Socks5 {
            host: "127.0.0.1".to_owned(),
            port: 1,
            username: None,
            password: None,
        },
    ];
    let login = key_login(&key.private_key);
    let session = Session::connect_ssh(servers[1].config(), login, hops, SIZE, vec![]);
    let mut client = Client::new(session);
    accept_host_key(&mut client, 0, servers[0].port);
    let (reason, detail) = client.expect_closed();
    assert_eq!(reason, CloseReason::Protocol);
    assert_eq!(detail, "a proxy can only be the first hop");
}

#[test]
fn tests_a_route_by_logging_in_through_it() {
    let (servers, key) = servers(2);
    let session = Session::test_route(
        servers[1].config(),
        key_login(&key.private_key),
        vec![jump(&servers[0], &key)],
        true,
    );
    let mut client = Client::new(session);
    accept_host_key(&mut client, 0, servers[0].port);
    accept_host_key(&mut client, 1, servers[1].port);
    client.expect_connected();
    assert_eq!(client.expect_closed().0, CloseReason::LocalClose);
}

#[test]
fn tests_a_telnet_route_by_reaching_the_host() {
    let (servers, key) = servers(1);
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let port = listener.local_addr().unwrap().port();
    let server = std::thread::spawn(move || listener.accept().is_ok());
    let config = shellock_core::ssh::SshConfig {
        host: "127.0.0.1".to_owned(),
        port,
        known_host_algorithms: vec![],
    };
    let nobody = Credentials {
        username: None,
        password: None,
        private_key: None,
    };
    let session = Session::test_route(config, nobody, vec![jump(&servers[0], &key)], false);
    let mut client = Client::new(session);
    accept_host_key(&mut client, 0, servers[0].port);
    client.expect_connected();
    assert_eq!(client.expect_closed().0, CloseReason::LocalClose);
    assert!(server.join().unwrap());
}
