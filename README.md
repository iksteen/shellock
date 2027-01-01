# Shellock

[![Build and test](https://github.com/iksteen/shellock/actions/workflows/build.yml/badge.svg?branch=main)](https://github.com/iksteen/shellock/actions/workflows/build.yml)

![Shellock: a padlock with a terminal prompt on it](docs/logo.svg)

Shellock is an Android terminal client for **SSH**, **mosh** and **telnet**. It is built for
working in a real Unix shell from a touch keyboard, without being careless with your keys.

> **Status:** complete but young. Tested on emulators with Android 16 and 17 against OpenSSH 10.6,
> mosh 1.4 and a Linux telnetd, and in use on a phone with Android 16.

## What it does

### Connections
- SSH, mosh and telnet, several sessions at once, with a session manager to switch between them. Holding its button goes to the next session.
- **Connecting is guided, step by step**: connect, verify the server, log in. A host is all you
  have to enter. Shellock asks for the rest when it is needed, lets you choose between a password
  and a key, and saves your answers once they work, if you want. When something fails you see at
  which step and why, with a log, and can correct it and try again.
- **Mosh pauses in the background.** No traffic and no timers while Shellock is not on screen.
  It picks up where it left off when you return, also after a network change or after Android has
  killed the app. For that the session is saved in the vault, which the first mosh connection sets up.
- **Jump hosts and proxies.** Reach a server through one or more SSH jump hosts, like `ProxyJump`
  in OpenSSH, or through a SOCKS5 or HTTP proxy as the first hop. A jump host can be another saved
  connection or have its own login, and each has its own host key check.
- **A route per network.** A connection can use another host and jump chain on certain Wi-Fi
  networks, on mobile data or with a VPN on, such as directly at home and through a jump host
  elsewhere. Shellock takes the first route that matches, shows which one and why, and lets you
  pick another for one attempt. "Test this route" tries a route before you save it.
- **Options for `mosh-server`** per connection: its command and UDP ports, whether it listens on all
  addresses, after how many hours without contact it ends, and what runs instead of your shell, such
  as `tmux new -A -s main`.
- **SSH and telnet in the background** are up to you: ask, keep alive, or disconnect. There is a
  global default and a setting per connection.
- **Snippets** that run when a connection opens, or on demand.

### Files
- **Browse a server's files over SFTP**, for SSH and mosh connections: from an open session's menu,
  which reuses an SSH session's connection, or from the folder button on a saved connection.
- **Download** to Downloads/Shellock, save elsewhere with "Save as…", or open a file in another app.
  **Upload** files or whole folders, also from another app's Share menu. Folders download and upload
  with everything in them.
- New folder, rename and delete. An upload replaces a file only once it is complete, and asks first
  when a name is taken.
- Transfers keep going in the background, with progress and Cancel in the notification.

### Identities and keys
- Central identities (username, password, key) that connections can share. Every field can be
  overridden per connection, and a connection works without an identity too.
- Generate or import SSH keys: Ed25519, RSA, ECDSA, and the post-quantum hybrid
  `ssh-mldsa44-ed25519`.
- **Connections on the home screen**: an icon that connects, or returns to the session if it is still
  open. Add it from the connection's own screen.
- **Install a public key on a server** from the key's own screen, like `ssh-copy-id`. Shellock
  logs in once, adds the key to `~/.ssh/authorized_keys`, and asks the server whether it accepts it.
- Secrets are encrypted with a key held by Android Keystore and unlocked with your fingerprint,
  face or device PIN. They lock again after a timeout. Sensitive identities can ask every time.

### Terminal
- A **key bar** between terminal and keyboard: a keyboard toggle, a scrollable row of keys
  (Esc, Tab, Ctrl, Alt, `~` and a keypad) and a button for the session manager.
- The row is fully customizable. **Long-press** a key for more symbols, like accented letters on
  the Android keyboard.
- **Ctrl, Alt and Shift** hold for the next key after a tap, and until tapped again after a double
  tap. They stay on after the arrows, Home/End and PgUp/PgDn, so that Ctrl+→ can skip several words.
- The **keypad** key (✥) opens and closes a pad with the arrows, Home/End and PgUp/PgDn, laid out as
  on a numeric keypad. You can keep typing while it is open, and the arrows repeat while held. Drag
  its centre to move it; a double tap there puts it back.
- **Copying from a server**: programs such as slosh and `tmux` can put text on your clipboard if you
  allow it, for all connections or for some. It is off by default, works only for the terminal on
  screen, and never lets a server read your clipboard. Mosh passes on up to 12 kB at a time.
- **Links** open after you confirm, also those that programs such as codex add to text (OSC 8).
  Shellock shows where a link leads first, and warns if its text names another site, if it has a
  user name in front of the host or letters that imitate others, or if it is not encrypted. It opens
  only web links: `file://` and other kinds are explained and can be copied. Over mosh, links
  need a `mosh-server` built after 1.4.0, as 1.4.0 drops them.
- The **volume keys** change the text size, for all terminals and for good.
- **Symbols that Android lacks**, such as `⏵`, Powerline separators and legacy computing shapes, come
  from a small built-in font.
- **Mouse support** with standard terminal mouse codes: tap to click, swipe to scroll, hold
  and then move to drag. A tap on a link still opens it. Physical mice work too. Swiping also
  scrolls full-screen programs that do not use the mouse, such as `less`.

## Requirements

- Android 11 (API 30) or newer, on arm64 or x86_64.
- A device screen lock, if you want Shellock to store passwords or keys.
- For mosh: `mosh-server` on the remote host, and UDP reachable (60000–61000 by default).
- For `ssh-mldsa44-ed25519` keys: OpenSSH 10.6 or newer on the server.

## Good to know

- **Telnet is not encrypted.** Everything, including passwords, is readable on the network.
  Shellock marks these sessions clearly.
- With telnet, snippets that run at connect wait for a prompt that ends with `$`, `#`, `%`, `>` or
  one of a few symbols that themes use, because nothing else shows that the login is over. After
  another prompt, run them from the session menu.
- **Removing your device's screen lock destroys the Keystore keys**, and the stored secrets with
  them. Keep a copy of keys you cannot replace.
- Mosh only synchronizes the visible screen, so scrollback is limited. Use
  [slosh](https://slosh.foo/), `tmux` or `screen` on the server if you need history. Opening the
  keyboard makes the window smaller, and `mosh-server` then drops the bottom rows, with any client.
- For some emoji, such as flags and those joined from several, mosh counts other columns than newer
  programs do. The text after them may then be a few columns off, with any client.
- Copying from `tmux` over mosh needs a line in `~/.tmux.conf`, because `mosh-server` ignores what
  `tmux` sends by itself: `set -as terminal-overrides ',*:Ms=\E]52;c%p1%.0s;%p2%s\007'`
- Copying the same text twice in a row over mosh reaches the phone once, because `mosh-server` only
  sends changes. If you copied something else on the phone in between, that stays on the clipboard.
- **On Android 17 and newer**, connecting to a device on your local network needs the "Nearby
  devices" permission. Shellock asks for it only when you connect to such a host.
- **Wi-Fi routes need location access**, because Android only tells apps the name of a Wi-Fi
  network with it. Shellock asks for it when you add a Wi-Fi route, and uses it for nothing else.
  Without it, or with location turned off, Wi-Fi routes are not used. Routes for mobile data or a
  VPN need no permission.
- **Mosh through jump hosts** only carries the login. Mosh itself then reaches the server
  directly over UDP, so this device must be able to find the server by its name and reach its mosh
  ports, even if its SSH port is only reachable through the jump host.
- Closing a mosh session also ends `mosh-server`, for which a session that Android ended may have to
  be unlocked first. If the server cannot be reached, `mosh-server` keeps running there, and
  Shellock says so.
- **A mosh session follows its routes.** On another network it continues at the host of the route for
  that network, for example from an address on your LAN to the server's Tailscale name. If nothing
  answers there, it goes back to the old address. All routes must lead to the same machine, with
  the same mosh ports, and `mosh-server` must listen on all addresses. It does so by default if the
  connection had such a route when the session started.
- When the network changes, mosh sessions continue. SSH and telnet sessions usually end with the old
  network, and reconnecting picks the route for the new one.
- If Android kills Shellock while it is on screen, its mosh sessions are lost. Saving their state
  while they are active would risk reusing encryption nonces.

## To do

Not there yet, but on the list: port forwarding, agent forwarding, cloud sync, and FIDO2 keys.

## Building

You need JDK 17, the Android SDK (platform 37.1, NDK 27.1, CMake 3.22.1), and Rust with the Android targets:

```sh
rustup target add aarch64-linux-android x86_64-linux-android
cargo install cargo-ndk
./gradlew :app:assembleDebug
```

Gradle builds the Rust core and its Kotlin bindings as part of the app build.

Signed release build:

```sh
tools/release.sh    # writes app/build/outputs/apk/release/shellock.apk
```

This needs the private key in `.signing/shellock-private.pem`, which git ignores. Its public half is
[`keys/release-certificate.pem`](keys/release-certificate.pem). Android only updates an installed app with a build signed
by the same key, so keep a backup. For builds of your own, remove the certificate and run `tools/release.sh new-key`.

The version comes from the latest tag. Pushing a tag makes [`release.yml`](.github/workflows/release.yml) test, build
and, once approved, sign and publish a release:

```sh
git tag v1.2.3-rc.1 && git push origin v1.2.3-rc.1    # a release candidate, shown as a pre-release
git tag v1.2.3 && git push origin v1.2.3              # the release
```

Candidates have the same key and application ID, so each version installs over the previous one.

Tests:

```sh
./gradlew :app:testDebugUnitTest :termlib:testDebugUnitTest
rust/test.sh    # needs OpenSSH 10.6 or newer and mosh-server 1.4.0 on this machine
```

GitHub runs these for every push and pull request, see [`build.yml`](.github/workflows/build.yml).

## Layout

| Path | Contents |
|---|---|
| `app/` | Android app: Compose UI, vault, database, session service |
| `termlib/` | Terminal widget, vendored from [connectbot/termlib](https://github.com/connectbot/termlib), with mouse support added |
| `rust/shellock-core/` | SSH, telnet, key handling, and the common session interface |
| `rust/shellock-mosh/` | Mosh client, vendored from [wandcs/mosh-client-rs](https://github.com/wandcs/mosh-client-rs), with pause and restore added |
| `rust/shellock-ffi/` | Kotlin bindings (UniFFI) |
| `licenses/` | Licence texts and the list of bundled software |
| `tools/` | Scripts for release builds, fonts and the logo |
| `docs/` | Logo |

## Licence

Apache-2.0, see [LICENSE](LICENSE). Vendored code keeps its own licence, see [NOTICE](NOTICE).

The app lists the licences of everything it contains under *Settings › Licences*. The build collects them from the
libraries themselves, and from [`licenses/components.json`](licenses/components.json) what they do not say. It stops
when a library has no known licence, so that a new one cannot be forgotten.

Shellock is not affiliated with the Mosh, OpenSSH or ConnectBot projects.
