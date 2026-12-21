//! Reaching a host through SSH jump hosts, or through a SOCKS5 or HTTP proxy.

use std::net::IpAddr;

use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::time::timeout;
use zeroize::Zeroizing;

use crate::session::{CloseReason, ConnectStep, Credentials, Ended, Events, Secrets, ended};
use crate::ssh::{self, CONNECT_TIMEOUT, SshConfig, connect_tcp};

/// What a proxy may answer before the tunnel starts.
const MAX_PROXY_REPLY: usize = 16 * 1024;

/// One step on the way to a host, in order from the phone.
#[derive(uniffi::Enum)]
pub enum Hop {
    /// An SSH server that opens a tunnel to the next hop, as with OpenSSH's `ProxyJump`.
    Ssh {
        config: SshConfig,
        credentials: Credentials,
    },
    /// Only as the first hop. The proxy looks up the name of the next hop.
    Socks5 {
        host: String,
        port: u16,
        username: Option<String>,
        password: Option<Vec<u8>>,
    },
    /// A proxy that allows `CONNECT`. Only as the first hop.
    Http {
        host: String,
        port: u16,
        username: Option<String>,
        password: Option<Vec<u8>>,
    },
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum ProxyKind {
    Socks5,
    Http,
}

struct Proxy {
    kind: ProxyKind,
    host: String,
    port: u16,
    username: Option<String>,
    password: Option<Zeroizing<Vec<u8>>>,
}

enum Way {
    Ssh(SshConfig, Secrets),
    Proxy(Proxy),
}

impl From<Hop> for Way {
    fn from(hop: Hop) -> Self {
        let proxy = |kind, host, port, username, password: Option<Vec<u8>>| {
            Way::Proxy(Proxy {
                kind,
                host,
                port,
                username,
                password: password.map(Zeroizing::new),
            })
        };
        match hop {
            Hop::Ssh {
                config,
                credentials,
            } => Way::Ssh(config, Secrets::from(credentials)),
            Hop::Socks5 {
                host,
                port,
                username,
                password,
            } => proxy(ProxyKind::Socks5, host, port, username, password),
            Hop::Http {
                host,
                port,
                username,
                password,
            } => proxy(ProxyKind::Http, host, port, username, password),
        }
    }
}

/// A byte stream to a host: a TCP connection, or a tunnel through the hops before it.
pub(crate) trait Stream: AsyncRead + AsyncWrite + Unpin + Send + 'static {}

impl<T: AsyncRead + AsyncWrite + Unpin + Send + 'static> Stream for T {}

pub(crate) type BoxStream = Box<dyn Stream>;

/// The hops of a route that is in use. They stay open until [`Chain::close`].
#[derive(Default)]
pub(crate) struct Chain {
    proxy: Option<Proxy>,
    jumps: Vec<ssh::Connection>,
}

/// A stream to a host, and the address it reached if it connected directly.
pub(crate) struct Reached {
    pub(crate) stream: BoxStream,
    pub(crate) peer: Option<IpAddr>,
    pub(crate) chain: Chain,
}

impl Chain {
    /// The host that the next connection goes through, if any.
    fn via(&self) -> Option<&str> {
        match (self.jumps.last(), &self.proxy) {
            (Some(jump), _) => Some(jump.host()),
            (None, Some(proxy)) => Some(&proxy.host),
            (None, None) => None,
        }
    }

    /// A connection to `host` along this route. `events` reports the proxy's progress.
    pub(crate) async fn tunnel(
        &self,
        host: &str,
        port: u16,
        events: Option<&Events>,
    ) -> Result<(BoxStream, Option<IpAddr>), Ended> {
        if let Some(jump) = self.jumps.last() {
            return Ok((jump.tunnel(host, port).await?, None));
        }
        if let Some(proxy) = &self.proxy {
            return Ok((proxy.connect(host, port, events).await?, None));
        }
        let stream = connect_tcp(host, port).await?;
        let peer = stream
            .peer_addr()
            .map_err(|error| ended(CloseReason::Network, error.to_string()))?
            .ip()
            .to_canonical();
        Ok((Box::new(stream), Some(peer)))
    }

    /// Closes the jump hosts, the one nearest to the host first.
    pub(crate) async fn close(&self) {
        for jump in self.jumps.iter().rev() {
            jump.disconnect_alone().await;
        }
    }
}

/// Connects to `host` through `hops`. Each hop reports and asks through `events` with its own
/// index, from 0; the host itself has the index after the last hop.
pub(crate) async fn reach(
    hops: Vec<Hop>,
    host: &str,
    port: u16,
    events: &Events,
) -> Result<Reached, Ended> {
    let count = hops.len();
    let mut chain = Chain::default();
    for (index, hop) in hops.into_iter().enumerate() {
        let hop_events = events.at_hop(index);
        match Way::from(hop) {
            Way::Proxy(proxy) => {
                if index > 0 {
                    chain.close().await;
                    return Err(ended(
                        CloseReason::Protocol,
                        "a proxy can only be the first hop",
                    ));
                }
                chain.proxy = Some(proxy);
            }
            Way::Ssh(config, secrets) => {
                let (stream, peer) =
                    match open(&chain, &config.host, config.port, events, index).await {
                        Ok(opened) => opened,
                        Err(reason) => {
                            chain.close().await;
                            return Err(reason);
                        }
                    };
                let connection =
                    match ssh::handshake(stream, peer, &config, secrets, None, &hop_events).await {
                        Ok(connection) => connection,
                        Err(reason) => {
                            chain.close().await;
                            return Err(reason);
                        }
                    };
                chain.jumps.push(connection);
            }
        }
    }
    match open(&chain, host, port, events, count).await {
        Ok((stream, peer)) => Ok(Reached {
            stream,
            peer,
            chain,
        }),
        Err(reason) => {
            chain.close().await;
            Err(reason)
        }
    }
}

/// Opens the stream to hop `index`, reporting it as that hop's first step.
async fn open(
    chain: &Chain,
    host: &str,
    port: u16,
    events: &Events,
    index: usize,
) -> Result<(BoxStream, Option<IpAddr>), Ended> {
    let hop_events = events.at_hop(index);
    let via = chain.via().map(str::to_owned);
    let message = match &via {
        Some(via) => format!("Connecting to {host} through {via}…"),
        None => format!("Connecting to {host}…"),
    };
    hop_events.status(ConnectStep::Connect, message).await;
    // A proxy is the first hop, but only connects together with the second.
    let (stream, peer) = chain.tunnel(host, port, Some(&events.at_hop(0))).await?;
    let message = match (peer, &via) {
        (Some(peer), _) => format!("Connected to {peer}, port {port}"),
        (None, Some(via)) => format!("Connected through {via}"),
        (None, None) => "Connected".to_owned(),
    };
    hop_events.status(ConnectStep::Connect, message).await;
    Ok((stream, peer))
}

impl Proxy {
    async fn connect(
        &self,
        host: &str,
        port: u16,
        events: Option<&Events>,
    ) -> Result<BoxStream, Ended> {
        if let Some(events) = events {
            let message = format!("Connecting to the proxy {}…", self.host);
            events.status(ConnectStep::Connect, message).await;
        }
        let mut stream = connect_tcp(&self.host, self.port).await?;
        if let Some(events) = events {
            let message = format!("Asking the proxy for {host}, port {port}…");
            events.status(ConnectStep::Connect, message).await;
        }
        let failed = |error: std::io::Error| {
            ended(
                CloseReason::Network,
                format!("the proxy {}: {error}", self.host),
            )
        };
        let handshake = async {
            match self.kind {
                ProxyKind::Socks5 => self.socks5(&mut stream, host, port).await,
                ProxyKind::Http => self.http(&mut stream, host, port).await,
            }
        };
        match timeout(CONNECT_TIMEOUT, handshake).await {
            Ok(Ok(())) => {}
            Ok(Err(Refusal::Io(error))) => return Err(failed(error)),
            Ok(Err(Refusal::Said(why))) => {
                return Err(ended(
                    CloseReason::Network,
                    format!("the proxy {} {why}", self.host),
                ));
            }
            Err(_) => {
                return Err(ended(
                    CloseReason::Network,
                    format!("the proxy {} did not answer in time", self.host),
                ));
            }
        }
        if let Some(events) = events {
            events
                .status(ConnectStep::Connect, "The proxy is connected")
                .await;
        }
        Ok(Box::new(stream))
    }

    /// RFC 1928, with a login as in RFC 1929.
    async fn socks5(
        &self,
        stream: &mut (impl AsyncRead + AsyncWrite + Unpin),
        host: &str,
        port: u16,
    ) -> Result<(), Refusal> {
        let login = match (&self.username, &self.password) {
            (None, None) => None,
            (username, password) => Some((
                username.as_deref().unwrap_or_default().as_bytes(),
                password.as_deref().map(Vec::as_slice).unwrap_or_default(),
            )),
        };
        let methods: &[u8] = if login.is_some() { &[0, 2] } else { &[0] };
        let mut greeting = vec![5, methods.len() as u8];
        greeting.extend_from_slice(methods);
        stream.write_all(&greeting).await?;
        let mut reply = [0; 2];
        stream.read_exact(&mut reply).await?;
        match (reply, login) {
            ([5, 0], _) => {}
            ([5, 2], Some((username, password))) => {
                let (Ok(user_length), Ok(password_length)) =
                    (u8::try_from(username.len()), u8::try_from(password.len()))
                else {
                    return Err(Refusal::said(
                        "cannot take a username or password this long",
                    ));
                };
                let mut request = Zeroizing::new(vec![1, user_length]);
                request.extend_from_slice(username);
                request.push(password_length);
                request.extend_from_slice(password);
                stream.write_all(&request).await?;
                stream.read_exact(&mut reply).await?;
                if reply[1] != 0 {
                    return Err(Refusal::said("did not accept the login"));
                }
            }
            ([5, 2], None) => return Err(Refusal::said("wants a login")),
            ([5, _], _) => return Err(Refusal::said("accepts no login that Shellock offers")),
            _ => return Err(Refusal::said("is not a SOCKS5 proxy")),
        }

        let mut request = vec![5, 1, 0];
        match host.trim_start_matches('[').trim_end_matches(']').parse() {
            Ok(IpAddr::V4(address)) => {
                request.push(1);
                request.extend_from_slice(&address.octets());
            }
            Ok(IpAddr::V6(address)) => {
                request.push(4);
                request.extend_from_slice(&address.octets());
            }
            Err(_) => {
                let Ok(length) = u8::try_from(host.len()) else {
                    return Err(Refusal::said("cannot take a host name this long"));
                };
                request.push(3);
                request.push(length);
                request.extend_from_slice(host.as_bytes());
            }
        }
        request.extend_from_slice(&port.to_be_bytes());
        stream.write_all(&request).await?;
        let mut head = [0; 4];
        stream.read_exact(&mut head).await?;
        if head[0] != 5 {
            return Err(Refusal::said("is not a SOCKS5 proxy"));
        }
        if head[1] != 0 {
            let why = match head[1] {
                2 => "does not allow this connection",
                3 => "cannot reach that network",
                4 => "cannot reach that host",
                5 => "was refused by that host",
                6 => "timed out",
                _ => "could not connect",
            };
            return Err(Refusal::Said(format!("{why} ({host}, port {port})")));
        }
        // The address the proxy connected from, which is of no use here.
        let length = match head[3] {
            1 => 4,
            4 => 16,
            3 => usize::from(stream.read_u8().await?),
            _ => {
                return Err(Refusal::said(
                    "gave an answer that Shellock does not understand",
                ));
            }
        };
        let mut rest = vec![0; length + 2];
        stream.read_exact(&mut rest).await?;
        Ok(())
    }

    async fn http(
        &self,
        stream: &mut (impl AsyncRead + AsyncWrite + Unpin),
        host: &str,
        port: u16,
    ) -> Result<(), Refusal> {
        let target = if host.contains(':') && !host.starts_with('[') {
            format!("[{host}]:{port}")
        } else {
            format!("{host}:{port}")
        };
        let mut request =
            Zeroizing::new(format!("CONNECT {target} HTTP/1.1\r\nHost: {target}\r\n"));
        if self.username.is_some() || self.password.is_some() {
            let mut login = Zeroizing::new(self.username.clone().unwrap_or_default().into_bytes());
            login.push(b':');
            login.extend_from_slice(
                self.password
                    .as_deref()
                    .map(Vec::as_slice)
                    .unwrap_or_default(),
            );
            request.push_str("Proxy-Authorization: Basic ");
            request.push_str(&base64(&login));
            request.push_str("\r\n");
        }
        request.push_str("\r\n");
        stream.write_all(request.as_bytes()).await?;

        // Byte by byte, so that nothing after the header is taken from the tunnel.
        let mut reply = Vec::new();
        while !reply.ends_with(b"\r\n\r\n") {
            if reply.len() >= MAX_PROXY_REPLY {
                return Err(Refusal::said("gave an answer that is too long"));
            }
            reply.push(stream.read_u8().await?);
        }
        let reply = String::from_utf8_lossy(&reply);
        let status_line = reply.lines().next().unwrap_or_default();
        let mut parts = status_line.splitn(3, ' ');
        let (Some(version), Some(code)) = (parts.next(), parts.next()) else {
            return Err(Refusal::said("is not an HTTP proxy"));
        };
        if !version.starts_with("HTTP/") {
            return Err(Refusal::said("is not an HTTP proxy"));
        }
        match code {
            code if code.starts_with('2') => Ok(()),
            "407" if self.username.is_some() => Err(Refusal::said("did not accept the login")),
            "407" => Err(Refusal::said("wants a login")),
            _ => {
                let reason: String = parts
                    .next()
                    .unwrap_or_default()
                    .chars()
                    .filter(|c| !c.is_control())
                    .take(100)
                    .collect();
                Err(Refusal::Said(format!(
                    "refused the connection to {host}, port {port}: {code} {reason}"
                )))
            }
        }
    }
}

enum Refusal {
    Io(std::io::Error),
    /// Completes "the proxy … ".
    Said(String),
}

impl Refusal {
    fn said(why: &str) -> Self {
        Self::Said(why.to_owned())
    }
}

impl From<std::io::Error> for Refusal {
    fn from(error: std::io::Error) -> Self {
        Self::Io(error)
    }
}

/// Standard base64 with padding, for an HTTP Basic login.
fn base64(data: &[u8]) -> Zeroizing<String> {
    const ALPHABET: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut text = Zeroizing::new(String::with_capacity(data.len().div_ceil(3) * 4));
    for chunk in data.chunks(3) {
        let bytes = [
            chunk[0],
            *chunk.get(1).unwrap_or(&0),
            *chunk.get(2).unwrap_or(&0),
        ];
        let bits = u32::from(bytes[0]) << 16 | u32::from(bytes[1]) << 8 | u32::from(bytes[2]);
        for position in 0..4 {
            if position <= chunk.len() {
                text.push(char::from(
                    ALPHABET[(bits >> (18 - 6 * position) & 63) as usize],
                ));
            } else {
                text.push('=');
            }
        }
    }
    text
}

#[cfg(test)]
mod tests {
    use super::base64;

    #[test]
    fn encodes_base64_as_rfc_4648() {
        for (data, expected) in [
            ("", ""),
            ("f", "Zg=="),
            ("fo", "Zm8="),
            ("foo", "Zm9v"),
            ("foob", "Zm9vYg=="),
            ("fooba", "Zm9vYmE="),
            ("foobar", "Zm9vYmFy"),
            ("user:pass", "dXNlcjpwYXNz"),
        ] {
            assert_eq!(base64(data.as_bytes()).as_str(), expected, "{data}");
        }
    }
}
