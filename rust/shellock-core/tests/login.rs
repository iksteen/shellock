//! Password, one-time code and multi-step logins, against a scripted SSH server.

mod common;

use std::sync::Arc;

use common::{Client, SIZE, config};
use russh::server::{Auth, Config, Handler, Msg, Response, Session as ServerSession};
use russh::{Channel, ChannelId, MethodKind, MethodSet};
use shellock_core::session::{CloseReason, Credentials, PromptField, Session, SessionEvent};

#[derive(Clone, Copy)]
enum Policy {
    Password,
    Interactive,
    KeyThenCode,
    KeyThenPassword,
    KeyOrQuestions,
    OneTimePassword,
}

/// How the server answers the request for a shell.
#[derive(Clone, Copy)]
enum Shell {
    Starts,
    StartsLate,
    Refused,
}

struct Server {
    policy: Policy,
    shell: Shell,
    key_accepted: bool,
}

fn reject(methods: &[MethodKind], partial_success: bool) -> Auth {
    Auth::Reject {
        proceed_with_methods: Some(MethodSet::from(methods)),
        partial_success,
    }
}

impl Server {
    fn methods(&self) -> &'static [MethodKind] {
        match self.policy {
            Policy::Password => &[MethodKind::Password],
            Policy::Interactive | Policy::OneTimePassword => &[MethodKind::KeyboardInteractive],
            Policy::KeyThenPassword if self.key_accepted => &[MethodKind::Password],
            Policy::KeyThenCode if self.key_accepted => &[MethodKind::KeyboardInteractive],
            Policy::KeyThenCode | Policy::KeyThenPassword => &[MethodKind::PublicKey],
            Policy::KeyOrQuestions => &[MethodKind::PublicKey, MethodKind::KeyboardInteractive],
        }
    }
}

impl Handler for Server {
    type Error = russh::Error;

    async fn auth_none(&mut self, _: &str) -> Result<Auth, Self::Error> {
        Ok(reject(self.methods(), false))
    }

    async fn auth_password(&mut self, user: &str, password: &str) -> Result<Auth, Self::Error> {
        let offered = self.methods().contains(&MethodKind::Password);
        if offered && user == "me" && password == "secret" {
            return Ok(Auth::Accept);
        }
        Ok(reject(self.methods(), false))
    }

    async fn auth_publickey(
        &mut self,
        _: &str,
        _: russh::server::VerifiedPublicKey<'_>,
    ) -> Result<Auth, Self::Error> {
        if matches!(self.policy, Policy::KeyOrQuestions) {
            return Ok(Auth::Accept);
        }
        self.key_accepted = true;
        Ok(reject(self.methods(), true))
    }

    async fn auth_keyboard_interactive<'a>(
        &'a mut self,
        _: &str,
        _: &str,
        response: Option<Response<'a>>,
    ) -> Result<Auth, Self::Error> {
        let (prompt, echo, expected): (&str, bool, &[u8]) = match self.policy {
            Policy::KeyThenCode => ("Code: ", true, b"123456"),
            Policy::OneTimePassword => ("One-time password: ", false, b"123456"),
            _ => ("Password: ", false, b"secret"),
        };
        match response.map(|mut response| response.next()) {
            Some(Some(answer)) if &answer[..] == expected => Ok(Auth::Accept),
            Some(_) => Ok(reject(self.methods(), false)),
            None => Ok(Auth::Partial {
                name: "".into(),
                instructions: "".into(),
                prompts: vec![(prompt.to_owned().into(), echo)].into(),
            }),
        }
    }

    async fn channel_open_session(
        &mut self,
        _: Channel<Msg>,
        reply: russh::server::ChannelOpenHandle,
        _: &mut ServerSession,
    ) -> Result<(), Self::Error> {
        reply.accept().await;
        Ok(())
    }

    async fn shell_request(
        &mut self,
        channel: ChannelId,
        session: &mut ServerSession,
    ) -> Result<(), Self::Error> {
        let welcome = "welcome".as_bytes().to_vec();
        match self.shell {
            Shell::Starts => {
                session.channel_success(channel)?;
                session.data(channel, welcome)?;
            }
            Shell::StartsLate => {
                session.data(channel, welcome)?;
                let handle = session.handle();
                tokio::spawn(async move {
                    tokio::time::sleep(LATE).await;
                    let _ = handle.channel_success(channel).await;
                });
            }
            Shell::Refused => session.channel_failure(channel)?,
        }
        Ok(())
    }
}

const LATE: std::time::Duration = std::time::Duration::from_millis(500);

fn serve(policy: Policy, shell: Shell) -> u16 {
    let (sender, receiver) = std::sync::mpsc::channel();
    std::thread::spawn(move || {
        let runtime = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        runtime.block_on(async {
            let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
            sender.send(listener.local_addr().unwrap().port()).unwrap();
            let key = russh::keys::PrivateKey::random(
                &mut russh::keys::key::safe_rng(),
                russh::keys::Algorithm::Ed25519,
            )
            .unwrap();
            let config = Arc::new(Config {
                keys: vec![key],
                auth_rejection_time: std::time::Duration::from_millis(10),
                ..Config::default()
            });
            loop {
                let (stream, _) = listener.accept().await.unwrap();
                let handler = Server {
                    policy,
                    shell,
                    key_accepted: false,
                };
                let config = config.clone();
                tokio::spawn(async move {
                    if let Ok(running) = russh::server::run_stream(config, stream, handler).await {
                        let _ = running.await;
                    }
                });
            }
        });
    });
    receiver.recv().unwrap()
}

fn connect(policy: Policy, credentials: Credentials) -> Client {
    connect_to(serve(policy, Shell::Starts), credentials)
}

fn connect_to(port: u16, credentials: Credentials) -> Client {
    let config = config("127.0.0.1", port);
    let mut client = Client::new(Session::connect_ssh(
        config,
        credentials,
        vec![],
        SIZE,
        vec![],
    ));
    client.accept_host_key();
    client
}

fn login(username: Option<&str>, password: Option<&str>) -> Credentials {
    Credentials {
        username: username.map(str::to_owned),
        password: password.map(|text| text.as_bytes().to_vec()),
        private_key: None,
    }
}

fn answer_prompt(client: &mut Client, label: &str, echo: bool, answer: &str) {
    let SessionEvent::Prompt { fields, .. } = client.next() else {
        panic!("expected a prompt");
    };
    let label = label.to_owned();
    assert_eq!(fields, [PromptField { label, echo }]);
    client.session.answer_prompt(Some(vec![answer.to_owned()]));
}

#[test]
fn uses_the_saved_password_without_asking() {
    for policy in [Policy::Password, Policy::Interactive] {
        let mut client = connect(policy, login(Some("me"), Some("secret")));
        client.expect_connected();
        client.wait_for("welcome");
    }
}

#[test]
fn asks_for_whatever_is_missing_or_wrong() {
    let mut client = connect(Policy::Password, login(None, None));
    answer_prompt(&mut client, "Username", true, "me");
    answer_prompt(&mut client, "Password", false, "wrong");
    answer_prompt(&mut client, "Password", false, "secret");
    client.expect_connected();

    let mut client = connect(Policy::Interactive, login(Some("me"), Some("outdated")));
    answer_prompt(&mut client, "Password", false, "secret");
    client.expect_connected();
}

#[test]
fn combines_a_key_with_a_one_time_code() {
    use shellock_core::keys::{KeySpec, generate_key};
    let key = generate_key(KeySpec::Ed25519).unwrap();
    let credentials = Credentials {
        private_key: Some(key.private_key),
        ..login(Some("me"), None)
    };
    let mut client = connect(Policy::KeyThenCode, credentials);
    assert_eq!(client.next(), SessionEvent::LoginStepAccepted { hop: 0 });
    answer_prompt(&mut client, "Code", true, "123456");
    client.expect_connected();
}

#[test]
fn cancelling_or_failing_ends_the_attempt() {
    let mut client = connect(Policy::Password, login(Some("me"), None));
    assert!(matches!(client.next(), SessionEvent::Prompt { .. }));
    client.session.answer_prompt(None);
    let (reason, detail) = client.expect_closed();
    assert_eq!(
        (reason, detail.as_str()),
        (CloseReason::AuthenticationFailed, "cancelled")
    );

    let mut client = connect(Policy::Password, login(Some("me"), None));
    for _ in 0..3 {
        answer_prompt(&mut client, "Password", false, "wrong");
    }
    assert_eq!(client.expect_closed().0, CloseReason::AuthenticationFailed);

    // Closing must not wait for an answer.
    let mut client = connect(Policy::Password, login(Some("me"), None));
    assert!(matches!(client.next(), SessionEvent::Prompt { .. }));
    client.session.disconnect();
    assert_eq!(client.expect_closed().0, CloseReason::LocalClose);
}

#[test]
fn offers_the_choice_between_a_password_and_a_key() {
    use shellock_core::keys::{KeySpec, generate_key};
    use shellock_core::session::PromptKind;

    let choose = |client: &mut Client| {
        let SessionEvent::Prompt { kind, fields, .. } = client.next() else {
            panic!("expected a prompt");
        };
        let (password, key) = (true, true);
        assert_eq!(kind, PromptKind::Login { password, key });
        assert_eq!(fields.len(), 1);
    };
    let mut client = connect(Policy::KeyOrQuestions, login(Some("me"), None));
    choose(&mut client);
    client.session.answer_prompt(Some(vec!["wrong".to_owned()]));
    // Still with both ways, because a mistyped password is no reason to lose the other.
    choose(&mut client);
    // The password answers the server's own question, without asking again.
    client
        .session
        .answer_prompt(Some(vec!["secret".to_owned()]));
    client.expect_connected();

    let key = generate_key(KeySpec::Ed25519).unwrap();
    let mut client = connect(Policy::KeyOrQuestions, login(Some("me"), None));
    choose(&mut client);
    client.session.answer_key(key.private_key);
    client.expect_connected();
}

#[test]
fn tells_an_accepted_step_from_a_rejected_one() {
    use shellock_core::keys::{KeySpec, generate_key};
    let key = generate_key(KeySpec::Ed25519).unwrap();
    let mut client = connect(Policy::KeyThenPassword, login(Some("me"), None));
    assert!(matches!(client.next(), SessionEvent::Prompt { .. }));
    client.session.answer_key(key.private_key);
    assert_eq!(client.next(), SessionEvent::LoginStepAccepted { hop: 0 });
    answer_prompt(&mut client, "Password", false, "wrong");
    answer_prompt(&mut client, "Password", false, "secret");
    client.expect_connected();
}

#[test]
fn keeps_the_saved_password_from_another_question() {
    let mut client = connect(Policy::OneTimePassword, login(Some("me"), Some("secret")));
    answer_prompt(&mut client, "One-time password", false, "123456");
    client.expect_connected();
}

#[test]
fn is_connected_only_once_there_is_a_shell() {
    let credentials = || login(Some("me"), Some("secret"));
    let mut client = connect_to(serve(Policy::Password, Shell::Refused), credentials());
    let (reason, detail) = client.expect_closed();
    assert_eq!(reason, CloseReason::Protocol);
    assert!(detail.contains("refused"), "{detail}");

    let mut client = connect_to(serve(Policy::Password, Shell::StartsLate), credentials());
    client.expect_connected();
    assert_eq!(client.output, "");
    client.wait_for("welcome");
}

#[test]
fn says_why_it_asks_again() {
    let mut client = connect(Policy::Password, login(Some("me"), Some("outdated")));
    let SessionEvent::Prompt { problem, .. } = client.next() else {
        panic!("expected a prompt");
    };
    assert_eq!(
        problem.as_deref(),
        Some("The server did not accept the password")
    );
}
