//! Telnet sessions against a scripted server.

mod common;

use std::io::{Read, Write};
use std::net::{TcpListener, TcpStream};

use common::{Client, SIZE};
use shellock_core::session::{CloseReason, Credentials, Session};
use shellock_core::telnet::TelnetConfig;

/// Reads until `expected` has arrived.
fn expect(stream: &mut TcpStream, expected: &[u8]) {
    let mut received = Vec::new();
    let mut byte = [0];
    while !received.ends_with(expected) {
        stream.read_exact(&mut byte).unwrap_or_else(|error| {
            panic!("{error}; wanted {expected:?}, received {received:?}");
        });
        received.push(byte[0]);
    }
}

fn start(
    auto_login: bool,
    snippets: Vec<String>,
    script: impl FnOnce(TcpStream) + Send + 'static,
) -> (Client, std::thread::JoinHandle<()>) {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let port = listener.local_addr().unwrap().port();
    let server = std::thread::spawn(move || {
        let (stream, _) = listener.accept().unwrap();
        stream
            .set_read_timeout(Some(std::time::Duration::from_secs(10)))
            .unwrap();
        script(stream);
    });
    let config = TelnetConfig {
        host: "127.0.0.1".to_owned(),
        port,
        auto_login,
    };
    let credentials = Credentials {
        username: Some("me".to_owned()),
        password: Some(b"secret".to_vec()),
        private_key: None,
    };
    let session = Session::connect_telnet(config, credentials, SIZE, snippets);
    (Client::new(session), server)
}

#[test]
fn logs_in_and_then_runs_snippets() {
    let (mut client, server) = start(true, vec!["tmux attach\r".to_owned()], |mut stream| {
        // WILL ECHO, WILL SUPPRESS-GO-AHEAD, DO NAWS
        stream
            .write_all(&[255, 251, 1, 255, 251, 3, 255, 253, 31])
            .unwrap();
        expect(&mut stream, &[255, 250, 31, 0, 80, 0, 24, 255, 240]);
        stream.write_all(b"host login: ").unwrap();
        expect(&mut stream, b"me\r\0");
        stream.write_all(b"me\r\nPassword: ").unwrap();
        expect(&mut stream, b"secret\r\0");
        stream.write_all(b"\r\nLast login: today\r\n$ ").unwrap();
        expect(&mut stream, b"tmux attach\r\0");
        stream.write_all(b"bye\r\n").unwrap();
    });
    client.expect_connected();
    client.wait_for("bye");
    assert_eq!(client.expect_closed().0, CloseReason::RemoteExit);
    server.join().unwrap();
}

#[test]
fn never_types_secrets_or_snippets_into_a_manual_login() {
    let (mut client, server) = start(false, vec!["snippet\r".to_owned()], |mut stream| {
        stream.write_all(b"login: ").unwrap();
        stream
            .set_read_timeout(Some(std::time::Duration::from_secs(4)))
            .unwrap();
        let mut buffer = [0; 16];
        assert!(stream.read(&mut buffer).is_err(), "typed by itself");
        stream.write_all(b"me\r\n$ ").unwrap();
        expect(&mut stream, b"snippet\r\n");
    });
    client.expect_connected();
    client.wait_for("login: ");
    server.join().unwrap();
}
