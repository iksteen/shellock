//! Remote files over SFTP: browsing, changing, and transfers to and from file descriptors.
//!
//! Like the rest of the API, every call blocks: the app makes them from background threads.
//! Transfers report progress through [`Transfer::done`], which the app reads when it likes,
//! so that no native thread calls into the JVM.

use futures_util::StreamExt;
use futures_util::stream::FuturesUnordered;
use std::hash::{Hash, Hasher};
use std::io;
use std::os::fd::{FromRawFd, OwnedFd, RawFd};
use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::Duration;

use russh_sftp::client::SftpSession;
use russh_sftp::client::error::Error as SftpError;
use russh_sftp::protocol::{FileAttributes, FileType, OpenFlags, SftpString, StatusCode};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::sync::{mpsc, oneshot, watch};
use tokio::task::JoinSet;

use crate::hops::Hop;
use crate::session::{
    CloseReason, Command, Ended, Events, Secrets, Session, SessionEvent, close_requested, ended,
    runtime, unless_closed,
};
use crate::ssh::{self, SshConfig};

/// How long the app waits for a session to start SFTP.
const OPEN_TIMEOUT: Duration = Duration::from_secs(45);
/// Bytes read before they are written on.
const BUFFER: usize = 256 * 1024;
/// Uploads go here first, next to where they belong, so that a broken one leaves no half file.
const PART_SUFFIX: &str = ".shellock-part";

/// At most this many bytes of the name go into the part file's name.
const PART_STEM_MAX: usize = 40;

/// The hidden name an upload is written under, next to the file it becomes: short enough for any
/// name that file may have, and different for every upload, also two of the same file at once.
fn part_name(name: &str) -> String {
    static UPLOADS: AtomicU64 = AtomicU64::new(0);
    let mut end = name.len().min(PART_STEM_MAX);
    while !name.is_char_boundary(end) {
        end -= 1;
    }
    let mut hasher = std::collections::hash_map::DefaultHasher::new();
    name.hash(&mut hasher);
    std::process::id().hash(&mut hasher);
    UPLOADS.fetch_add(1, Ordering::Relaxed).hash(&mut hasher);
    std::time::SystemTime::now().hash(&mut hasher);
    format!(".{}.{:016x}{PART_SUFFIX}", &name[..end], hasher.finish())
}

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum FilesError {
    #[error("{detail}")]
    NotFound { detail: String },
    #[error("{detail}")]
    PermissionDenied { detail: String },
    #[error("{detail}")]
    Exists { detail: String },
    /// The connection ended, or the server stopped answering.
    #[error("{detail}")]
    ConnectionLost { detail: String },
    /// This session cannot do SFTP: not SSH, or the server does not offer it.
    #[error("{detail}")]
    Unavailable { detail: String },
    /// Reading or writing the file on this device failed.
    #[error("{detail}")]
    Local { detail: String },
    #[error("cancelled")]
    Cancelled,
    #[error("{detail}")]
    Other { detail: String },
}

impl FilesError {
    /// About `path`, from what the server said.
    fn remote(path: &str, error: SftpError) -> Self {
        match error {
            SftpError::Status(status) => {
                let said = if status.error_message.is_empty() {
                    status.status_code.to_string()
                } else {
                    status.error_message
                };
                let detail = format!("{path}: {said}");
                match status.status_code {
                    StatusCode::NoSuchFile => Self::NotFound { detail },
                    StatusCode::PermissionDenied => Self::PermissionDenied { detail },
                    StatusCode::NoConnection | StatusCode::ConnectionLost => {
                        Self::ConnectionLost { detail }
                    }
                    _ => Self::Other { detail },
                }
            }
            SftpError::Timeout => Self::ConnectionLost {
                detail: "the server stopped answering".to_owned(),
            },
            SftpError::IO(detail) => Self::ConnectionLost { detail },
            // Its channel to the server is gone.
            SftpError::UnexpectedBehavior(detail)
                if ["SendError", "RecvError", "sender dropped", "session closed"]
                    .iter()
                    .any(|sign| detail.starts_with(sign)) =>
            {
                Self::lost("the connection has ended")
            }
            other => Self::Other {
                detail: format!("{path}: {other}"),
            },
        }
    }

    fn remote_io(path: &str, error: &io::Error) -> Self {
        match error.kind() {
            io::ErrorKind::TimedOut => Self::ConnectionLost {
                detail: "the server stopped answering".to_owned(),
            },
            io::ErrorKind::NotFound => Self::NotFound {
                detail: format!("{path}: {error}"),
            },
            io::ErrorKind::PermissionDenied => Self::PermissionDenied {
                detail: format!("{path}: {error}"),
            },
            _ => Self::Other {
                detail: format!("{path}: {error}"),
            },
        }
    }

    fn local(error: &io::Error) -> Self {
        Self::Local {
            detail: format!("on this device: {error}"),
        }
    }

    fn lost(detail: impl Into<String>) -> Self {
        Self::ConnectionLost {
            detail: detail.into(),
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, uniffi::Enum)]
pub enum EntryKind {
    File,
    Folder,
    /// A device, socket or pipe, or a link that leads nowhere.
    Other,
}

#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct RemoteEntry {
    pub name: String,
    pub path: String,
    /// For a link: what it leads to.
    pub kind: EntryKind,
    pub is_link: bool,
    pub size: u64,
    /// Seconds since 1970.
    pub modified: Option<i64>,
    /// The permission bits, such as `0o644`.
    pub permissions: Option<u32>,
    /// False for a name that is not UTF-8: [name] and [path] only show it, and lead nowhere.
    #[uniffi(default = true)]
    pub exact_name: bool,
}

fn kind(attributes: &FileAttributes) -> EntryKind {
    match attributes.file_type() {
        FileType::Dir => EntryKind::Folder,
        FileType::File => EntryKind::File,
        _ => EntryKind::Other,
    }
}

fn entry(
    name: String,
    path: String,
    own: &FileAttributes,
    target: Option<&FileAttributes>,
) -> RemoteEntry {
    let is_link = own.file_type() == FileType::Symlink;
    let shown = if is_link { target } else { Some(own) };
    RemoteEntry {
        name,
        path,
        kind: shown.map_or(EntryKind::Other, kind),
        is_link,
        size: shown.map_or(0, FileAttributes::len),
        modified: shown.and_then(|it| it.mtime).map(i64::from),
        permissions: shown
            .and_then(|it| it.permissions)
            .map(|bits| bits & 0o7777),
        exact_name: true,
    }
}

/// Whether the server says there is no such file.
fn is_gone(error: &SftpError) -> bool {
    matches!(error, SftpError::Status(status) if status.status_code == StatusCode::NoSuchFile)
}

/// `folder/name`, without doubling the slash.
fn join(folder: &str, name: &str) -> String {
    if folder.ends_with('/') {
        format!("{folder}{name}")
    } else {
        format!("{folder}/{name}")
    }
}

/// The folder and the name of `path`.
fn split(path: &str) -> (&str, &str) {
    let trimmed = path.trim_end_matches('/');
    match trimmed.rfind('/') {
        Some(0) => ("/", &trimmed[1..]),
        Some(index) => (&trimmed[..index], &trimmed[index + 1..]),
        None => (".", trimmed),
    }
}

/// A transfer in progress, which the app can watch and stop.
#[derive(uniffi::Object)]
pub struct Transfer {
    done: AtomicU64,
    cancel: watch::Sender<bool>,
}

#[uniffi::export]
impl Transfer {
    #[uniffi::constructor]
    pub fn new() -> Arc<Self> {
        Arc::new(Self {
            done: AtomicU64::new(0),
            cancel: watch::Sender::new(false),
        })
    }

    /// Bytes transferred so far.
    pub fn done(&self) -> u64 {
        self.done.load(Ordering::Relaxed)
    }

    /// The transfer stops with `Cancelled` soon after.
    pub fn cancel(&self) {
        self.cancel.send_replace(true);
    }
}

impl Transfer {
    async fn cancelled(&self) {
        let mut receiver = self.cancel.subscribe();
        let _ = receiver.wait_for(|cancelled| *cancelled).await;
    }
}

enum CopyError {
    Read(io::Error),
    Write(io::Error),
}

async fn copy(
    mut from: impl AsyncRead + Unpin,
    mut to: impl AsyncWrite + Unpin,
    transfer: &Transfer,
) -> Result<u64, CopyError> {
    let mut buffer = vec![0; BUFFER];
    let mut total = 0;
    loop {
        let count = from.read(&mut buffer).await.map_err(CopyError::Read)?;
        if count == 0 {
            break;
        }
        to.write_all(&buffer[..count])
            .await
            .map_err(CopyError::Write)?;
        total += count as u64;
        transfer.done.store(total, Ordering::Relaxed);
    }
    // For SFTP, until the server confirmed every write.
    to.shutdown().await.map_err(CopyError::Write)?;
    Ok(total)
}

/// Takes ownership of `fd`, which the app detached for this purpose.
fn local_file(fd: i32) -> Result<tokio::fs::File, FilesError> {
    if fd < 0 {
        return Err(FilesError::Local {
            detail: "on this device: no file".to_owned(),
        });
    }
    // SAFETY: the caller hands over an open descriptor that nothing else will use or close.
    let owned = unsafe { OwnedFd::from_raw_fd(fd as RawFd) };
    Ok(tokio::fs::File::from_std(std::fs::File::from(owned)))
}

/// The files on the other side of one SFTP session.
#[derive(uniffi::Object)]
pub struct RemoteFiles {
    sftp: Arc<SftpSession>,
}

impl RemoteFiles {
    async fn lstat(&self, path: &str) -> Result<FileAttributes, FilesError> {
        self.sftp
            .symlink_metadata(path)
            .await
            .map_err(|error| FilesError::remote(path, error))
    }

    async fn describe(&self, path: &str) -> Result<RemoteEntry, FilesError> {
        let own = self.lstat(path).await?;
        let target = if own.file_type() == FileType::Symlink {
            self.sftp.metadata(path).await.ok()
        } else {
            None
        };
        let name = split(path).1.to_owned();
        Ok(entry(name, path.to_owned(), &own, target.as_ref()))
    }

    async fn list_async(&self, path: &str) -> Result<Vec<RemoteEntry>, FilesError> {
        let listed = self
            .sftp
            .read_dir(path)
            .await
            .map_err(|error| FilesError::remote(path, error))?;
        let mut entries = Vec::new();
        let mut links = JoinSet::new();
        for item in listed {
            let raw = item.file_name();
            let own = item.metadata();
            let (name, exact) = match raw.clone().into_string() {
                Ok(name) => (name, true),
                Err(raw) => (raw.to_string_lossy().into_owned(), false),
            };
            let full = join(path, &name);
            if own.file_type() == FileType::Symlink {
                let sftp = self.sftp.clone();
                let target_path = SftpString::from(path).join(&raw);
                links.spawn(async move {
                    let target = sftp.metadata(target_path).await.ok();
                    RemoteEntry {
                        exact_name: exact,
                        ..entry(name, full, &own, target.as_ref())
                    }
                });
            } else {
                entries.push(RemoteEntry {
                    exact_name: exact,
                    ..entry(name, full, &own, None)
                });
            }
        }
        while let Some(link) = links.join_next().await {
            if let Ok(link) = link {
                entries.push(link);
            }
        }
        entries.sort_by(|a, b| a.name.cmp(&b.name));
        Ok(entries)
    }

    async fn remove_async(&self, path: &str) -> Result<(), FilesError> {
        let attributes = self.lstat(path).await?;
        let result = if attributes.file_type() == FileType::Dir {
            self.sftp.remove_dir(path).await
        } else {
            self.sftp.remove_file(path).await
        };
        result.map_err(|error| FilesError::remote(path, error))
    }

    /// Depth first, never through links. Names are kept as the server has them, UTF-8 or not, and
    /// what is gone already counts as removed.
    async fn remove_tree_async(&self, path: &str) -> Result<(), FilesError> {
        let mut pending = vec![(SftpString::from(path), false)];
        while let Some((current, emptied)) = pending.pop() {
            let failed = |error| FilesError::remote(&current.to_string_lossy(), error);
            let attributes = match self.sftp.symlink_metadata(current.clone()).await {
                Ok(attributes) => attributes,
                Err(error) if current != path && is_gone(&error) => continue,
                Err(error) => return Err(failed(error)),
            };
            let result = if attributes.file_type() != FileType::Dir {
                self.sftp.remove_file(current.clone()).await
            } else if emptied {
                self.sftp.remove_dir(current.clone()).await
            } else {
                let listed = self.sftp.read_dir(current.clone()).await.map_err(failed)?;
                pending.push((current.clone(), true));
                for item in listed {
                    pending.push((current.join(item.file_name()), false));
                }
                Ok(())
            };
            match result {
                Err(error) if !is_gone(&error) => return Err(failed(error)),
                _ => {}
            }
        }
        Ok(())
    }

    async fn exists(&self, path: &str) -> Result<bool, FilesError> {
        match self.lstat(path).await {
            Ok(_) => Ok(true),
            Err(FilesError::NotFound { .. }) => Ok(false),
            Err(error) => Err(error),
        }
    }

    async fn rename_async(&self, from: &str, to: &str) -> Result<(), FilesError> {
        // SFTP itself would refuse too, but without saying why.
        if self.exists(to).await? {
            return Err(FilesError::Exists {
                detail: format!("{to} already exists"),
            });
        }
        self.sftp
            .rename(from, to)
            .await
            .map_err(|error| FilesError::remote(from, error))
    }

    async fn download_async(
        &self,
        path: &str,
        fd: i32,
        transfer: &Transfer,
    ) -> Result<u64, FilesError> {
        let local = local_file(fd)?;
        let remote = self
            .sftp
            .open(path)
            .await
            .map_err(|error| FilesError::remote(path, error))?;
        tokio::select! {
            result = copy(remote, local, transfer) => result.map_err(|error| match error {
                CopyError::Read(error) => FilesError::remote_io(path, &error),
                CopyError::Write(error) => FilesError::local(&error),
            }),
            () = transfer.cancelled() => Err(FilesError::Cancelled),
        }
    }

    async fn upload_async(
        &self,
        fd: i32,
        path: &str,
        modified: Option<i64>,
        transfer: &Transfer,
    ) -> Result<u64, FilesError> {
        let local = local_file(fd)?;
        let (folder, name) = split(path);
        let part = join(folder, &part_name(name));
        // A file that is replaced keeps its permissions, such as being executable. Until then
        // only its owner may read the new one, as the old one may have been private.
        let permissions = match self.lstat(path).await {
            Ok(old) if old.file_type() == FileType::File => {
                old.permissions.map(|mode| mode & 0o7777)
            }
            _ => None,
        };
        let private = FileAttributes {
            permissions: permissions.map(|_| 0o600),
            ..FileAttributes::empty()
        };
        let remote = self
            .sftp
            .open_with_flags_and_attributes(
                part.as_str(),
                OpenFlags::CREATE | OpenFlags::TRUNCATE | OpenFlags::WRITE,
                private,
            )
            .await
            .map_err(|error| FilesError::remote(path, error))?;
        let copied = tokio::select! {
            result = copy(local, remote, transfer) => result.map_err(|error| match error {
                CopyError::Read(error) => FilesError::local(&error),
                CopyError::Write(error) => FilesError::remote_io(path, &error),
            }),
            () = transfer.cancelled() => Err(FilesError::Cancelled),
        };
        let finished = match copied {
            Ok(total) => self
                .put_in_place(&part, path, permissions, modified)
                .await
                .map(|()| total),
            Err(error) => Err(error),
        };
        if finished.is_err() {
            let _ = self.sftp.remove_file(part.as_str()).await;
        }
        finished
    }

    async fn put_in_place(
        &self,
        part: &str,
        path: &str,
        permissions: Option<u32>,
        modified: Option<i64>,
    ) -> Result<(), FilesError> {
        let time = modified.and_then(|time| u32::try_from(time).ok());
        if permissions.is_some() || time.is_some() {
            let attributes = FileAttributes {
                permissions,
                atime: time,
                mtime: time,
                ..FileAttributes::empty()
            };
            // Only nice to have: if refused, a replaced file stays readable by its owner only.
            let _ = self.sftp.set_metadata(part, attributes).await;
        }
        let failed = |error| FilesError::remote(path, error);
        // Replaces an older file at once, where the server can.
        if self.sftp.posix_rename(part, path).await.map_err(failed)? {
            return Ok(());
        }
        if self.exists(path).await? {
            self.sftp.remove_file(path).await.map_err(failed)?;
        }
        self.sftp.rename(part, path).await.map_err(failed)
    }
}

#[uniffi::export]
impl RemoteFiles {
    /// The folder SFTP starts in, usually the home folder.
    pub fn home(&self) -> Result<String, FilesError> {
        runtime().block_on(async {
            self.sftp
                .canonicalize(".")
                .await
                .map(|home| home.to_string_lossy().into_owned())
                .map_err(|error| FilesError::remote(".", error))
        })
    }

    /// Sorted by name, without `.` and `..`.
    pub fn list(&self, path: String) -> Result<Vec<RemoteEntry>, FilesError> {
        runtime().block_on(self.list_async(&path))
    }

    pub fn stat(&self, path: String) -> Result<RemoteEntry, FilesError> {
        runtime().block_on(self.describe(&path))
    }

    pub fn create_dir(&self, path: String) -> Result<(), FilesError> {
        runtime().block_on(async {
            if self.exists(&path).await? {
                return Err(FilesError::Exists {
                    detail: format!("{path} already exists"),
                });
            }
            self.sftp
                .create_dir(path.as_str())
                .await
                .map_err(|error| FilesError::remote(&path, error))
        })
    }

    /// Refuses to replace something that is already at `to`.
    pub fn rename(&self, from: String, to: String) -> Result<(), FilesError> {
        runtime().block_on(self.rename_async(&from, &to))
    }

    /// A file, a link, or an empty folder.
    pub fn remove(&self, path: String) -> Result<(), FilesError> {
        runtime().block_on(self.remove_async(&path))
    }

    /// A folder with everything in it. Links are removed, not followed.
    pub fn remove_tree(&self, path: String) -> Result<(), FilesError> {
        runtime().block_on(self.remove_tree_async(&path))
    }

    /// Writes the file at `path` into `fd`, which this takes over and closes. Returns its size.
    pub fn download(
        &self,
        path: String,
        fd: i32,
        transfer: Arc<Transfer>,
    ) -> Result<u64, FilesError> {
        runtime().block_on(self.download_async(&path, fd, &transfer))
    }

    /// Writes everything in `fd`, which this takes over and closes, to `path`, replacing what
    /// was there only once it is complete. `modified`: seconds since 1970.
    pub fn upload(
        &self,
        fd: i32,
        path: String,
        modified: Option<i64>,
        transfer: Arc<Transfer>,
    ) -> Result<u64, FilesError> {
        runtime().block_on(self.upload_async(fd, &path, modified, &transfer))
    }

    /// Ends this SFTP session. The connection itself stays.
    pub fn end(&self) {
        runtime().block_on(async {
            let _ = self.sftp.close().await;
        });
    }
}

#[uniffi::export]
impl Session {
    /// SFTP on this session's connection. SSH sessions and those from `connect_files` only.
    pub fn files(&self) -> Result<Arc<RemoteFiles>, FilesError> {
        let (sender, receiver) = oneshot::channel();
        self.commands
            .send(Command::OpenFiles(sender))
            .map_err(|_| FilesError::lost("the session has ended"))?;
        runtime().block_on(async {
            match tokio::time::timeout(OPEN_TIMEOUT, receiver).await {
                Err(_) => Err(FilesError::lost("the server did not start SFTP")),
                Ok(Err(_)) => Err(FilesError::Unavailable {
                    detail: "this session has no SSH connection for files".to_owned(),
                }),
                Ok(Ok(Err((reason, detail)))) => Err(if reason == CloseReason::Network {
                    FilesError::ConnectionLost { detail }
                } else {
                    FilesError::Unavailable { detail }
                }),
                Ok(Ok(Ok(sftp))) => Ok(Arc::new(RemoteFiles {
                    sftp: Arc::new(sftp),
                })),
            }
        })
    }
}

/// The session behind `Session::connect_files`: a login that answers `OpenFiles` until closed.
pub(crate) async fn serve(
    config: SshConfig,
    secrets: Secrets,
    hops: Vec<Hop>,
    events: Events,
    mut commands: mpsc::UnboundedReceiver<Command>,
    mut close: watch::Receiver<bool>,
) -> Ended {
    let connecting = ssh::connect(&config, secrets, hops, None, &events);
    let connection = match unless_closed(&mut close, connecting).await {
        None => return ended(CloseReason::LocalClose, ""),
        Some(Ok(connection)) => connection,
        Some(Err(reason)) => return reason,
    };
    events.send(SessionEvent::Connected).await;
    // Started beside the loop, which keeps seeing a close meanwhile.
    let mut opening = FuturesUnordered::new();
    let result = loop {
        tokio::select! {
            biased;
            () = close_requested(&mut close) => break ended(CloseReason::LocalClose, ""),
            Some(()) = opening.next(), if !opening.is_empty() => {}
            command = commands.recv() => match command {
                Some(Command::OpenFiles(reply)) => {
                    let connection = &connection;
                    opening.push(async move {
                        let _ = reply.send(connection.open_files().await);
                    });
                }
                Some(Command::Suspend(reply)) => {
                    let _ = reply.send(None);
                }
                Some(_) => {}
                None => break ended(CloseReason::LocalClose, ""),
            },
            () = connection.closed() => break ended(CloseReason::Network, "connection lost"),
        }
    };
    drop(opening);
    let _ = tokio::time::timeout(ssh::DISCONNECT_TIMEOUT, connection.disconnect()).await;
    result
}

#[cfg(test)]
mod tests {
    use super::{join, part_name, split};

    #[test]
    fn names_a_part_file_briefly_and_apart() {
        let long = "é".repeat(127) + "x";
        let part = part_name(&long);
        assert!(part.len() < 80, "{part}");
        assert!(part.starts_with('.') && part.ends_with(".shellock-part"));
        assert_ne!(part_name("a.txt"), part_name("b.txt"));
        // Also two uploads of one file at once.
        assert_ne!(part_name("a.txt"), part_name("a.txt"));
    }

    #[test]
    fn splits_and_joins_paths() {
        assert_eq!(split("/home/me/notes.txt"), ("/home/me", "notes.txt"));
        assert_eq!(split("/notes.txt"), ("/", "notes.txt"));
        assert_eq!(split("notes.txt"), (".", "notes.txt"));
        assert_eq!(split("/home/me/folder/"), ("/home/me", "folder"));
        assert_eq!(join("/", "a"), "/a");
        assert_eq!(join("/home", "a"), "/home/a");
    }
}
