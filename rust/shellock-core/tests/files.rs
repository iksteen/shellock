//! SFTP against the installed OpenSSH server and its sftp-server.

mod common;

use std::io::{Read, Write};
use std::net::TcpListener;
use std::os::fd::IntoRawFd;
use std::os::unix::fs::PermissionsExt;
use std::path::Path;
use std::sync::Arc;
use std::time::{Duration, Instant};

use common::{Client, SIZE, Sshd, key_login};
use shellock_core::files::{EntryKind, FilesError, RemoteFiles, Transfer};
use shellock_core::hops::Hop;
use shellock_core::keys::{KeyMaterial, KeySpec, generate_key};
use shellock_core::session::{Credentials, Session};
use shellock_core::telnet::TelnetConfig;

fn server() -> (Sshd, KeyMaterial) {
    let key = generate_key(KeySpec::Ed25519).unwrap();
    (Sshd::start(&[&key.line()], &["ed25519"]), key)
}

/// A login for files only, and its SFTP session.
fn files(server: &Sshd, key: &KeyMaterial) -> (Client, Arc<RemoteFiles>) {
    let session = Session::connect_files(server.config(), key_login(&key.private_key), vec![]);
    let mut client = Client::new(session);
    client.accept_host_key();
    client.expect_connected();
    let files = client.session.files().unwrap();
    (client, files)
}

/// Where the tests may write on the server, as a path for SFTP.
fn place(server: &Sshd) -> String {
    let root = server.directory.path().join("files");
    std::fs::create_dir_all(&root).unwrap();
    root.to_str().unwrap().to_owned()
}

/// Bytes that do not repeat, so that a misplaced block shows.
fn content(size: usize) -> Vec<u8> {
    let mut state: u64 = 0x9E37_79B9_7F4A_7C15 ^ size as u64;
    (0..size)
        .map(|_| {
            state ^= state << 13;
            state ^= state >> 7;
            state ^= state << 17;
            state as u8
        })
        .collect()
}

fn fd_to_read(path: &Path) -> i32 {
    std::fs::File::open(path).unwrap().into_raw_fd()
}

fn fd_to_write(path: &Path) -> i32 {
    std::fs::File::create(path).unwrap().into_raw_fd()
}

fn running_as_root() -> bool {
    common::user() == "root"
}

#[test]
fn browses_and_changes_files() {
    let (server, key) = server();
    let (_client, files) = files(&server, &key);
    let root = place(&server);
    let local = Path::new(&root);
    assert_eq!(
        files.home().unwrap(),
        format!("{}/home", server.directory.path().display())
    );

    files.create_dir(format!("{root}/folder")).unwrap();
    std::fs::write(local.join("folder/inside.txt"), b"inside").unwrap();
    std::fs::write(local.join("notes.txt"), b"twelve bytes").unwrap();
    std::os::unix::fs::symlink(local.join("folder"), local.join("to-folder")).unwrap();
    std::os::unix::fs::symlink(local.join("missing"), local.join("dangling")).unwrap();

    let listed = files.list(root.clone()).unwrap();
    let names: Vec<_> = listed.iter().map(|entry| entry.name.as_str()).collect();
    assert_eq!(names, ["dangling", "folder", "notes.txt", "to-folder"]);
    let by_name = |name: &str| listed.iter().find(|entry| entry.name == name).unwrap();
    assert_eq!(
        (by_name("folder").kind, by_name("folder").is_link),
        (EntryKind::Folder, false)
    );
    assert_eq!(
        (by_name("to-folder").kind, by_name("to-folder").is_link),
        (EntryKind::Folder, true)
    );
    assert_eq!(
        (by_name("dangling").kind, by_name("dangling").is_link),
        (EntryKind::Other, true)
    );
    let notes = by_name("notes.txt");
    assert_eq!((notes.kind, notes.size), (EntryKind::File, 12));
    assert_eq!(notes.path, format!("{root}/notes.txt"));
    assert!(notes.modified.is_some());
    assert!(notes.permissions.is_some_and(|bits| bits <= 0o7777));
    assert_eq!(
        files.stat(format!("{root}/to-folder")).unwrap().kind,
        EntryKind::Folder
    );

    // Nothing is replaced by renaming or by a new folder.
    let exists = files.rename(format!("{root}/notes.txt"), format!("{root}/folder"));
    assert!(
        matches!(exists, Err(FilesError::Exists { .. })),
        "{exists:?}"
    );
    let exists = files.create_dir(format!("{root}/folder"));
    assert!(
        matches!(exists, Err(FilesError::Exists { .. })),
        "{exists:?}"
    );
    files
        .rename(format!("{root}/notes.txt"), format!("{root}/renamed.txt"))
        .unwrap();
    assert_eq!(
        std::fs::read(local.join("renamed.txt")).unwrap(),
        b"twelve bytes"
    );

    files.remove(format!("{root}/renamed.txt")).unwrap();
    // A link goes, not what it leads to.
    files.remove(format!("{root}/to-folder")).unwrap();
    assert!(local.join("folder/inside.txt").exists());
    assert!(files.remove(format!("{root}/folder")).is_err());
    std::os::unix::fs::symlink(local.join("folder"), local.join("folder/loop")).unwrap();
    files.remove_tree(format!("{root}/folder")).unwrap();
    assert!(!local.join("folder").exists());

    let missing = files.list(format!("{root}/missing"));
    assert!(
        matches!(missing, Err(FilesError::NotFound { .. })),
        "{missing:?}"
    );
    if !running_as_root() {
        std::fs::create_dir(local.join("closed")).unwrap();
        std::fs::set_permissions(local.join("closed"), std::fs::Permissions::from_mode(0o000))
            .unwrap();
        let denied = files.list(format!("{root}/closed"));
        std::fs::set_permissions(local.join("closed"), std::fs::Permissions::from_mode(0o755))
            .unwrap();
        assert!(
            matches!(denied, Err(FilesError::PermissionDenied { .. })),
            "{denied:?}"
        );
    }
}

#[test]
fn transfers_files_both_ways() {
    let (server, key) = server();
    let (_client, files) = files(&server, &key);
    let root = place(&server);
    let local = tempfile::TempDir::new().unwrap();
    for size in [0, 1 << 20, 200 << 20] {
        let original = content(size);
        let source = local.path().join("source");
        std::fs::write(&source, &original).unwrap();
        let remote = format!("{root}/copy-{size}");

        let started = Instant::now();
        let upload = Transfer::new();
        let sent = files
            .upload(
                fd_to_read(&source),
                remote.clone(),
                Some(1_700_000_000),
                upload.clone(),
            )
            .unwrap();
        let up = started.elapsed();
        assert_eq!((sent, upload.done()), (size as u64, size as u64));
        let entry = files.stat(remote.clone()).unwrap();
        assert_eq!(
            (entry.size, entry.modified),
            (size as u64, Some(1_700_000_000))
        );

        let started = Instant::now();
        let back = local.path().join("back");
        let received = files
            .download(remote.clone(), fd_to_write(&back), Transfer::new())
            .unwrap();
        let down = started.elapsed();
        assert_eq!(received, size as u64);
        assert!(
            std::fs::read(&back).unwrap() == original,
            "{size} bytes came back changed"
        );
        if size >= 1 << 20 {
            let rate = |time: Duration| size as f64 / (1 << 20) as f64 / time.as_secs_f64();
            println!(
                "{} MiB: up {:.0} MiB/s, down {:.0} MiB/s",
                size >> 20,
                rate(up),
                rate(down)
            );
        }
    }
    // Leaves no part files behind.
    let names: Vec<_> = files
        .list(root)
        .unwrap()
        .into_iter()
        .map(|entry| entry.name)
        .collect();
    assert_eq!(names, ["copy-0", "copy-1048576", "copy-209715200"]);
}

#[test]
fn an_upload_replaces_a_file_only_once_it_is_complete() {
    let (server, key) = server();
    let (_client, files) = files(&server, &key);
    let root = place(&server);
    let target = Path::new(&root).join("target");
    std::fs::write(&target, b"old").unwrap();
    let local = tempfile::TempDir::new().unwrap();
    let source = local.path().join("source");
    std::fs::write(&source, content(200 << 20)).unwrap();

    let transfer = Transfer::new();
    let running = {
        let (files, transfer) = (files.clone(), transfer.clone());
        let (fd, path) = (fd_to_read(&source), target.to_str().unwrap().to_owned());
        std::thread::spawn(move || files.upload(fd, path, None, transfer))
    };
    let deadline = Instant::now() + Duration::from_secs(20);
    while transfer.done() == 0 {
        assert!(Instant::now() < deadline, "the upload did not start");
        std::thread::sleep(Duration::from_millis(5));
    }
    // What replaces a file is for its owner only until it is in place.
    let part = std::fs::read_dir(&root)
        .unwrap()
        .map(|item| item.unwrap().path())
        .find(|path| path.to_string_lossy().ends_with(".shellock-part"))
        .expect("a part file");
    let mode = std::fs::metadata(&part).unwrap().permissions().mode();
    assert_eq!(mode & 0o777, 0o600);
    transfer.cancel();
    let result = running.join().unwrap();
    assert!(matches!(result, Err(FilesError::Cancelled)), "{result:?}");
    assert_eq!(std::fs::read(&target).unwrap(), b"old");
    let names: Vec<_> = files
        .list(root.clone())
        .unwrap()
        .into_iter()
        .map(|entry| entry.name)
        .collect();
    assert_eq!(names, ["target"]);

    // Replacing keeps the permissions of what was there.
    std::fs::set_permissions(&target, std::fs::Permissions::from_mode(0o750)).unwrap();
    std::fs::write(&source, b"new").unwrap();
    files
        .upload(
            fd_to_read(&source),
            target.to_str().unwrap().to_owned(),
            None,
            Transfer::new(),
        )
        .unwrap();
    assert_eq!(std::fs::read(&target).unwrap(), b"new");
    let mode = std::fs::metadata(&target).unwrap().permissions().mode();
    assert_eq!(mode & 0o777, 0o750);
}

#[test]
fn uploads_a_name_as_long_as_the_server_allows() {
    let (server, key) = server();
    let (_client, files) = files(&server, &key);
    let root = place(&server);
    // 255 bytes, the usual limit, in two-byte letters and one more.
    let name = "é".repeat(127) + "x";
    assert_eq!(name.len(), 255);
    let local = tempfile::TempDir::new().unwrap();
    let source = local.path().join("source");
    std::fs::write(&source, b"long").unwrap();
    files
        .upload(
            fd_to_read(&source),
            format!("{root}/{name}"),
            None,
            Transfer::new(),
        )
        .unwrap();
    assert_eq!(
        std::fs::read(Path::new(&root).join(&name)).unwrap(),
        b"long"
    );
}

#[test]
fn the_terminal_goes_on_while_sftp_does_not_start() {
    let key = generate_key(KeySpec::Ed25519).unwrap();
    let server = Sshd::start_with(
        &[&key.line()],
        &["ed25519"],
        "Subsystem sftp /bin/sleep 600\n",
    );
    let credentials = key_login(&key.private_key);
    let session = Session::connect_ssh(server.config(), credentials, vec![], SIZE, vec![]);
    let mut client = Client::new(session);
    client.accept_host_key();
    client.expect_connected();
    let opening = {
        let session = client.session.clone();
        std::thread::spawn(move || session.files())
    };
    std::thread::sleep(Duration::from_millis(500));
    client.type_line("echo going-$((40+2))");
    client.wait_for("going-42");

    // Ending the session ends the wait as well.
    let started = Instant::now();
    client.session.disconnect();
    client.expect_closed();
    let result = opening.join().unwrap();
    assert!(result.is_err());
    assert!(started.elapsed() < Duration::from_secs(10));
}

#[test]
fn two_uploads_to_one_place_at_once_leave_one_whole_file() {
    let (server, key) = server();
    let (_client, files) = files(&server, &key);
    let root = place(&server);
    let local = tempfile::TempDir::new().unwrap();
    let sources: Vec<_> = ["a", "b"]
        .into_iter()
        .map(|letter| {
            let source = local.path().join(letter);
            std::fs::write(&source, letter.repeat(20 << 20)).unwrap();
            source
        })
        .collect();
    let target = format!("{root}/same");
    let running: Vec<_> = sources
        .iter()
        .map(|source| {
            let (files, fd, target) = (files.clone(), fd_to_read(source), target.clone());
            std::thread::spawn(move || files.upload(fd, target, None, Transfer::new()))
        })
        .collect();
    for upload in running {
        upload.join().unwrap().unwrap();
    }
    let left = std::fs::read(&target).unwrap();
    assert!(left == "a".repeat(20 << 20).as_bytes() || left == "b".repeat(20 << 20).as_bytes());
    assert_eq!(std::fs::read_dir(&root).unwrap().count(), 1);
}

#[test]
fn a_name_that_is_not_utf8_is_listed_as_such_and_removed_with_its_folder() {
    use std::os::unix::ffi::OsStrExt;
    let (server, key) = server();
    let (_client, files) = files(&server, &key);
    let root = place(&server);
    let folder = Path::new(&root).join("old");
    std::fs::create_dir_all(folder.join("inner")).unwrap();
    let latin1 = std::ffi::OsStr::from_bytes(b"caf\xe9.txt");
    std::fs::write(folder.join(latin1), b"x").unwrap();
    std::fs::write(folder.join("inner").join(latin1), b"x").unwrap();
    std::fs::write(folder.join("plain.txt"), b"x").unwrap();

    let entries = files.list(format!("{root}/old")).unwrap();
    let odd = entries
        .iter()
        .find(|entry| entry.name.starts_with("caf"))
        .unwrap();
    assert_eq!(odd.name, "caf\u{fffd}.txt");
    assert!(!odd.exact_name);
    assert!(
        entries
            .iter()
            .filter(|entry| entry.name != odd.name)
            .all(|entry| entry.exact_name)
    );

    files.remove_tree(format!("{root}/old")).unwrap();
    assert!(!folder.exists());
}

#[test]
fn a_download_can_be_cancelled() {
    let (server, key) = server();
    let (_client, files) = files(&server, &key);
    let root = place(&server);
    std::fs::write(Path::new(&root).join("big"), content(200 << 20)).unwrap();
    let local = tempfile::TempDir::new().unwrap();
    let transfer = Transfer::new();
    let running = {
        let (files, transfer) = (files.clone(), transfer.clone());
        let fd = fd_to_write(&local.path().join("big"));
        std::thread::spawn(move || files.download(format!("{root}/big"), fd, transfer))
    };
    while transfer.done() == 0 {
        std::thread::sleep(Duration::from_millis(5));
    }
    transfer.cancel();
    let result = running.join().unwrap();
    assert!(matches!(result, Err(FilesError::Cancelled)), "{result:?}");
}

#[test]
fn uses_the_connection_of_a_terminal_session() {
    let (server, key) = server();
    let credentials = key_login(&key.private_key);
    let session = Session::connect_ssh(server.config(), credentials, vec![], SIZE, vec![]);
    let mut client = Client::new(session);
    client.accept_host_key();
    client.expect_connected();
    let files = client.session.files().unwrap();
    let root = place(&server);
    std::fs::write(Path::new(&root).join("seen"), b"").unwrap();
    assert_eq!(files.list(root).unwrap()[0].name, "seen");
    // The shell goes on as before.
    client.type_line("echo still-$((40+2))");
    client.wait_for("still-42");

    client.session.disconnect();
    client.expect_closed();
    let lost = files.home();
    assert!(
        matches!(lost, Err(FilesError::ConnectionLost { .. })),
        "{lost:?}"
    );
}

#[test]
fn reaches_files_through_a_jump_host() {
    let key = generate_key(KeySpec::Ed25519).unwrap();
    let jump = Sshd::start(&[&key.line()], &["ed25519"]);
    let target = Sshd::start(&[&key.line()], &["ed25519"]);
    let hops = vec![Hop::Ssh {
        config: jump.config(),
        credentials: key_login(&key.private_key),
    }];
    let session = Session::connect_files(target.config(), key_login(&key.private_key), hops);
    let mut client = Client::new(session);
    client.accept_host_key();
    client.accept_host_key();
    client.expect_connected();
    let root = place(&target);
    std::fs::write(Path::new(&root).join("far"), b"").unwrap();
    assert_eq!(
        client.session.files().unwrap().list(root).unwrap()[0].name,
        "far"
    );
}

#[test]
fn a_telnet_session_has_no_files() {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let port = listener.local_addr().unwrap().port();
    let server = std::thread::spawn(move || {
        let (mut stream, _) = listener.accept().unwrap();
        stream.write_all(b"$ ").unwrap();
        stream
            .set_read_timeout(Some(Duration::from_secs(10)))
            .unwrap();
        let _ = stream.read(&mut [0; 1]);
    });
    let config = TelnetConfig {
        host: "127.0.0.1".to_owned(),
        port,
        auto_login: false,
    };
    let credentials = Credentials {
        username: None,
        password: None,
        private_key: None,
    };
    let mut client = Client::new(Session::connect_telnet(
        config,
        credentials,
        vec![],
        SIZE,
        vec![],
    ));
    client.expect_connected();
    let refused = client.session.files();
    assert!(
        matches!(refused, Err(FilesError::Unavailable { .. })),
        "{:?}",
        refused.err()
    );
    client.session.disconnect();
    client.expect_closed();
    server.join().unwrap();
}
