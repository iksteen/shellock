# Shellock

Shellock is an Android terminal client for **SSH**, **mosh** and **telnet**. It is built for
working in a real Unix shell from a touch keyboard, without being careless with your keys.

> **Status:** in development. See [docs/PLAN.md](docs/PLAN.md) for the design and for which
> milestones are done.

## What it does

### Connections
- SSH, mosh and telnet, several sessions at once, with a session manager to switch between them.
- **Mosh pauses in the background.** No traffic and no timers while Shellock is not on screen.
  It picks up where it left off when you return, also after a network change or after Android has
  killed the app.
- **SSH and telnet in the background** are up to you: ask, keep alive, or disconnect. There is a
  global default and a setting per connection.
- **Snippets** that run when a connection opens, or on demand.

### Identities and keys
- Central identities (username, password, key) that connections can share. Every field can be
  overridden per connection, and a connection works without an identity too.
- Generate or import SSH keys: Ed25519, RSA, ECDSA, and the post-quantum hybrid
  `ssh-mldsa44-ed25519`.
- Secrets are encrypted with a key held by Android Keystore and unlocked with your fingerprint,
  face or device PIN. They lock again after a timeout. Sensitive identities can ask every time.

### Terminal
- A **key bar** between terminal and keyboard: a keyboard toggle, a scrollable row of keys
  (Esc, Tab, Ctrl, Alt, `~`, arrows, PgUp/PgDn, Home/End) and a button for the session manager.
- The row is fully customizable. **Long-press** a key for more symbols, like accented letters on
  the Android keyboard.
- **Mouse support** with standard terminal mouse codes: tap to click, drag to press, move and
  release, two fingers to scroll. Physical mice work too.

## Requirements

- Android 11 (API 30) or newer, on arm64 or x86_64.
- A device screen lock, if you want Shellock to store passwords or keys.
- For mosh: `mosh-server` on the remote host, and UDP reachable (60000–61000 by default).
- For `ssh-mldsa44-ed25519` keys: OpenSSH 10.6 or newer on the server.

## Good to know

- **Telnet is not encrypted.** Everything, including passwords, is readable on the network.
  Shellock marks these sessions clearly.
- **Removing your device's screen lock destroys the Keystore keys**, and the stored secrets with
  them. Keep a copy of keys you cannot replace.
- Mosh only synchronizes the visible screen, so scrollback is limited. Use `tmux` or `screen` on
  the server if you need history.

## Building

You need JDK 17, the Android SDK (platform 37, NDK 27.1), and Rust with the Android targets:

```sh
rustup target add aarch64-linux-android x86_64-linux-android
cargo install cargo-ndk
./gradlew :app:assembleDebug
```

Gradle builds the Rust core and its Kotlin bindings as part of the app build.

## Layout

| Path | Contents |
|---|---|
| `app/` | Android app: Compose UI, vault, database, session service |
| `termlib/` | Terminal widget, vendored from [connectbot/termlib](https://github.com/connectbot/termlib), with mouse support added |
| `rust/shellock-core/` | SSH, telnet, key handling, and the common session interface |
| `rust/shellock-mosh/` | Mosh client, vendored from [wandcs/mosh-client-rs](https://github.com/wandcs/mosh-client-rs), with pause and restore added |
| `rust/shellock-ffi/` | Kotlin bindings (UniFFI) |
| `docs/` | Design and implementation plan |

## Licence

Apache-2.0, see [LICENSE](LICENSE). Vendored code keeps its own licence, see [NOTICE](NOTICE).

Shellock is not affiliated with the Mosh, OpenSSH or ConnectBot projects.
