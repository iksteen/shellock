//! Telnet sessions (RFC 854) with the options a Unix login needs.

use std::sync::atomic::{AtomicUsize, Ordering};
use std::time::Duration;

use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::sync::mpsc;
use tokio::time::Instant;
use zeroize::Zeroizing;

use crate::hops::{self, BoxStream, Hop};
use crate::session::{
    CloseReason, Command, Ended, Events, Secrets, SessionEvent, TerminalSize, ended,
};
use crate::startup::Startup;

const IAC: u8 = 255;
const DONT: u8 = 254;
const DO: u8 = 253;
const WONT: u8 = 252;
const WILL: u8 = 251;
const SB: u8 = 250;
const SE: u8 = 240;

const BINARY: u8 = 0;
const ECHO: u8 = 1;
const SUPPRESS_GO_AHEAD: u8 = 3;
const TERMINAL_TYPE: u8 = 24;
const WINDOW_SIZE: u8 = 31;

/// What we do ourselves, when the server asks.
const LOCAL_OPTIONS: [u8; 4] = [BINARY, SUPPRESS_GO_AHEAD, TERMINAL_TYPE, WINDOW_SIZE];
/// What we let the server do.
const REMOTE_OPTIONS: [u8; 3] = [BINARY, ECHO, SUPPRESS_GO_AHEAD];

const TERM: &[u8] = b"xterm-256color";
const MAX_SUBNEGOTIATION: usize = 256;
/// Bytes waiting to be sent before the connection counts as stuck.
const MAX_QUEUED: usize = 4 << 20;
const AUTO_LOGIN_WINDOW: Duration = Duration::from_secs(60);
/// How long after the last sign of a login the snippets wait for a shell prompt.
const SHELL_WINDOW: Duration = Duration::from_secs(60);
const LOGIN_PROMPTS: [&str; 4] = ["login:", "username:", "user name:", "password:"];
/// What a shell prompt ends with, from `sh` and routers to the popular themes.
const SHELL_PROMPTS: [char; 8] = ['$', '#', '>', '%', '❯', '➜', '»', 'λ'];

#[derive(Clone, Debug, uniffi::Record)]
pub struct TelnetConfig {
    pub host: String,
    pub port: u16,
    /// Answer the login and password prompts. The password is sent unencrypted.
    pub auto_login: bool,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum State {
    Data,
    CarriageReturn,
    Command,
    Option(u8),
    Subnegotiation,
    SubnegotiationCommand,
}

/// Separates terminal data from telnet commands and answers the latter.
struct Protocol {
    state: State,
    subnegotiation: Vec<u8>,
    local: [bool; 256],
    remote: [bool; 256],
    size: TerminalSize,
    replies: Vec<u8>,
}

impl Protocol {
    fn new(size: TerminalSize) -> Self {
        Self {
            state: State::Data,
            subnegotiation: Vec::new(),
            local: [false; 256],
            remote: [false; 256],
            size,
            replies: Vec::new(),
        }
    }

    fn receive(&mut self, input: &[u8]) -> Vec<u8> {
        let mut output = Vec::with_capacity(input.len());
        for &byte in input {
            self.state = match self.state {
                State::Data | State::CarriageReturn if byte == IAC => State::Command,
                // A lone carriage return is sent as CR NUL.
                State::CarriageReturn if byte == 0 => State::Data,
                State::Data | State::CarriageReturn => {
                    output.push(byte);
                    if byte == b'\r' && !self.remote[usize::from(BINARY)] {
                        State::CarriageReturn
                    } else {
                        State::Data
                    }
                }
                State::Command => match byte {
                    IAC => {
                        output.push(IAC);
                        State::Data
                    }
                    WILL | WONT | DO | DONT => State::Option(byte),
                    SB => {
                        self.subnegotiation.clear();
                        State::Subnegotiation
                    }
                    _ => State::Data,
                },
                State::Option(verb) => {
                    self.negotiate(verb, byte);
                    State::Data
                }
                State::Subnegotiation if byte == IAC => State::SubnegotiationCommand,
                State::Subnegotiation => {
                    if self.subnegotiation.len() < MAX_SUBNEGOTIATION {
                        self.subnegotiation.push(byte);
                    }
                    State::Subnegotiation
                }
                State::SubnegotiationCommand if byte == SE => {
                    // "Send your terminal type".
                    if self.subnegotiation == [TERMINAL_TYPE, 1] {
                        self.subnegotiate(TERMINAL_TYPE, &[&[0], TERM].concat());
                    }
                    State::Data
                }
                State::SubnegotiationCommand => {
                    if byte == IAC && self.subnegotiation.len() < MAX_SUBNEGOTIATION {
                        self.subnegotiation.push(IAC);
                    }
                    State::Subnegotiation
                }
            };
        }
        output
    }

    /// Only answers changes, so that two peers cannot keep each other busy.
    fn negotiate(&mut self, verb: u8, option: u8) {
        let index = usize::from(option);
        let (enabled, supported, accept, refuse) = match verb {
            DO | DONT => (
                &mut self.local[index],
                LOCAL_OPTIONS.contains(&option),
                WILL,
                WONT,
            ),
            _ => (
                &mut self.remote[index],
                REMOTE_OPTIONS.contains(&option),
                DO,
                DONT,
            ),
        };
        let wanted = matches!(verb, DO | WILL);
        if wanted && !supported {
            self.replies.extend([IAC, refuse, option]);
        } else if wanted != *enabled {
            *enabled = wanted;
            self.replies
                .extend([IAC, if wanted { accept } else { refuse }, option]);
            if verb == DO && option == WINDOW_SIZE {
                self.send_size();
            }
        }
    }

    fn subnegotiate(&mut self, option: u8, data: &[u8]) {
        self.replies.extend([IAC, SB, option]);
        for &byte in data {
            self.replies.push(byte);
            if byte == IAC {
                self.replies.push(IAC);
            }
        }
        self.replies.extend([IAC, SE]);
    }

    fn send_size(&mut self) {
        let clamp = |value: u32| u16::try_from(value).unwrap_or(u16::MAX).to_be_bytes();
        let data = [clamp(self.size.columns), clamp(self.size.rows)].concat();
        self.subnegotiate(WINDOW_SIZE, &data);
    }

    fn resize(&mut self, size: TerminalSize) {
        self.size = size;
        if self.local[usize::from(WINDOW_SIZE)] {
            self.send_size();
        }
    }

    fn server_echoes(&self) -> bool {
        self.remote[usize::from(ECHO)]
    }

    fn encode(&self, data: &[u8]) -> Vec<u8> {
        let mut encoded = Vec::with_capacity(data.len() + 8);
        for &byte in data {
            encoded.push(byte);
            match byte {
                IAC => encoded.push(IAC),
                b'\r' if !self.local[usize::from(BINARY)] => {
                    // Plain line-based services expect a complete line ending.
                    let character_mode = self.remote[usize::from(SUPPRESS_GO_AHEAD)];
                    encoded.push(if character_mode { 0 } else { b'\n' });
                }
                _ => {}
            }
        }
        encoded
    }
}

/// How typed text looks when the server leaves echoing to us.
fn local_echo(data: &[u8]) -> Vec<u8> {
    let mut echo = Vec::with_capacity(data.len());
    for &byte in data {
        match byte {
            b'\r' => echo.extend(b"\r\n"),
            0x7f | 0x08 => echo.extend(b"\x08 \x08"),
            0x20.. => echo.push(byte),
            _ => {}
        }
    }
    echo
}

/// The unfinished last line of the output, which is where prompts are.
#[derive(Default)]
struct LastLine(Vec<u8>);

impl LastLine {
    fn push(&mut self, output: &[u8]) {
        let start = output
            .iter()
            .rposition(|byte| matches!(byte, b'\r' | b'\n'))
            .map(|index| index + 1);
        if let Some(start) = start {
            self.0.clear();
            self.0.extend_from_slice(&output[start..]);
        } else {
            self.0.extend_from_slice(output);
        }
        let excess = self.0.len().saturating_sub(1024);
        self.0.drain(..excess);
    }

    /// Without the invisible sequences that shells put around and behind their prompts.
    fn text(&self) -> String {
        visible(&String::from_utf8_lossy(&self.0))
            .trim()
            .to_lowercase()
    }

    fn asks_for_name(&self) -> bool {
        let text = self.text();
        ["login:", "username:", "user name:"]
            .iter()
            .any(|prompt| text.ends_with(prompt))
    }

    fn asks_for_password(&self) -> bool {
        self.text().ends_with("password:")
    }

    fn is_login(&self) -> bool {
        let text = self.text();
        LOGIN_PROMPTS.iter().any(|prompt| text.contains(prompt))
    }

    /// Whether this can be a shell prompt, as opposed to a login in progress.
    fn may_be_shell_prompt(&self) -> bool {
        !self.text().is_empty() && !self.is_login()
    }

    /// Whether this looks like a shell prompt, and not like the first part of something else:
    /// of a banner, or of a login prompt that is still arriving.
    fn is_shell_prompt(&self) -> bool {
        let text = self.text();
        let mut end = text.chars().rev();
        let last = end.next();
        last.is_some_and(|last| SHELL_PROMPTS.contains(&last))
            // A line of these is a decoration.
            && end.next() != last
            && !self.is_login()
    }
}

/// The text without escape sequences, including one that is not complete yet.
fn visible(text: &str) -> String {
    let mut visible = String::with_capacity(text.len());
    let mut characters = text.chars();
    while let Some(character) = characters.next() {
        if character != '\x1b' {
            if !character.is_control() {
                visible.push(character);
            }
            continue;
        }
        match characters.next() {
            Some('[') => {
                characters.find(|end| matches!(end, '@'..='~'));
            }
            // A title, which ends with a bell or with ESC \.
            Some(']') => {
                if characters.find(|end| matches!(end, '\x07' | '\x1b')) == Some('\x1b') {
                    characters.next();
                }
            }
            // The choice of a character set takes one more.
            Some('(' | ')') => {
                characters.next();
            }
            _ => {}
        }
    }
    visible
}

/// Decides when the snippets can be typed. Telnet does not tell when the login is over, so
/// only a shell prompt shows that. Typing into a login would be worse than not typing at all.
struct ShellWatch {
    reached: bool,
    until: Instant,
}

impl ShellWatch {
    fn new() -> Self {
        Self {
            reached: false,
            until: Instant::now() + SHELL_WINDOW,
        }
    }

    /// Call when something arrives or is typed.
    fn note_line(&mut self, line: &LastLine) {
        if line.is_login() {
            self.until = Instant::now() + SHELL_WINDOW;
        }
    }

    /// Whether the next snippet belongs at this line. After the first one that can also be the
    /// prompt of a program that it started.
    fn is_ready(&self, line: &LastLine) -> bool {
        if self.reached {
            line.may_be_shell_prompt()
        } else {
            line.is_shell_prompt() && Instant::now() <= self.until
        }
    }
}

struct AutoLogin {
    username: Option<Zeroizing<String>>,
    password: Option<Zeroizing<Vec<u8>>>,
    until: Instant,
}

impl AutoLogin {
    /// What to type at the current prompt, if anything. Each secret is used once,
    /// so that a failed login is left to the user.
    fn answer(&mut self, line: &LastLine) -> Option<Zeroizing<Vec<u8>>> {
        if Instant::now() > self.until {
            return None;
        }
        let mut answer = if line.asks_for_name() {
            Zeroizing::new(self.username.take()?.as_bytes().to_vec())
        } else if line.asks_for_password() {
            self.password.take()?
        } else {
            return None;
        };
        answer.push(b'\r');
        Some(answer)
    }

    /// For when a shell is reached: a later password prompt belongs to something else,
    /// such as an `ssh` to another host.
    fn disarm(&mut self) {
        self.username = None;
        self.password = None;
    }
}

pub(crate) async fn run(
    config: TelnetConfig,
    secrets: Secrets,
    hops: Vec<Hop>,
    size: TerminalSize,
    snippets: Vec<String>,
    events: Events,
    commands: mpsc::UnboundedReceiver<Command>,
) -> Ended {
    let reached = match hops::reach(hops, &config.host, config.port, &events).await {
        Ok(reached) => reached,
        Err(reason) => return reason,
    };
    let result = talk(
        config,
        secrets,
        reached.stream,
        size,
        snippets,
        events,
        commands,
    )
    .await;
    reached.chain.close().await;
    result
}

async fn talk(
    config: TelnetConfig,
    secrets: Secrets,
    stream: BoxStream,
    size: TerminalSize,
    snippets: Vec<String>,
    events: Events,
    mut commands: mpsc::UnboundedReceiver<Command>,
) -> Ended {
    events.send(SessionEvent::Connected).await;

    let usable = |enabled: bool| config.auto_login && enabled;
    let mut login = AutoLogin {
        username: secrets
            .username
            .map(Zeroizing::new)
            .filter(|name| usable(!name.is_empty())),
        password: secrets
            .password
            .filter(|password| usable(!password.is_empty())),
        until: Instant::now() + AUTO_LOGIN_WINDOW,
    };
    let (mut reader, mut writer) = tokio::io::split(stream);
    // Writing must not hold up reading, or both sides can block on full buffers.
    let (outgoing, mut pending) = mpsc::unbounded_channel::<Vec<u8>>();
    let queued = AtomicUsize::new(0);
    let write = async {
        while let Some(data) = pending.recv().await {
            if writer.write_all(&data).await.is_err() {
                break;
            }
            queued.fetch_sub(data.len(), Ordering::Relaxed);
        }
        // The reader reports why the connection ended.
        std::future::pending::<Ended>().await
    };
    let talk = async {
        let mut protocol = Protocol::new(size);
        let mut startup = Startup::new(snippets);
        let mut line = LastLine::default();
        let mut shell = ShellWatch::new();
        let mut buffer = vec![0; 16 * 1024];
        loop {
            tokio::select! {
                received = reader.read(&mut buffer) => match received {
                    Ok(0) => return ended(CloseReason::RemoteExit, ""),
                    Err(error) => return ended(CloseReason::Network, error.to_string()),
                    Ok(length) => {
                        let output = protocol.receive(&buffer[..length]);
                        if !output.is_empty() {
                            let was_ready = shell.is_ready(&line);
                            line.push(&output);
                            shell.note_line(&line);
                            if !was_ready {
                                // Only a quiet prompt counts, however long it took to appear.
                                startup.restart();
                            }
                            startup.note_output();
                            events.output(output).await;
                        }
                        if let Some(answer) = login.answer(&line) {
                            protocol.replies.extend(protocol.encode(&answer));
                        }
                    }
                },
                Some(command) = commands.recv() => match command {
                    Command::Write(data) => {
                        if !protocol.server_echoes() {
                            events.output(local_echo(&data)).await;
                        }
                        shell.note_line(&line);
                        if data.contains(&b'\r') && line.may_be_shell_prompt() {
                            login.disarm();
                        }
                        protocol.replies.extend(protocol.encode(&data));
                    }
                    Command::Resize(size) => protocol.resize(size),
                    Command::Suspend(reply) => {
                        let _ = reply.send(None);
                    }
                    Command::NetworkChanged
                    | Command::Follow(_)
                    | Command::Resume
                    | Command::OpenFiles(_) => {}
                },
                snippet = startup.next(), if shell.is_ready(&line) => {
                    shell.reached = true;
                    login.disarm();
                    protocol.replies.extend(protocol.encode(&snippet));
                }
            }
            if !protocol.replies.is_empty() {
                let data = std::mem::take(&mut protocol.replies);
                // A server can demand replies without ever reading them.
                if queued.fetch_add(data.len(), Ordering::Relaxed) > MAX_QUEUED {
                    return ended(CloseReason::Protocol, "the server does not accept any data");
                }
                let _ = outgoing.send(data);
            }
        }
    };
    tokio::select! {
        result = talk => result,
        never = write => never,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const SIZE: TerminalSize = TerminalSize {
        columns: 80,
        rows: 24,
    };

    #[test]
    fn negotiates_supported_options_once_and_refuses_others() {
        let mut protocol = Protocol::new(SIZE);
        let output = protocol.receive(&[
            b'a',
            IAC,
            DO,
            WINDOW_SIZE,
            IAC,
            WILL,
            ECHO,
            IAC,
            DO,
            39,
            IAC,
            WILL,
            ECHO,
            b'b',
        ]);
        assert_eq!(output, b"ab");
        let mut expected = vec![IAC, WILL, WINDOW_SIZE];
        expected.extend([IAC, SB, WINDOW_SIZE, 0, 80, 0, 24, IAC, SE]);
        expected.extend([IAC, DO, ECHO, IAC, WONT, 39]);
        assert_eq!(protocol.replies, expected);
        assert!(protocol.server_echoes());
    }

    #[test]
    fn survives_any_split_of_the_stream() {
        let input = [
            &[b'x', IAC, IAC, b'\r', 0, b'y', IAC, DO, TERMINAL_TYPE][..],
            &[IAC, SB, TERMINAL_TYPE, 1, IAC, SE, b'\r', b'\n', b'z'],
        ]
        .concat();
        let mut whole = Protocol::new(SIZE);
        let expected = whole.receive(&input);
        assert_eq!(expected, [b'x', IAC, b'\r', b'y', b'\r', b'\n', b'z']);
        assert!(whole.replies.ends_with(&[b'l', b'o', b'r', IAC, SE]));
        for split in 0..input.len() {
            let mut parts = Protocol::new(SIZE);
            let mut output = parts.receive(&input[..split]);
            output.extend(parts.receive(&input[split..]));
            assert_eq!(output, expected, "split at {split}");
            assert_eq!(parts.replies, whole.replies, "split at {split}");
        }
    }

    #[test]
    fn escapes_window_sizes_and_input() {
        let mut protocol = Protocol::new(SIZE);
        protocol.receive(&[IAC, DO, WINDOW_SIZE]);
        protocol.replies.clear();
        protocol.resize(TerminalSize {
            columns: 255,
            rows: 50,
        });
        assert_eq!(
            protocol.replies,
            [IAC, SB, WINDOW_SIZE, 0, IAC, IAC, 0, 50, IAC, SE]
        );
        assert_eq!(
            protocol.encode(&[b'a', IAC, b'\r']),
            [b'a', IAC, IAC, b'\r', b'\n']
        );
        protocol.receive(&[IAC, WILL, SUPPRESS_GO_AHEAD]);
        assert_eq!(protocol.encode(b"\r"), [b'\r', 0]);
    }

    #[tokio::test]
    async fn answers_each_login_prompt_once() {
        let mut login = AutoLogin {
            username: Some(Zeroizing::new("me".to_owned())),
            password: Some(Zeroizing::new(b"secret".to_vec())),
            until: Instant::now() + AUTO_LOGIN_WINDOW,
        };
        let mut line = LastLine::default();
        line.push(b"Debian 13\r\nhost lo");
        assert!(login.answer(&line).is_none());
        line.push(b"gin: ");
        assert!(!line.may_be_shell_prompt());
        assert_eq!(login.answer(&line).unwrap().as_slice(), b"me\r");
        line.push(b"me\r\nPassword: ");
        assert_eq!(login.answer(&line).unwrap().as_slice(), b"secret\r");
        line.push(b"\r\nLogin incorrect\r\nhost login: ");
        assert!(login.answer(&line).is_none());
        line.push(b"\r\nLast login: today\r\nme@host$ ");
        assert!(line.is_shell_prompt());
    }

    #[test]
    fn recognizes_shell_prompts_and_nothing_else() {
        let line = |text: &str| {
            let mut line = LastLine::default();
            line.push(text.as_bytes());
            line
        };
        for prompt in [
            "$ ",
            "me@host:~$ ",
            "Router>",
            "host# ",
            "\x1b[01;32mme@host\x1b[00m:\x1b[01;34m~\x1b[00m$\x1b[m ",
            "\x1b[?2004h\x1b]0;me@host: ~\x07[me@host ~]$ ",
            "\x1b]0;me@host\x1b\\% \x1b[K",
            "~/src ❯ ",
        ] {
            assert!(line(prompt).is_shell_prompt(), "{prompt:?}");
        }
        for other in [
            "",
            "host log",
            "Debian GNU/Li",
            "Press RETURN to continue",
            "##########",
            "Last login: $",
            "\x1b]0;me@host$",
            "\x1b[0",
        ] {
            assert!(!line(other).is_shell_prompt(), "{other:?}");
        }
        assert!(line("Last login: today").is_login());
    }

    #[tokio::test(start_paused = true)]
    async fn gives_up_on_a_shell_prompt_long_after_the_login() {
        let mut line = LastLine::default();
        let mut shell = ShellWatch::new();
        tokio::time::advance(SHELL_WINDOW * 2).await;
        line.push(b"login: ");
        shell.note_line(&line);
        tokio::time::advance(SHELL_WINDOW / 2).await;
        line.push(b"me\r\n$ ");
        assert!(shell.is_ready(&line));
        // By now it would end up in whatever the user is doing.
        tokio::time::advance(SHELL_WINDOW).await;
        assert!(!shell.is_ready(&line));
    }
}
