//! The protocol-independent session interface used by the app.

use std::future::Future;
use std::sync::{Arc, Mutex, MutexGuard, OnceLock, PoisonError};
use std::time::Duration;

use tokio::runtime::Runtime;
use tokio::sync::{mpsc, oneshot, watch};
use zeroize::Zeroizing;

use crate::check;
use crate::files;
use crate::hops::Hop;
use crate::install;
use crate::mosh::{self, MoshConfig};
use crate::ssh::{self, SshConfig};
use crate::telnet::{self, TelnetConfig};

/// Pending events before a session stops reading from the network.
const EVENT_QUEUE: usize = 32;
/// How long `suspend` waits for a session to come to rest.
const SUSPEND_TIMEOUT: Duration = Duration::from_secs(3);

#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Record)]
pub struct TerminalSize {
    pub columns: u32,
    pub rows: u32,
}

/// Secrets resolved by the app for one connection attempt.
#[derive(uniffi::Record)]
pub struct Credentials {
    /// Asked for when absent.
    pub username: Option<String>,
    /// UTF-8 password.
    pub password: Option<Vec<u8>>,
    /// Unencrypted OpenSSH private key, as produced by `import_key`.
    pub private_key: Option<Vec<u8>>,
}

/// [`Credentials`] that are wiped however the attempt ends.
pub(crate) struct Secrets {
    pub username: Option<String>,
    pub password: Option<Zeroizing<Vec<u8>>>,
    pub private_key: Option<Zeroizing<Vec<u8>>>,
}

impl From<Credentials> for Secrets {
    fn from(credentials: Credentials) -> Self {
        Self {
            username: credentials.username,
            password: credentials.password.map(Zeroizing::new),
            private_key: credentials.private_key.map(Zeroizing::new),
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct HostKey {
    pub host: String,
    pub port: u16,
    pub algorithm: String,
    /// `SHA256:…`, as printed by `ssh-keygen -l`.
    pub fingerprint: String,
    /// `algorithm base64`, as found in `known_hosts`.
    pub public_key: String,
}

#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct PromptField {
    pub label: String,
    /// Whether the typed text may be shown.
    pub echo: bool,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum CloseReason {
    /// The remote shell ended or the server closed the session.
    RemoteExit,
    /// The app asked for it.
    LocalClose,
    /// The app asked for it, but `mosh-server` did not confirm it and may still be running.
    LocalCloseUnconfirmed,
    /// The network connection could not be made or was lost.
    Network,
    AuthenticationFailed,
    HostKeyRejected,
    /// `mosh-server` could not be started.
    MoshUnavailable,
    /// The peer broke the protocol, or an internal limit was reached.
    Protocol,
}

/// The stages of a connection attempt, in order. Not every protocol has all of them.
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum ConnectStep {
    Connect,
    Verify,
    Login,
    Mosh,
    /// Adding a public key to the account.
    Install,
}

/// What a prompt is about.
#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum PromptKind {
    Username,
    /// A way to log in. With `password` there is one field for it; with `key` the
    /// answer may also be `Session::answer_key`.
    Login {
        password: bool,
        key: bool,
    },
    /// Questions from the server itself, such as a one-time code.
    Server,
}

#[derive(Clone, Debug, PartialEq, uniffi::Enum)]
pub enum SessionEvent {
    /// Bytes for the terminal.
    Output { data: Vec<u8> },
    /// Progress worth showing while connecting. Never contains secrets.
    ///
    /// `hop` in this and other events: which jump host or proxy it is about, from 0, in the
    /// order of the route; the host itself has the number after the last hop.
    Status {
        hop: u32,
        step: ConnectStep,
        message: String,
    },
    /// The shell is usable.
    Connected,
    /// Answer with `Session::answer_host_key`.
    VerifyHostKey { hop: u32, key: HostKey },
    /// Answer with `Session::answer_prompt`.
    Prompt {
        hop: u32,
        kind: PromptKind,
        title: String,
        instructions: String,
        /// Why the previous answer, or a stored secret, did not work.
        problem: Option<String>,
        fields: Vec<PromptField>,
    },
    /// The server accepted the last way to log in, but wants another one in addition.
    LoginStepAccepted { hop: u32 },
    /// `Session::install_key` only: the key is in place, and may have been before.
    KeyInstalled {
        already: bool,
        /// Whether the server would let it log in, or `None` if that could not be found out.
        accepted: Option<bool>,
    },
    /// Mosh only: the server stopped responding, or is back.
    Reachable { reachable: bool },
    /// Always the last event.
    Closed { reason: CloseReason, detail: String },
}

/// Why a session task ended, with a message for the user.
pub(crate) type Ended = (CloseReason, String);

pub(crate) fn ended(reason: CloseReason, detail: impl Into<String>) -> Ended {
    (reason, detail.into())
}

pub(crate) enum Command {
    Write(Vec<u8>),
    Resize(TerminalSize),
    NetworkChanged,
    Follow(String),
    Suspend(oneshot::Sender<Option<Vec<u8>>>),
    Resume,
    /// SSH only: an SFTP session on the same connection. Other protocols drop the sender.
    OpenFiles(oneshot::Sender<Result<russh_sftp::client::SftpSession, Ended>>),
}

enum Answer {
    HostKey(bool),
    Prompt(Option<Vec<String>>),
    Key(Zeroizing<Vec<u8>>),
}

/// How the user chose to log in.
pub(crate) enum LoginAnswer {
    Password(Zeroizing<String>),
    Key(Zeroizing<Vec<u8>>),
}

type PendingAnswer = Arc<Mutex<Option<oneshot::Sender<Answer>>>>;

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

/// The session task's side of the event stream. Cheap to clone.
#[derive(Clone)]
pub(crate) struct Events {
    sender: mpsc::Sender<SessionEvent>,
    pending: PendingAnswer,
    /// What the events of a connection attempt are about; see [`SessionEvent::Status`].
    hop: u32,
}

impl Events {
    pub(crate) async fn send(&self, event: SessionEvent) {
        // A closed receiver means the app dropped the session; its task is ending too.
        let _ = self.sender.send(event).await;
    }

    pub(crate) async fn output(&self, data: impl Into<Vec<u8>>) {
        self.send(SessionEvent::Output { data: data.into() }).await;
    }

    /// The same stream, for the events about hop `index`.
    pub(crate) fn at_hop(&self, index: usize) -> Self {
        Self {
            hop: u32::try_from(index).unwrap_or(u32::MAX),
            ..self.clone()
        }
    }

    pub(crate) async fn status(&self, step: ConnectStep, message: impl Into<String>) {
        let message = message.into();
        let hop = self.hop;
        self.send(SessionEvent::Status { hop, step, message }).await;
    }

    pub(crate) async fn login_step_accepted(&self) {
        let hop = self.hop;
        self.send(SessionEvent::LoginStepAccepted { hop }).await;
    }

    async fn ask(&self, question: SessionEvent) -> Option<Answer> {
        let (sender, receiver) = oneshot::channel();
        *lock(&self.pending) = Some(sender);
        self.send(question).await;
        receiver.await.ok()
    }

    pub(crate) async fn verify_host_key(&self, key: HostKey) -> bool {
        matches!(
            self.ask(SessionEvent::VerifyHostKey { hop: self.hop, key })
                .await,
            Some(Answer::HostKey(true))
        )
    }

    /// Returns `None` when the user cancels, otherwise one answer per field.
    pub(crate) async fn prompt(
        &self,
        kind: PromptKind,
        title: impl Into<String>,
        instructions: impl Into<String>,
        problem: Option<String>,
        fields: Vec<PromptField>,
    ) -> Option<Vec<String>> {
        let expected = fields.len();
        let question = SessionEvent::Prompt {
            hop: self.hop,
            kind,
            title: title.into(),
            instructions: instructions.into(),
            problem,
            fields,
        };
        match self.ask(question).await {
            Some(Answer::Prompt(Some(answers))) if answers.len() == expected => Some(answers),
            _ => None,
        }
    }

    /// Lets the user choose between the ways to log in that the server accepts.
    pub(crate) async fn ask_login(
        &self,
        title: impl Into<String>,
        problem: Option<String>,
        password: bool,
        key: bool,
    ) -> Option<LoginAnswer> {
        let field = PromptField {
            label: "Password".to_owned(),
            echo: false,
        };
        let question = SessionEvent::Prompt {
            hop: self.hop,
            kind: PromptKind::Login { password, key },
            title: title.into(),
            instructions: String::new(),
            problem,
            fields: if password { vec![field] } else { Vec::new() },
        };
        match self.ask(question).await {
            Some(Answer::Prompt(Some(mut answers))) if password && answers.len() == 1 => {
                Some(LoginAnswer::Password(Zeroizing::new(answers.remove(0))))
            }
            Some(Answer::Key(data)) if key => Some(LoginAnswer::Key(data)),
            _ => None,
        }
    }
}

pub(crate) fn runtime() -> &'static Runtime {
    static RUNTIME: OnceLock<Runtime> = OnceLock::new();
    RUNTIME.get_or_init(|| {
        tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .thread_name("shellock-net")
            .enable_all()
            .build()
            .expect("the Tokio runtime can be created")
    })
}

/// One running terminal session.
#[derive(uniffi::Object)]
pub struct Session {
    pub(crate) commands: mpsc::UnboundedSender<Command>,
    events: Mutex<mpsc::Receiver<SessionEvent>>,
    pending: PendingAnswer,
    close: watch::Sender<bool>,
}

impl Session {
    fn start<F, T>(task: F) -> Arc<Self>
    where
        F: FnOnce(Events, mpsc::UnboundedReceiver<Command>, watch::Receiver<bool>) -> T,
        T: Future<Output = Ended> + Send + 'static,
    {
        let (command_sender, command_receiver) = mpsc::unbounded_channel();
        let (event_sender, event_receiver) = mpsc::channel(EVENT_QUEUE);
        let (close_sender, close_receiver) = watch::channel(false);
        let pending = PendingAnswer::default();
        let events = Events {
            sender: event_sender,
            pending: pending.clone(),
            hop: 0,
        };
        let closing = close_receiver.clone();
        let task = task(events.clone(), command_receiver, close_receiver);
        runtime().spawn(async move {
            // A separate task, so that a panic still produces a final event.
            let (reason, detail) = match tokio::spawn(task).await {
                // Closing also cancels a pending question, which can look like a failed login.
                Ok((reason, _))
                    if *closing.borrow() && reason != CloseReason::LocalCloseUnconfirmed =>
                {
                    ended(CloseReason::LocalClose, "")
                }
                Ok(ended) => ended,
                Err(_) => ended(CloseReason::Protocol, "internal error in the session"),
            };
            events.send(SessionEvent::Closed { reason, detail }).await;
        });
        Arc::new(Self {
            commands: command_sender,
            events: Mutex::new(event_receiver),
            pending,
            close: close_sender,
        })
    }

    fn answer(&self, answer: Answer) {
        if let Some(sender) = lock(&self.pending).take() {
            let _ = sender.send(answer);
        }
    }
}

/// Resolves when the session is asked to close, or its handle is dropped.
pub(crate) async fn close_requested(close: &mut watch::Receiver<bool>) {
    let _ = close.wait_for(|requested| *requested).await;
}

/// `work`, unless the session is asked to close first.
pub(crate) async fn unless_closed<T>(
    close: &mut watch::Receiver<bool>,
    work: impl Future<Output = T>,
) -> Option<T> {
    tokio::select! {
        biased;
        () = close_requested(close) => None,
        result = work => Some(result),
    }
}

/// Runs a protocol that needs no orderly shutdown until it ends or is closed.
async fn until_closed(
    mut close: watch::Receiver<bool>,
    session: impl Future<Output = Ended>,
) -> Ended {
    tokio::select! {
        // First, because closing also cancels a pending question.
        biased;
        () = close_requested(&mut close) => ended(CloseReason::LocalClose, ""),
        result = session => result,
    }
}

#[uniffi::export]
impl Session {
    #[uniffi::constructor]
    pub fn connect_ssh(
        config: SshConfig,
        credentials: Credentials,
        hops: Vec<Hop>,
        size: TerminalSize,
        snippets: Vec<String>,
    ) -> Arc<Self> {
        let secrets = Secrets::from(credentials);
        Self::start(move |events, commands, close| {
            ssh::run(
                config, secrets, hops, size, snippets, events, commands, close,
            )
        })
    }

    /// Logs in and adds a public key to the account's `authorized_keys`, then closes.
    #[uniffi::constructor]
    pub fn install_key(
        config: SshConfig,
        credentials: Credentials,
        hops: Vec<Hop>,
        public_key: String,
    ) -> Arc<Self> {
        let secrets = Secrets::from(credentials);
        Self::start(move |events, _, close| {
            until_closed(close, async move {
                install::run(config, secrets, hops, &public_key, events).await
            })
        })
    }

    /// Reaches the host through `hops` and, with `log_in`, logs in; then closes. Sends
    /// `Connected` if that worked.
    #[uniffi::constructor]
    pub fn test_route(
        config: SshConfig,
        credentials: Credentials,
        hops: Vec<Hop>,
        log_in: bool,
    ) -> Arc<Self> {
        let secrets = Secrets::from(credentials);
        Self::start(move |events, _, close| {
            until_closed(close, async move {
                check::run(config, secrets, hops, log_in, events).await
            })
        })
    }

    /// Logs in for SFTP only, with no shell; see `files`. Sends `Connected` once logged in.
    #[uniffi::constructor]
    pub fn connect_files(config: SshConfig, credentials: Credentials, hops: Vec<Hop>) -> Arc<Self> {
        let secrets = Secrets::from(credentials);
        Self::start(move |events, commands, close| {
            files::serve(config, secrets, hops, events, commands, close)
        })
    }

    #[uniffi::constructor]
    pub fn connect_telnet(
        config: TelnetConfig,
        credentials: Credentials,
        hops: Vec<Hop>,
        size: TerminalSize,
        snippets: Vec<String>,
    ) -> Arc<Self> {
        let secrets = Secrets::from(credentials);
        Self::start(move |events, commands, close| {
            until_closed(close, async move {
                telnet::run(config, secrets, hops, size, snippets, events, commands).await
            })
        })
    }

    /// With `hops`, the host must also be found from this device: mosh reaches it directly.
    #[uniffi::constructor]
    pub fn connect_mosh(
        ssh: SshConfig,
        mosh: MoshConfig,
        credentials: Credentials,
        hops: Vec<Hop>,
        size: TerminalSize,
        snippets: Vec<String>,
    ) -> Arc<Self> {
        let secrets = Secrets::from(credentials);
        Self::start(move |events, commands, close| {
            mosh::run(
                ssh, mosh, secrets, hops, size, snippets, events, commands, close,
            )
        })
    }

    /// Reattaches to a running `mosh-server` from a snapshot made by `suspend`.
    ///
    /// The caller must have durably deleted the stored snapshot first: using one
    /// twice would reuse encryption nonces. `host`: see `follow`.
    #[uniffi::constructor]
    pub fn restore_mosh(
        snapshot: Vec<u8>,
        mosh: MoshConfig,
        host: Option<String>,
        size: TerminalSize,
    ) -> Arc<Self> {
        Self::start(move |events, commands, close| {
            mosh::restore(snapshot, mosh, host, size, events, commands, close)
        })
    }

    /// Blocks until the next event. Returns `None` after `Closed` was delivered.
    /// Must be called from one thread at a time, and never from the main thread.
    pub fn next_event(&self) -> Option<SessionEvent> {
        lock(&self.events).blocking_recv()
    }

    pub fn write(&self, data: Vec<u8>) {
        let _ = self.commands.send(Command::Write(data));
    }

    pub fn resize(&self, size: TerminalSize) {
        let _ = self.commands.send(Command::Resize(size));
    }

    pub fn answer_host_key(&self, accept: bool) {
        self.answer(Answer::HostKey(accept));
    }

    /// `None` cancels the connection attempt.
    pub fn answer_prompt(&self, answers: Option<Vec<String>>) {
        self.answer(Answer::Prompt(answers));
    }

    /// Answers a login prompt with an unencrypted OpenSSH private key.
    pub fn answer_key(&self, private_key: Vec<u8>) {
        self.answer(Answer::Key(Zeroizing::new(private_key)));
    }

    /// Ends the session. A final `Closed` event follows.
    pub fn disconnect(&self) {
        self.close.send_replace(true);
        // Unblocks a task that is waiting for the user.
        lock(&self.pending).take();
    }

    /// Mosh only: stops all network activity and returns a snapshot for
    /// `restore_mosh`, or `None` if the session cannot be restored. The snapshot
    /// holds the session key: store it encrypted. Blocks briefly.
    pub fn suspend(&self) -> Option<Vec<u8>> {
        let (sender, receiver) = oneshot::channel();
        self.commands.send(Command::Suspend(sender)).ok()?;
        runtime().block_on(async {
            tokio::time::timeout(SUSPEND_TIMEOUT, receiver)
                .await
                .ok()?
                .ok()?
        })
    }

    /// Mosh only: continues after `suspend`. Delete any stored snapshot first.
    pub fn resume(&self) {
        let _ = self.commands.send(Command::Resume);
    }

    /// Tells the session that the device moved to another network.
    pub fn network_changed(&self) {
        let _ = self.commands.send(Command::NetworkChanged);
    }

    /// Mosh only: the server is known as `host` on the current network. Continues there
    /// if it answers, and otherwise where it was.
    pub fn follow(&self, host: String) {
        let _ = self.commands.send(Command::Follow(host));
    }
}
