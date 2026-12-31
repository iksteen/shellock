//! SSH connections: transport, host key check, authentication and the shell.

use futures_util::StreamExt;
use futures_util::stream::FuturesUnordered;
use std::borrow::Cow;
use std::net::{IpAddr, SocketAddr};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use russh::client::{self, AuthResult, Handle, KeyboardInteractiveAuthResponse};
use russh::keys::{Algorithm, EcdsaCurve, HashAlg, PrivateKey, PrivateKeyWithHashAlg, PublicKey};
use russh::{ChannelMsg, ChannelOpenFailure, Disconnect, MethodKind, Preferred, cipher, kex, mac};
use russh_sftp::client::{self as sftp, SftpSession};
use tokio::net::TcpStream;
use tokio::sync::{mpsc, watch};
use tokio::time::timeout;
use zeroize::Zeroizing;

use crate::hops::{self, BoxStream, Chain, Hop};
use crate::session::{
    CloseReason, Command, ConnectStep, Ended, Events, HostKey, LoginAnswer, PromptField,
    PromptKind, Secrets, SessionEvent, TerminalSize, ended, unless_closed,
};
use crate::startup::Startup;

const TERM: &str = "xterm-256color";
pub(crate) const CONNECT_TIMEOUT: Duration = Duration::from_secs(15);
const KEEPALIVE: Duration = Duration::from_secs(30);
/// Passwords or one-time codes the user may try per connection.
const INTERACTIVE_ATTEMPTS: u32 = 3;
/// What a server may send before it confirms that there is a shell.
const MAX_EARLY_OUTPUT: usize = 1 << 20;
/// How long an SFTP request may go unanswered.
const SFTP_TIMEOUT_SECS: u64 = 30;

/// For the server to start SFTP on a channel.
const SFTP_START_TIMEOUT: Duration = Duration::from_secs(30);

/// For a connection to say goodbye after it was closed here; a dead network would never answer.
pub(crate) const DISCONNECT_TIMEOUT: Duration = Duration::from_secs(3);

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
    host_key: Option<PublicKey>,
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
        if let Ok(mut outcome) = self.outcome.lock() {
            outcome.rejected = !accepted;
            outcome.host_key = accepted.then(|| key.clone());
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
    host: String,
    /// The address that was actually reached, if this device connected directly.
    pub(crate) peer: Option<IpAddr>,
    username: String,
    /// The hops on the way to this server, closed together with it.
    chain: Chain,
}

impl Connection {
    pub(crate) fn host(&self) -> &str {
        &self.host
    }

    /// A tunnel from this server to `host`.
    pub(crate) async fn tunnel(&self, host: &str, port: u16) -> Result<BoxStream, Ended> {
        let channel = self
            .handle
            .channel_open_direct_tcpip(host, u32::from(port), "127.0.0.1", 0)
            .await
            .map_err(|error| {
                let via = self.host();
                let detail = match error {
                    russh::Error::ChannelOpenFailure(reason) => {
                        let why = match reason {
                            ChannelOpenFailure::AdministrativelyProhibited => {
                                "it does not allow tunnels".to_owned()
                            }
                            ChannelOpenFailure::ConnectFailed => "it could not connect".to_owned(),
                            ChannelOpenFailure::Other { reason, .. } if !reason.is_empty() => {
                                reason
                            }
                            other => format!("{other:?}"),
                        };
                        format!("{via} did not open a tunnel to {host}, port {port}: {why}")
                    }
                    other => format!("{via}: {other}"),
                };
                ended(CloseReason::Network, detail)
            })?;
        Ok(Box::new(channel.into_stream()))
    }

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

    /// Also closes the hops on the way.
    pub(crate) async fn disconnect(&self) {
        self.disconnect_alone().await;
        self.chain.close().await;
    }

    /// Only this connection, for a hop, which has no hops of its own.
    pub(crate) async fn disconnect_alone(&self) {
        let _ = self
            .handle
            .disconnect(Disconnect::ByApplication, "", "")
            .await;
    }

    /// Starts SFTP on a channel of its own, if the server does so in time.
    pub(crate) async fn open_files(&self) -> Result<SftpSession, Ended> {
        tokio::time::timeout(SFTP_START_TIMEOUT, self.start_files())
            .await
            .unwrap_or_else(|_| {
                Err(ended(
                    CloseReason::Protocol,
                    format!("{} did not start SFTP in time", self.host),
                ))
            })
    }

    async fn start_files(&self) -> Result<SftpSession, Ended> {
        let fail = |error: russh::Error| self.lost(error.to_string());
        let mut channel = self.handle.channel_open_session().await.map_err(fail)?;
        channel
            .request_subsystem(true, "sftp")
            .await
            .map_err(fail)?;
        loop {
            match channel.wait().await {
                Some(ChannelMsg::Success) => break,
                Some(ChannelMsg::Failure | ChannelMsg::Close) => {
                    return Err(ended(
                        CloseReason::Protocol,
                        format!("{} does not offer SFTP", self.host),
                    ));
                }
                Some(_) => {}
                None => return Err(self.lost("connection lost")),
            }
        }
        let config = sftp::Config {
            request_timeout_secs: SFTP_TIMEOUT_SECS,
            ..sftp::Config::default()
        };
        SftpSession::new_with_config(channel.into_stream(), config)
            .await
            .map_err(|error| {
                ended(
                    CloseReason::Protocol,
                    format!("SFTP did not start: {error}"),
                )
            })
    }

    /// Resolves when the connection has ended, from either side.
    pub(crate) async fn closed(&self) {
        while !self.handle.is_closed() {
            tokio::time::sleep(Duration::from_secs(1)).await;
        }
    }

    /// Runs a command without a terminal and returns its output, bounded in size.
    pub(crate) async fn exec(
        &self,
        command: &str,
        input: Option<Vec<u8>>,
        limit: usize,
    ) -> Result<Vec<u8>, Ended> {
        let fail = |error: russh::Error| self.lost(error.to_string());
        let mut channel = self.handle.channel_open_session().await.map_err(fail)?;
        channel.exec(true, command).await.map_err(fail)?;
        if let Some(input) = input {
            channel.data_bytes(input).await.map_err(fail)?;
            channel.eof().await.map_err(fail)?;
        }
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

/// Connects through `hops` and logs in.
///
/// `installing` is a key that the server need not know yet: refusing it is no problem.
pub(crate) async fn connect(
    config: &SshConfig,
    secrets: Secrets,
    hops: Vec<Hop>,
    installing: Option<&PublicKey>,
    events: &Events,
) -> Result<Connection, Ended> {
    let index = hops.len();
    let reached = hops::reach(hops, &config.host, config.port, events).await?;
    let events = events.at_hop(index);
    match handshake(
        reached.stream,
        reached.peer,
        config,
        secrets,
        installing,
        &events,
    )
    .await
    {
        Ok(mut connection) => {
            connection.chain = reached.chain;
            Ok(connection)
        }
        Err(reason) => {
            reached.chain.close().await;
            Err(reason)
        }
    }
}

/// Checks the server's identity on a stream that is already open, and logs in.
pub(crate) async fn handshake(
    stream: BoxStream,
    peer: Option<IpAddr>,
    config: &SshConfig,
    secrets: Secrets,
    installing: Option<&PublicKey>,
    events: &Events,
) -> Result<Connection, Ended> {
    events
        .status(ConnectStep::Verify, "Checking the server's identity…")
        .await;

    let client_config = client_config(host_key_algorithms(&config.known_host_algorithms));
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
        host: config.host.clone(),
        peer,
        username: String::new(),
        chain: Chain::default(),
    };
    events.status(ConnectStep::Login, "Logging in…").await;
    authenticate(&mut connection, secrets, installing, events).await?;
    Ok(connection)
}

fn client_config(host_keys: Vec<Algorithm>) -> client::Config {
    client::Config {
        client_id: russh::SshId::Standard(Cow::Borrowed("SSH-2.0-shellock")),
        preferred: Preferred {
            kex: Cow::Borrowed(KEX),
            key: Cow::Owned(host_keys),
            cipher: Cow::Borrowed(CIPHERS),
            mac: Cow::Borrowed(MACS),
            ..Preferred::DEFAULT
        },
        keepalive_interval: Some(KEEPALIVE),
        nodelay: true,
        ..client::Config::default()
    }
}

/// Accepts only the server that the user accepted before.
struct SameServer(PublicKey);

impl client::Handler for SameServer {
    type Error = russh::Error;

    async fn check_server_key(
        &mut self,
        presented: &russh::keys::PublicKeyOrCertificate,
    ) -> Result<bool, Self::Error> {
        Ok(matches!(
            presented,
            russh::keys::PublicKeyOrCertificate::PublicKey { key, .. }
                if key.key_data() == self.0.key_data()
        ))
    }
}

/// Never signs. Being asked to means that the server would take the key.
struct Probe;

enum Probed {
    Accepted,
    Failed,
}

impl From<russh::SendError> for Probed {
    fn from(_: russh::SendError) -> Self {
        Self::Failed
    }
}

impl russh::Signer for Probe {
    type Error = Probed;

    async fn auth_sign(
        &mut self,
        _: &russh::keys::agent::AgentIdentity,
        _: Option<HashAlg>,
        _: Vec<u8>,
    ) -> Result<Vec<u8>, Probed> {
        Err(Probed::Accepted)
    }
}

impl Connection {
    /// Whether the server would let this key log in to the same account. Needs a connection
    /// of its own, but not the private key. `None` if that cannot be found out.
    pub(crate) async fn accepts(&self, config: &SshConfig, key: PublicKey) -> Option<bool> {
        let host_key = self.outcome.lock().ok()?.host_key.clone()?;
        let algorithms = host_key_algorithms(&[host_key.algorithm().to_string()]);
        let (stream, _) = self
            .chain
            .tunnel(&config.host, config.port, None)
            .await
            .ok()?;
        let config = Arc::new(client_config(algorithms));
        let mut handle = client::connect_stream(config, stream, SameServer(host_key))
            .await
            .ok()?;
        let hash = key.algorithm().is_rsa().then_some(HashAlg::Sha512);
        let result = handle
            .authenticate_publickey_with(&self.username, key, hash, &mut Probe)
            .await;
        let _ = handle.disconnect(Disconnect::ByApplication, "", "").await;
        match result {
            Ok(AuthResult::Failure { .. }) => Some(false),
            Ok(AuthResult::Success) | Err(Probed::Accepted) => Some(true),
            Err(Probed::Failed) => None,
        }
    }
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
    secrets: Secrets,
    installing: Option<&PublicKey>,
    events: &Events,
) -> Result<(), Ended> {
    let cancelled = || ended(CloseReason::AuthenticationFailed, "cancelled");
    let Secrets {
        username,
        password,
        private_key,
    } = secrets;
    let username = match username.filter(|name| !name.is_empty()) {
        Some(name) => name,
        None => {
            let field = PromptField {
                label: "Username".to_owned(),
                echo: true,
            };
            let mut answers = events
                .prompt(PromptKind::Username, "Log in", "", None, vec![field])
                .await
                .ok_or_else(cancelled)?;
            answers.remove(0)
        }
    };
    let damaged = || {
        ended(
            CloseReason::AuthenticationFailed,
            "the stored key is damaged",
        )
    };
    let mut key = private_key
        .map(|data| PrivateKey::from_openssh(data.as_slice()))
        .transpose()
        .map_err(|_| damaged())?;
    let mut key_tried = false;
    let mut password = password
        .map(|bytes| std::str::from_utf8(&bytes).map(|text| Zeroizing::new(text.to_owned())))
        .transpose()
        .map_err(|_| {
            ended(
                CloseReason::AuthenticationFailed,
                "the password is not valid text",
            )
        })?
        .filter(|text| !text.is_empty());

    let status = async |message: String| events.status(ConnectStep::Login, message).await;
    let mut progress = Progress {
        remaining: Vec::new(),
        done: false,
    };
    // Reveals which methods the server wants.
    let result = connection.handle.authenticate_none(&username).await;
    progress.update(result.map_err(|error| connection.lost(error.to_string()))?);
    if !progress.done {
        let methods: Vec<&str> = progress.remaining.iter().map(Into::into).collect();
        status(format!("The server accepts: {}", methods.join(", "))).await;
    }

    let mut problem: Option<String> = None;
    let mut halfway = false;
    let mut login_attempts = 0;
    let mut interactive_attempts = 0;
    while !progress.done {
        let fail = |error: russh::Error| ended(CloseReason::Network, error.to_string());
        if connection.handle.is_closed() {
            return Err(connection.lost("the server closed the connection during login"));
        }
        let by_key = progress.allows(MethodKind::PublicKey);
        let by_password = progress.allows(MethodKind::Password);
        let by_questions = progress.allows(MethodKind::KeyboardInteractive)
            && interactive_attempts < INTERACTIVE_ATTEMPTS;
        // Most servers ask for the password as a question. Before that, the user should be able
        // to choose a key; not halfway, when the next question is more likely about a code.
        let choose_first = by_questions && by_key && !halfway && password.is_none();

        if by_key && let Some(key) = key.take() {
            key_tried = true;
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
                        let reason = "The server only supports insecure RSA signatures";
                        status(reason.to_owned()).await;
                        problem = Some(reason.to_owned());
                        continue;
                    }
                    None => Some(HashAlg::Sha512),
                }
            } else {
                None
            };
            status(format!("Trying the key ({})…", key.algorithm())).await;
            let is_new =
                installing.is_some_and(|new| new.key_data() == key.public_key().key_data());
            let key = PrivateKeyWithHashAlg::new(Arc::new(key), hash);
            let result = connection
                .handle
                .authenticate_publickey(&username, key)
                .await
                .map_err(fail)?;
            problem = explain(&result, "The server did not accept the key");
            if is_new && problem.take().is_some() {
                status("The server does not know this key yet".to_owned()).await;
            }
            note_step(&result, &mut halfway, events).await;
            progress.update(result);
        } else if by_password && let Some(password) = password.take() {
            status("Sending the password…".to_owned()).await;
            let result = connection
                .handle
                .authenticate_password(&username, password.as_str())
                .await
                .map_err(fail)?;
            problem = explain(&result, "The server did not accept the password");
            note_step(&result, &mut halfway, events).await;
            progress.update(result);
        } else if login_attempts < INTERACTIVE_ATTEMPTS
            && (by_password || choose_first || by_key && !by_questions)
        {
            login_attempts += 1;
            if password.take().is_some() {
                problem = Some("This server does not accept passwords".to_owned());
            }
            let title = format!("Log in as {username}");
            match events
                .ask_login(title, problem.take(), by_password || by_questions, by_key)
                .await
                .ok_or_else(cancelled)?
            {
                LoginAnswer::Password(text) => password = Some(text),
                LoginAnswer::Key(data) => {
                    key = Some(PrivateKey::from_openssh(data.as_slice()).map_err(|_| damaged())?);
                }
            }
        } else if by_questions {
            interactive_attempts += 1;
            let given = password.take();
            let result = keyboard_interactive(
                &mut connection.handle,
                &username,
                given,
                problem.take(),
                events,
            )
            .await
            .map_err(fail)?
            .ok_or_else(cancelled)?;
            problem = explain(&result, "The server did not accept that answer");
            note_step(&result, &mut halfway, events).await;
            progress.update(result);
        } else {
            let detail = if key_tried && progress.remaining == [MethodKind::PublicKey] {
                "the server did not accept the key"
            } else {
                "the server did not accept the login"
            };
            return Err(ended(CloseReason::AuthenticationFailed, detail));
        }
        if let Some(problem) = &problem {
            status(problem.clone()).await;
        }
    }
    status(format!("Logged in as {username}")).await;
    connection.username = username;
    Ok(())
}

/// Whether the server wants something else in addition.
fn is_partial(result: &AuthResult) -> bool {
    matches!(
        result,
        AuthResult::Failure {
            partial_success: true,
            ..
        }
    )
}

async fn note_step(result: &AuthResult, halfway: &mut bool, events: &Events) {
    if is_partial(result) {
        *halfway = true;
        events.login_step_accepted().await;
    }
}

/// Whether a question asks for the account's password, and not for a new or one-time one.
fn asks_password(prompt: &str) -> bool {
    let label = prompt.trim().to_lowercase();
    // OpenSSH puts "(user@host)" in front of it.
    let label = match label
        .strip_prefix('(')
        .and_then(|rest| rest.split_once(')'))
    {
        Some((account, rest)) if account.contains('@') => rest,
        _ => &label,
    };
    let label = label.trim().trim_end_matches(':').trim_end();
    label == "password" || label.ends_with("'s password") || label.starts_with("password for ")
}

/// The message for an attempt that brought the login no further.
fn explain(result: &AuthResult, message: &str) -> Option<String> {
    let rejected = matches!(result, AuthResult::Failure { .. }) && !is_partial(result);
    rejected.then(|| message.to_owned())
}

/// Returns `None` when the user cancels.
async fn keyboard_interactive(
    handle: &mut Handle<Client>,
    username: &str,
    mut saved_password: Option<Zeroizing<String>>,
    mut problem: Option<String>,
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
            && asks_password(&only.prompt)
            && let Some(password) = saved_password.take()
        {
            vec![password.to_string()]
        } else {
            let fields: Vec<PromptField> = prompts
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
            let kind = match fields.as_slice() {
                [only] if !only.echo && asks_password(&only.label) => PromptKind::Login {
                    password: true,
                    key: false,
                },
                _ => PromptKind::Server,
            };
            match events
                .prompt(kind, title, instructions, problem.take(), fields)
                .await
            {
                Some(answers) => answers,
                None => return Ok(None),
            }
        };
        response = handle
            .authenticate_keyboard_interactive_respond(answers)
            .await?;
    }
}

#[allow(clippy::too_many_arguments)]
pub(crate) async fn run(
    config: SshConfig,
    secrets: Secrets,
    hops: Vec<Hop>,
    size: TerminalSize,
    snippets: Vec<String>,
    events: Events,
    commands: mpsc::UnboundedReceiver<Command>,
    mut close: watch::Receiver<bool>,
) -> Ended {
    let connection =
        match unless_closed(&mut close, connect(&config, secrets, hops, None, &events)).await {
            None => return ended(CloseReason::LocalClose, ""),
            Some(Ok(connection)) => connection,
            Some(Err(reason)) => return reason,
        };
    let shell = shell(&connection, size, snippets, &events, commands);
    let result = unless_closed(&mut close, shell)
        .await
        .unwrap_or_else(|| ended(CloseReason::LocalClose, ""));
    // Always, as SFTP on this connection would keep it open.
    let _ = tokio::time::timeout(DISCONNECT_TIMEOUT, connection.disconnect()).await;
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
    let mut channel = match opened.await {
        Ok(channel) => channel,
        Err(error) => return connection.lost(error.to_string()),
    };
    // Output may come before the answer.
    let mut early: Vec<u8> = Vec::new();
    loop {
        match channel.wait().await {
            Some(ChannelMsg::Success) => break,
            Some(ChannelMsg::Data { data } | ChannelMsg::ExtendedData { data, .. }) => {
                early.extend_from_slice(&data);
                if early.len() > MAX_EARLY_OUTPUT {
                    return ended(CloseReason::Protocol, "the server did not start a shell");
                }
            }
            Some(ChannelMsg::Failure | ChannelMsg::Close) => {
                return ended(CloseReason::Protocol, "the server refused to start a shell");
            }
            Some(_) => {}
            None => return connection.lost("connection lost"),
        }
    }
    let (mut reader, writer) = channel.split();
    events.send(SessionEvent::Connected).await;
    let had_output = !early.is_empty();
    if had_output {
        events.output(early).await;
    }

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
        if had_output {
            startup.note_output();
        }
        // Started beside the terminal, which keeps taking keys meanwhile.
        let mut opening = FuturesUnordered::new();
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
                    Command::OpenFiles(reply) => {
                        opening.push(async move {
                            let _ = reply.send(connection.open_files().await);
                        });
                        Ok(())
                    }
                    Command::NetworkChanged | Command::Follow(_) | Command::Resume => Ok(()),
                },
                Some(()) = opening.next(), if !opening.is_empty() => Ok(()),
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

#[cfg(test)]
mod tests {
    use super::asks_password;

    #[test]
    fn tells_the_account_password_from_other_questions() {
        for prompt in [
            "Password: ",
            "password",
            "(me@host) Password: ",
            "me@host's password: ",
            "Password for me@host:",
        ] {
            assert!(asks_password(prompt), "{prompt}");
        }
        for prompt in [
            "One-time password: ",
            "Password (one-time): ",
            "(me@host) One-time password: ",
            "New password: ",
            "Retype new password: ",
            "(current) UNIX password: ",
            "(current) Password: ",
            "Password and code: ",
            "Code: ",
        ] {
            assert!(!asks_password(prompt), "{prompt}");
        }
    }
}
