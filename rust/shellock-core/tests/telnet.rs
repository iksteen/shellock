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
    let session = Session::connect_telnet(config, credentials, vec![], SIZE, snippets);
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

#[test]
fn waits_for_the_shell_however_slowly_the_login_prompt_arrives() {
    const GREETING: &[u8] = b"\r\nWelcome to example\r\nhost login: ";
    let nothing = |stream: &mut TcpStream, milliseconds| {
        stream
            .set_read_timeout(Some(std::time::Duration::from_millis(milliseconds)))
            .unwrap();
        let mut buffer = [0; 16];
        let typed = stream.read(&mut buffer);
        assert!(
            typed.is_err(),
            "typed {:?}",
            String::from_utf8_lossy(&buffer)
        );
    };
    let attempts: Vec<_> = (1..GREETING.len())
        .map(|split| {
            start(false, vec!["snippet\r".to_owned()], move |mut stream| {
                stream.write_all(&GREETING[..split]).unwrap();
                // Longer than both waits for output to settle.
                nothing(&mut stream, 3500);
                stream.write_all(&GREETING[split..]).unwrap();
                nothing(&mut stream, 500);
                stream.write_all(b"me\r\nLast login: today\r\n").unwrap();
                nothing(&mut stream, 500);
                stream.write_all(b"$ ").unwrap();
                stream
                    .set_read_timeout(Some(std::time::Duration::from_secs(10)))
                    .unwrap();
                expect(&mut stream, b"snippet\r\n");
                nothing(&mut stream, 500);
            })
        })
        .collect();
    for (mut client, server) in attempts {
        client.expect_connected();
        server.join().unwrap();
    }
}

#[test]
fn does_not_give_the_password_to_a_program_in_the_shell() {
    // This server lets anyone in, so the password is still unused.
    let (mut client, server) = start(true, vec!["ssh inner\r".to_owned()], |mut stream| {
        stream.write_all(b"$ ").unwrap();
        expect(&mut stream, b"ssh inner\r\n");
        stream.write_all(b"me@inner's password: ").unwrap();
        stream
            .set_read_timeout(Some(std::time::Duration::from_millis(500)))
            .unwrap();
        let mut rest = [0; 64];
        assert!(stream.read(&mut rest).is_err(), "typed something");
    });
    client.expect_connected();
    client.wait_for("password:");
    assert_eq!(client.expect_closed().0, CloseReason::RemoteExit);
    server.join().unwrap();
}

#[test]
fn gives_up_on_a_server_that_only_demands_replies() {
    let (mut client, server) = start(false, Vec::new(), |mut stream| {
        // SB TERMINAL-TYPE SEND, which takes a longer answer. Ends when the client hangs up.
        let demands = [255, 253, 24, 255, 250, 24, 1, 255, 240].repeat(8 * 1024);
        while stream.write_all(&demands).is_ok() {}
    });
    client.expect_connected();
    assert_eq!(client.expect_closed().0, CloseReason::Protocol);
    server.join().unwrap();
}
