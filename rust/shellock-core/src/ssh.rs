//! SSH connections: transport, host key check, authentication and the shell.

use std::borrow::Cow;
use std::net::{IpAddr, SocketAddr};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use russh::client::{self, AuthResult, Handle, KeyboardInteractiveAuthResponse};
use russh::keys::{Algorithm, EcdsaCurve, HashAlg, PrivateKey, PrivateKeyWithHashAlg};
use russh::{ChannelMsg, Disconnect, MethodKind, Preferred, cipher, kex, mac};
use tokio::net::TcpStream;
use tokio::sync::mpsc;
use tokio::time::timeout;
use zeroize::Zeroizing;

use crate::session::{
    CloseReason, Command, Credentials, Ended, Events, HostKey, PromptField, SessionEvent,
    TerminalSize, ended,
};
use crate::startup::Startup;

const TERM: &str = "xterm-256color";
const CONNECT_TIMEOUT: Duration = Duration::from_secs(15);
const KEEPALIVE: Duration = Duration::from_secs(30);
/// Passwords or one-time codes the user may try per connection.
const INTERACTIVE_ATTEMPTS: u32 = 3;

#[derive(Clone, Debug, uniffi::Record)]
pub struct SshConfig {
    pub host: String,
    pub port: u16,
    /// Algorithms of the host keys already trusted for this host. They are
    /// negotiated first, so that a known host is not presented with another key.
    pub known_host_algorithms: Vec<String>,
}

const KEX: &[kex::Name] = &[
    kex::MLKEM768X25519_SHA256,
    kex::CURVE25519,
    kex::CURVE25519_PRE_RFC_8731,
    kex::ECDH_SHA2_NISTP256,
    kex::ECDH_SHA2_NISTP384,
    kex::ECDH_SHA2_NISTP521,
    kex::EXTENSION_SUPPORT_AS_CLIENT,
    kex::EXTENSION_OPENSSH_STRICT_KEX_AS_CLIENT,
];
const CIPHERS: &[cipher::Name] = &[
    cipher::CHACHA20_POLY1305,
    cipher::AES_256_GCM,
    cipher::AES_128_GCM,
    cipher::AES_256_CTR,
    cipher::AES_192_CTR,
    cipher::AES_128_CTR,
];
const MACS: &[mac::Name] = &[
    mac::HMAC_SHA512_ETM,
    mac::HMAC_SHA256_ETM,
    mac::HMAC_SHA512,
    mac::HMAC_SHA256,
];

/// Everything except SHA-1 based `ssh-rsa`.
fn host_key_algorithms(known: &[String]) -> Vec<Algorithm> {
    let ecdsa = |curve| Algorithm::Ecdsa { curve };
    let rsa = |hash| Algorithm::Rsa { hash: Some(hash) };
    let mut algorithms = vec![
        Algorithm::MlDsa44Ed25519,
        Algorithm::Ed25519,
        ecdsa(EcdsaCurve::NistP256),
        ecdsa(EcdsaCurve::NistP384),
        ecdsa(EcdsaCurve::NistP521),
        rsa(HashAlg::Sha512),
        rsa(HashAlg::Sha256),
    ];
    // Stable, so the order above is kept within both groups. RSA keys are stored
    // as "ssh-rsa" whatever hash was used.
    algorithms.sort_by_key(|algorithm| {
        let name = match algorithm {
            Algorithm::Rsa { .. } => "ssh-rsa".to_owned(),
            other => other.to_string(),
        };
        !known.contains(&name)
    });
    algorithms
}

#[derive(Default)]
struct Outcome {
    rejected: bool,
    disconnect: Option<String>,
}

struct Client {
    host: String,
    port: u16,
    events: Events,
    outcome: Arc<Mutex<Outcome>>,
}

impl client::Handler for Client {
    type Error = russh::Error;

    async fn check_server_key(
        &mut self,
        presented: &russh::keys::PublicKeyOrCertificate,
    ) -> Result<bool, Self::Error> {
        let russh::keys::PublicKeyOrCertificate::PublicKey { key, .. } = presented else {
            // We never offer certificate algorithms.
            return Ok(false);
        };
        let mut plain = key.clone();
        plain.set_comment("");
        let host_key = HostKey {
            host: self.host.clone(),
            port: self.port,
            algorithm: key.algorithm().to_string(),
            fingerprint: key.fingerprint(HashAlg::Sha256).to_string(),
            public_key: plain.to_openssh()?.trim_end().to_owned(),
        };
        let accepted = self.events.verify_host_key(host_key).await;
        if !accepted && let Ok(mut outcome) = self.outcome.lock() {
            outcome.rejected = true;
        }
        Ok(accepted)
    }

    async fn auth_banner(
        &mut self,
        banner: &str,
        _session: &mut client::Session,
    ) -> Result<(), Self::Error> {
        let text = banner.replace("\r\n", "\n").replace('\n', "\r\n");
        self.events.output(text).await;
        Ok(())
    }

    async fn disconnected(
        &mut self,
        reason: client::DisconnectReason<Self::Error>,
    ) -> Result<(), Self::Error> {
        if let Ok(mut outcome) = self.outcome.lock() {
            outcome.disconnect = Some(match &reason {
                client::DisconnectReason::ReceivedDisconnect(info) => info.message.clone(),
                client::DisconnectReason::Error(error) => error.to_string(),
            });
        }
        match reason {
            client::DisconnectReason::ReceivedDisconnect(_) => Ok(()),
            client::DisconnectReason::Error(error) => Err(error),
        }
    }
}

/// Connects to the first address that answers.
pub(crate) async fn connect_tcp(host: &str, port: u16) -> Result<TcpStream, Ended> {
    let addresses: Vec<SocketAddr> =
        timeout(CONNECT_TIMEOUT, tokio::net::lookup_host((host, port)))
            .await
            .map_err(|_| ended(CloseReason::Network, format!("looking up {host} timed out")))?
            .map_err(|_| ended(CloseReason::Network, format!("cannot find host {host}")))?
            .collect();
    let mut last = format!("no address for {host}");
    for address in addresses {
        match timeout(CONNECT_TIMEOUT, TcpStream::connect(address)).await {
            Ok(Ok(stream)) => {
                let _ = stream.set_nodelay(true);
                return Ok(stream);
            }
            Ok(Err(error)) => last = format!("{address}: {error}"),
            Err(_) => last = format!("{address}: connection timed out"),
        }
    }
    Err(ended(CloseReason::Network, last))
}

pub(crate) struct Connection {
    handle: Handle<Client>,
    outcome: Arc<Mutex<Outcome>>,
    /// The address that was actually reached.
    pub(crate) peer: IpAddr,
}

impl Connection {
    fn lost(&self, fallback: impl Into<String>) -> Ended {
        let recorded = self
            .outcome
            .lock()
            .ok()
            .and_then(|outcome| outcome.disconnect.clone());
        ended(
            CloseReason::Network,
            recorded.unwrap_or_else(|| fallback.into()),
        )
    }

    pub(crate) async fn disconnect(&self) {
        let _ = self
            .handle
            .disconnect(Disconnect::ByApplication, "", "")
            .await;
    }

    /// Runs a command without a terminal and returns its output, bounded in size.
    pub(crate) async fn exec(&self, command: &str, limit: usize) -> Result<Vec<u8>, Ended> {
        let fail = |error: russh::Error| self.lost(error.to_string());
        let mut channel = self.handle.channel_open_session().await.map_err(fail)?;
        channel.exec(true, command).await.map_err(fail)?;
        let mut output = Vec::new();
        while let Some(message) = channel.wait().await {
            match message {
                ChannelMsg::Data { data } | ChannelMsg::ExtendedData { data, .. } => {
                    let room = limit.saturating_sub(output.len());
                    output.extend_from_slice(&data[..data.len().min(room)]);
                }
                ChannelMsg::Failure => {
                    return Err(ended(
                        CloseReason::Protocol,
                        "the server refused to run a command",
                    ));
                }
                ChannelMsg::Close => break,
                _ => {}
            }
        }
        Ok(output)
    }
}

pub(crate) async fn connect(
    config: &SshConfig,
    credentials: Credentials,
    events: &Events,
) -> Result<Connection, Ended> {
    events
        .status(format!("Connecting to {}…", config.host))
        .await;
    let stream = connect_tcp(&config.host, config.port).await?;
    let peer = stream
        .peer_addr()
        .map_err(|error| ended(CloseReason::Network, error.to_string()))?
        .ip()
        .to_canonical();

    let client_config = client::Config {
        client_id: russh::SshId::Standard(Cow::Borrowed("SSH-2.0-shellock")),
        preferred: Preferred {
            kex: Cow::Borrowed(KEX),
            key: Cow::Owned(host_key_algorithms(&config.known_host_algorithms)),
            cipher: Cow::Borrowed(CIPHERS),
            mac: Cow::Borrowed(MACS),
            ..Preferred::DEFAULT
        },
        keepalive_interval: Some(KEEPALIVE),
        nodelay: true,
        ..client::Config::default()
    };
    let outcome = Arc::new(Mutex::new(Outcome::default()));
    let client = Client {
        host: config.host.clone(),
        port: config.port,
        events: events.clone(),
        outcome: outcome.clone(),
    };
    // Not covered by a timeout: the user may take a while to check a fingerprint.
    let handle = client::connect_stream(Arc::new(client_config), stream, client)
        .await
        .map_err(|error| {
            if outcome.lock().is_ok_and(|outcome| outcome.rejected) {
                ended(CloseReason::HostKeyRejected, "host key not accepted")
            } else {
                ended(CloseReason::Network, describe_handshake_error(&error))
            }
        })?;
    let mut connection = Connection {
        handle,
        outcome,
        peer,
    };
    events.status("Authenticating…").await;
    authenticate(&mut connection, credentials, events).await?;
    Ok(connection)
}

fn describe_handshake_error(error: &russh::Error) -> String {
    match error {
        russh::Error::NoCommonAlgo { kind, theirs, .. } => format!(
            "no common {kind:?} algorithm; the server offers: {}",
            theirs.join(", ")
        ),
        other => other.to_string(),
    }
}

struct Progress {
    remaining: Vec<MethodKind>,
    done: bool,
}

impl Progress {
    fn update(&mut self, result: AuthResult) {
        match result {
            AuthResult::Success => self.done = true,
            AuthResult::Failure {
                remaining_methods, ..
            } => self.remaining = remaining_methods.to_vec(),
        }
    }

    fn allows(&self, method: MethodKind) -> bool {
        self.remaining.contains(&method)
    }
}

async fn authenticate(
    connection: &mut Connection,
    credentials: Credentials,
    events: &Events,
) -> Result<(), Ended> {
    let cancelled = || ended(CloseReason::AuthenticationFailed, "cancelled");
    let Credentials {
        username,
        password,
        private_key,
    } = credentials;
    let username = match username.filter(|name| !name.is_empty()) {
        Some(name) => name,
        None => {
            let field = PromptField {
                label: "Username".to_owned(),
                echo: true,
            };
            let mut answers = events
                .prompt("Log in", "", vec![field])
                .await
                .ok_or_else(cancelled)?;
            answers.remove(0)
        }
    };
    let key = match private_key.map(Zeroizing::new) {
        Some(data) => Some(PrivateKey::from_openssh(data.as_slice()).map_err(|_| {
            ended(
                CloseReason::AuthenticationFailed,
                "the stored key is damaged",
            )
        })?),
        None => None,
    };
    let mut key = key.map(Arc::new);
    let had_key = key.is_some();
    let mut saved_password = password
        .map(|bytes| String::from_utf8(bytes).map(Zeroizing::new))
        .transpose()
        .map_err(|_| {
            ended(
                CloseReason::AuthenticationFailed,
                "the password is not valid text",
            )
        })?
        .filter(|text| !text.is_empty());

    let mut progress = Progress {
        remaining: Vec::new(),
        done: false,
    };
    // Reveals which methods the server wants.
    let result = connection.handle.authenticate_none(&username).await;
    progress.update(result.map_err(|error| connection.lost(error.to_string()))?);

    let mut password_attempts = 0;
    let mut interactive_attempts = 0;
    while !progress.done {
        let fail = |error: russh::Error| ended(CloseReason::Network, error.to_string());
        if connection.handle.is_closed() {
            return Err(connection.lost("the server closed the connection during login"));
        }
        if progress.allows(MethodKind::PublicKey)
            && let Some(key) = key.take()
        {
            let hash = if key.algorithm().is_rsa() {
                // Without the extension the server predates it; SHA-2 is still the best guess.
                match connection
                    .handle
                    .best_supported_rsa_hash()
                    .await
                    .map_err(fail)?
                {
                    Some(Some(hash)) => Some(hash),
                    Some(None) => {
                        events
                            .status("The server only supports insecure RSA signatures")
                            .await;
                        continue;
                    }
                    None => Some(HashAlg::Sha512),
                }
            } else {
                None
            };
            let result = connection
                .handle
                .authenticate_publickey(&username, PrivateKeyWithHashAlg::new(key, hash))
                .await;
            progress.update(result.map_err(fail)?);
        } else if progress.allows(MethodKind::Password)
            && (saved_password.is_some() || password_attempts < INTERACTIVE_ATTEMPTS)
        {
            let password = match saved_password.take() {
                Some(password) => password,
                None => {
                    password_attempts += 1;
                    let field = PromptField {
                        label: "Password".to_owned(),
                        echo: false,
                    };
                    let mut answers = events
                        .prompt(format!("Password for {username}"), "", vec![field])
                        .await
                        .ok_or_else(cancelled)?;
                    Zeroizing::new(answers.remove(0))
                }
            };
            let result = connection
                .handle
                .authenticate_password(&username, password.as_str())
                .await;
            progress.update(result.map_err(fail)?);
        } else if progress.allows(MethodKind::KeyboardInteractive)
            && interactive_attempts < INTERACTIVE_ATTEMPTS
        {
            interactive_attempts += 1;
            let saved = saved_password.take();
            let result =
                keyboard_interactive(&mut connection.handle, &username, saved, events).await;
            match result.map_err(fail)? {
                Some(result) => progress.update(result),
                None => return Err(cancelled()),
            }
        } else {
            let detail = if had_key && progress.remaining == [MethodKind::PublicKey] {
                "the server did not accept the key"
            } else if progress.allows(MethodKind::PublicKey) && !had_key {
                "login failed; this server may require a key"
            } else {
                "the server did not accept the login"
            };
            return Err(ended(CloseReason::AuthenticationFailed, detail));
        }
    }
    Ok(())
}

/// Returns `None` when the user cancels.
async fn keyboard_interactive(
    handle: &mut Handle<Client>,
    username: &str,
    mut saved_password: Option<Zeroizing<String>>,
    events: &Events,
) -> Result<Option<AuthResult>, russh::Error> {
    let mut response = handle
        .authenticate_keyboard_interactive_start(username, None)
        .await?;
    loop {
        let (name, instructions, prompts) = match response {
            KeyboardInteractiveAuthResponse::Success => return Ok(Some(AuthResult::Success)),
            KeyboardInteractiveAuthResponse::Failure {
                remaining_methods,
                partial_success,
            } => {
                return Ok(Some(AuthResult::Failure {
                    remaining_methods,
                    partial_success,
                }));
            }
            KeyboardInteractiveAuthResponse::InfoRequest {
                name,
                instructions,
                prompts,
            } => (name, instructions, prompts),
        };
        let answers = if prompts.is_empty() {
            Vec::new()
        } else if let [only] = prompts.as_slice()
            && !only.echo
            && only.prompt.to_lowercase().contains("password")
            && let Some(password) = saved_password.take()
        {
            vec![password.to_string()]
        } else {
            let fields = prompts
                .into_iter()
                .map(|prompt| PromptField {
                    label: prompt.prompt.trim().trim_end_matches(':').to_owned(),
                    echo: prompt.echo,
                })
                .collect();
            let title = if name.is_empty() {
                format!("Log in as {username}")
            } else {
                name
            };
            match events.prompt(title, instructions, fields).await {
                Some(answers) => answers,
                None => return Ok(None),
            }
        };
        response = handle
            .authenticate_keyboard_interactive_respond(answers)
            .await?;
    }
}

pub(crate) async fn run(
    config: SshConfig,
    credentials: Credentials,
    size: TerminalSize,
    snippets: Vec<String>,
    events: Events,
    commands: mpsc::UnboundedReceiver<Command>,
) -> Ended {
    let connection = match connect(&config, credentials, &events).await {
        Ok(connection) => connection,
        Err(reason) => return reason,
    };
    let result = shell(&connection, size, snippets, &events, commands).await;
    connection.disconnect().await;
    result
}

async fn shell(
    connection: &Connection,
    size: TerminalSize,
    snippets: Vec<String>,
    events: &Events,
    mut commands: mpsc::UnboundedReceiver<Command>,
) -> Ended {
    let opened = async {
        let channel = connection.handle.channel_open_session().await?;
        channel
            .request_pty(false, TERM, size.columns, size.rows, 0, 0, &[])
            .await?;
        channel.request_shell(true).await?;
        Ok::<_, russh::Error>(channel)
    };
    let channel = match opened.await {
        Ok(channel) => channel,
        Err(error) => return connection.lost(error.to_string()),
    };
    let (mut reader, writer) = channel.split();
    events.send(SessionEvent::Connected).await;

    let (output_seen, mut outputs) = mpsc::channel::<()>(1);
    let read = async {
        let mut exit = None;
        while let Some(message) = reader.wait().await {
            match message {
                ChannelMsg::Data { data } | ChannelMsg::ExtendedData { data, .. } => {
                    events.output(data.to_vec()).await;
                    let _ = output_seen.try_send(());
                }
                ChannelMsg::ExitStatus { exit_status } => exit = Some(exit_status),
                ChannelMsg::Failure => {
                    return ended(CloseReason::Protocol, "the server refused to start a shell");
                }
                ChannelMsg::Close => {
                    let detail = match exit {
                        None | Some(0) => String::new(),
                        Some(status) => format!("exit status {status}"),
                    };
                    return ended(CloseReason::RemoteExit, detail);
                }
                _ => {}
            }
        }
        match exit {
            Some(_) => ended(CloseReason::RemoteExit, ""),
            None => connection.lost("connection lost"),
        }
    };
    // Separate from reading, because writing waits for the server's window.
    let write = async {
        let mut startup = Startup::new(snippets);
        loop {
            let result = tokio::select! {
                Some(command) = commands.recv() => match command {
                    Command::Write(data) => writer.data_bytes(data).await,
                    Command::Resize(size) => {
                        writer.window_change(size.columns, size.rows, 0, 0).await
                    }
                    Command::Suspend(reply) => {
                        let _ = reply.send(None);
                        Ok(())
                    }
                    Command::NetworkChanged | Command::Resume => Ok(()),
                },
                Some(()) = outputs.recv() => {
                    startup.note_output();
                    Ok(())
                }
                snippet = startup.next() => writer.data_bytes(snippet).await,
            };
            if result.is_err() {
                // The reader reports why the channel ended.
                return;
            }
        }
    };
    tokio::pin!(read);
    tokio::select! {
        result = &mut read => result,
        () = write => read.await,
    }
}
