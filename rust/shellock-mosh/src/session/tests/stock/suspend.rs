use std::net::{Ipv6Addr, SocketAddr};
use std::sync::{Arc, Mutex};

use tokio::net::UdpSocket;

use super::*;

/// Forwards datagrams and records the packet header (direction and sequence
/// number, which together are the nonce) and sender of each client datagram.
struct Recorder {
    endpoint: SocketAddr,
    packets: Arc<Mutex<Vec<(u64, SocketAddr)>>>,
    task: JoinHandle<()>,
}

impl Recorder {
    async fn start(server: SocketAddr) -> Self {
        let front = UdpSocket::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
        let back = UdpSocket::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
        back.connect(server).await.unwrap();
        let endpoint = front.local_addr().unwrap();
        let packets = Arc::new(Mutex::new(Vec::new()));
        let recorded = Arc::clone(&packets);
        let task = tokio::spawn(async move {
            let mut client = None;
            let (mut up, mut down) = ([0_u8; 2048], [0_u8; 2048]);
            loop {
                tokio::select! {
                    Ok((length, source)) = front.recv_from(&mut up) => {
                        client = Some(source);
                        let header = u64::from_be_bytes(up[..8].try_into().unwrap());
                        recorded.lock().unwrap().push((header, source));
                        let _ = back.send(&up[..length]).await;
                    }
                    Ok(length) = back.recv(&mut down) => {
                        if let Some(client) = client {
                            let _ = front.send_to(&down[..length], client).await;
                        }
                    }
                }
            }
        });
        Self {
            endpoint,
            packets,
            task,
        }
    }

    fn count(&self) -> usize {
        self.packets.lock().unwrap().len()
    }

    fn assert_no_nonce_was_reused(&self) {
        let packets = self.packets.lock().unwrap();
        let mut headers: Vec<u64> = packets.iter().map(|(header, _)| *header).collect();
        let total = headers.len();
        headers.sort_unstable();
        headers.dedup();
        assert_eq!(headers.len(), total, "a nonce was used twice");
    }
}

impl Drop for Recorder {
    fn drop(&mut self) {
        self.task.abort();
    }
}

async fn run_line(session: &mut Session, screen: &mut vt100::Parser, line: &str, expected: &str) {
    session
        .send_input(format!("{line}\n").into_bytes())
        .await
        .expect("input was rejected");
    wait_for_public_screen(session, screen, expected).await;
}

#[test]
#[ignore = "requires a locally installed stock mosh-server 1.4.0"]
fn stock_1_4_0_suspended_session_is_silent_and_resumes_on_a_new_port() {
    assert_stock_1_4_0("mosh-server");
    let (bootstrap, mut server) = start_stock_server("60200:60209");

    stock_runtime().block_on(async {
        let recorder = Recorder::start(bootstrap.server_addr()).await;
        let bootstrap = bootstrap.with_test_server_addr(recorder.endpoint);
        let (mut session, task) = Session::connect(bootstrap, 80, 24).await.unwrap();
        let task = tokio::spawn(task.run());
        let mut screen = vt100::Parser::new(24, 80, 0);
        wait_for_public_screen(&mut session, &mut screen, "MOSH_SESSION> ").await;
        // Output that appears on the server while the client is away.
        run_line(
            &mut session,
            &mut screen,
            "X=LATE; (sleep 2; echo $X-OUTPUT) & echo ST''ARTED",
            "STARTED",
        )
        .await;

        assert!(session.suspend().await.unwrap().is_some());
        let before = recorder.count();
        // Longer than the heartbeat, rebind-free, and past the late output.
        tokio::time::sleep(Duration::from_secs(7)).await;
        assert_eq!(recorder.count(), before, "a suspended Session sent traffic");
        assert_eq!(session.state(), SessionState::Active);

        session.resume().await.unwrap();
        wait_for_public_screen(&mut session, &mut screen, "LATE-OUTPUT").await;
        assert_eq!(session.reachability(), SessionReachability::Responsive);
        run_line(&mut session, &mut screen, "echo AF''TER", "AFTER").await;

        recorder.assert_no_nonce_was_reused();
        let sources: std::collections::BTreeSet<_> = recorder
            .packets
            .lock()
            .unwrap()
            .iter()
            .map(|(_, source)| *source)
            .collect();
        assert_eq!(sources.len(), 2, "resume did not use a new local endpoint");
        session.cancel();
        task.await.unwrap().unwrap();
    });
    assert!(server.terminate(), "stock server fixture did not clean up");
}

/// The keyboard resizes the terminal when the app returns, which may be before it resumes.
#[test]
#[ignore = "requires a locally installed stock mosh-server 1.4.0"]
fn stock_1_4_0_session_survives_a_resize_and_input_while_suspended() {
    assert_stock_1_4_0("mosh-server");
    let (bootstrap, mut server) = start_stock_server("60240:60249");

    stock_runtime().block_on(async {
        let (mut session, task) = Session::connect(bootstrap, 80, 24).await.unwrap();
        let task = tokio::spawn(task.run());
        let mut screen = vt100::Parser::new(24, 80, 0);
        wait_for_public_screen(&mut session, &mut screen, "MOSH_SESSION> ").await;

        for marker in ["FIRST", "SECOND"] {
            session.suspend().await.unwrap();
            tokio::time::sleep(Duration::from_millis(700)).await;
            session.resize(80, 20).await.unwrap();
            session
                .send_input(format!("echo {marker}-''TIME\r").into_bytes())
                .await
                .unwrap();
            session.resize(80, 24).await.unwrap();
            session.resume().await.unwrap();
            wait_for_public_screen(&mut session, &mut screen, &format!("{marker}-TIME")).await;
        }
        session.cancel();
        task.await.unwrap().unwrap();
    });
    assert!(server.terminate(), "stock server fixture did not clean up");
}

#[test]
#[ignore = "requires a locally installed stock mosh-server 1.4.0"]
fn stock_1_4_0_snapshot_restores_in_a_new_session_without_reusing_a_nonce() {
    assert_stock_1_4_0("mosh-server");
    let (bootstrap, mut server) = start_stock_server("60210:60219");

    stock_runtime().block_on(async {
        let recorder = Recorder::start(bootstrap.server_addr()).await;
        let bootstrap = bootstrap.with_test_server_addr(recorder.endpoint);
        let (mut session, task) = Session::connect(bootstrap, 80, 24).await.unwrap();
        let mut task = tokio::spawn(task.run());
        let mut screen = vt100::Parser::new(24, 80, 0);
        wait_for_public_screen(&mut session, &mut screen, "MOSH_SESSION> ").await;
        run_line(
            &mut session,
            &mut screen,
            "X=kept; printf '\\033[?1002h\\033[?1006h\\033[31mred'; echo RE''ADY",
            "READY",
        )
        .await;

        // Twice, to cover restoring a Session that was itself restored.
        for round in 0..2 {
            // Unsent input must survive as well.
            session
                .send_input(format!("echo $X-{round}\n").into_bytes())
                .await
                .unwrap();
            let snapshot = session.suspend().await.unwrap().unwrap();
            session.cancel();
            task.await.unwrap().unwrap();

            let (next, next_task) = Session::restore(&snapshot, PredictionMode::Adaptive)
                .await
                .unwrap();
            session = next;
            task = tokio::spawn(next_task.run());
            screen = vt100::Parser::new(24, 80, 0);
            let marker = format!("kept-{round}");
            wait_for_public_screen(&mut session, &mut screen, &marker).await;
            assert!(screen.screen().contents().contains("redREADY"));
            assert_eq!(
                screen.screen().mouse_protocol_mode(),
                crate::MouseProtocolMode::ButtonMotion
            );
        }
        session.resize(100, 30).await.unwrap();
        screen = vt100::Parser::new(30, 100, 0);
        run_line(&mut session, &mut screen, "stty size", "30 100").await;

        recorder.assert_no_nonce_was_reused();
        session.cancel();
        task.await.unwrap().unwrap();
    });
    assert!(server.terminate(), "stock server fixture did not clean up");
}

#[test]
#[ignore = "requires a locally installed stock mosh-server 1.4.0"]
fn stock_1_4_0_session_works_over_ipv6_and_ignores_unknown_sequences() {
    assert_stock_1_4_0("mosh-server");
    let (bootstrap, mut server) = start_stock_server_at(Ipv6Addr::LOCALHOST.into(), "60220:60229");

    stock_runtime().block_on(async {
        let (mut session, task) = Session::connect(bootstrap, 80, 24).await.unwrap();
        let task = tokio::spawn(task.run());
        let mut screen = vt100::Parser::new(24, 80, 0);
        wait_for_public_screen(&mut session, &mut screen, "MOSH_SESSION> ").await;
        // OSC 52 sets the clipboard; stock mosh-server forwards it.
        run_line(
            &mut session,
            &mut screen,
            "printf '\\033]52;c;aGVsbG8=\\007'; echo CLIP''BOARD",
            "CLIPBOARD",
        )
        .await;
        session.rebind().await.unwrap();
        run_line(&mut session, &mut screen, "echo REB''OUND", "REBOUND").await;
        session.cancel();
        task.await.unwrap().unwrap();
    });
    assert!(server.terminate(), "stock server fixture did not clean up");
}

/// The clipboard requests in the output until the screen shows `marker`.
async fn copied_until(session: &mut Session, screen: &mut vt100::Parser, marker: &str) -> usize {
    requests_until(session, screen, marker, b"\x1b]52;c;aGVsbG8=\x07").await
}

async fn requests_until(
    session: &mut Session,
    screen: &mut vt100::Parser,
    marker: &str,
    request: &[u8],
) -> usize {
    let mut output = Vec::new();
    while !screen.screen().contents().contains(marker) {
        let chunk = tokio::time::timeout(Duration::from_secs(5), session.next_output())
            .await
            .unwrap_or_else(|_| panic!("timed out waiting for {marker:?}"))
            .unwrap();
        screen.process(&chunk);
        output.extend(chunk);
    }
    output
        .windows(request.len())
        .filter(|bytes| *bytes == request)
        .count()
}

#[test]
#[ignore = "requires a locally installed stock mosh-server 1.4.0"]
fn stock_1_4_0_copies_to_the_clipboard_once() {
    assert_stock_1_4_0("mosh-server");
    let (bootstrap, mut server) = start_stock_server("60230:60239");

    stock_runtime().block_on(async {
        let (mut session, task) = Session::connect(bootstrap, 80, 24).await.unwrap();
        let mut task = tokio::spawn(task.run());
        let mut screen = vt100::Parser::new(24, 80, 0);
        wait_for_public_screen(&mut session, &mut screen, "MOSH_SESSION> ").await;
        let copy = "printf '\\033]52;c;aGVsbG8=\\007'; echo COP''IED\n";
        session.send_input(copy.as_bytes().to_vec()).await.unwrap();
        assert_eq!(copied_until(&mut session, &mut screen, "COPIED").await, 1);

        // A limit of mosh-server: the same text again is no change to it, so it sends nothing.
        // Anything else is a change, also when it was copied before.
        for (round, (text, expected)) in [("aGVsbG8=", 0), ("d29ybGQ=", 1), ("aGVsbG8=", 1)]
            .into_iter()
            .enumerate()
        {
            let copy = format!("printf '\\033]52;c;{text}\\007'; echo ROU''ND{round}\n");
            session.send_input(copy.into_bytes()).await.unwrap();
            let request = format!("\x1b]52;c;{text}\x07");
            let marker = format!("ROUND{round}");
            let copied =
                requests_until(&mut session, &mut screen, &marker, request.as_bytes()).await;
            assert_eq!(copied, expected, "round {round}");
        }

        // Repainting everything, or coming back, does not copy again.
        session.resize(100, 30).await.unwrap();
        screen = vt100::Parser::new(30, 100, 0);
        session.send_input(b"stty size\n".to_vec()).await.unwrap();
        assert_eq!(copied_until(&mut session, &mut screen, "30 100").await, 0);
        let snapshot = session.suspend().await.unwrap().unwrap();
        session.cancel();
        task.await.unwrap().unwrap();
        let (next, next_task) = Session::restore(&snapshot, PredictionMode::Adaptive)
            .await
            .unwrap();
        session = next;
        task = tokio::spawn(next_task.run());
        screen = vt100::Parser::new(30, 100, 0);
        session.send_input(b"echo BA''CK\n".to_vec()).await.unwrap();
        assert_eq!(copied_until(&mut session, &mut screen, "BACK").await, 0);

        session.cancel();
        task.await.unwrap().unwrap();
    });
    assert!(server.terminate(), "stock server fixture did not clean up");
}

#[test]
fn damaged_snapshots_are_rejected() {
    stock_runtime().block_on(async {
        for bytes in [&[][..], &[1], &[2, 0, 0], &[1, 255, 255, 255, 255, 255]] {
            let result = Session::restore(bytes, PredictionMode::Adaptive).await;
            assert!(matches!(result, Err(SessionError::InvalidSnapshot)));
        }
    });
}
