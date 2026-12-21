# Implementation plan

What Shellock is and does: see the [README](../README.md). This document covers how it is built.

## Decisions
| Topic | Decision |
|---|---|
| Stack | Kotlin/Compose UI, Rust core for SSH, mosh and telnet, vendored termlib for the terminal |
| Secrets | Biometric vault with a background timeout; identities can be marked "always ask" |
| SSH/telnet in background | Ask / keep alive / disconnect. Global default plus per-connection setting. Default: ask where possible, otherwise keep alive |
| Mosh after app kill | Survives: encrypted snapshot, reattaches to the same mosh-server |

### Defaults
- Supported key types: Ed25519, RSA, ECDSA and mldsa44-ed25519. Ed25519 is the preselected type for new keys: mldsa44-ed25519 needs OpenSSH 10.6+ on the server. The generator shows the hybrid type next to it with that note.
- minSdk 30 (Android 11), which allows biometric *or* device PIN on a Keystore key. ABIs: arm64-v8a and x86_64.
- Application ID `org.thegraveyard.shellock` (hard to change once published). Licence Apache-2.0.
- `git init`, with one commit per milestone.

Not in v1: SFTP, port forwarding, agent forwarding, cloud sync, FIDO2 keys. Jump hosts, proxies and routes per network came later.

## Architecture

```
app/       Kotlin, Compose, Room, DataStore: UI, vault, session service
termlib/   vendored connectbot/termlib (Apache-2.0) + mouse patch
rust/
  shellock-core/   session abstraction, SSH (russh 0.66), telnet, key handling (ssh-key 0.7)
  shellock-mosh/   vendored wandcs/mosh-client-rs v0.1.4 (MIT/Apache) + our extensions
  shellock-ffi/    UniFFI 0.33 bindings, built with cargo-ndk from Gradle
docs/PLAN.md, README.md
```

All protocols expose one interface: connect, write, resize, close, and an event stream (output, state, host-key question, auth prompt). Bytes go to termlib's `TerminalEmulator.writeInput`; its keyboard output comes back to the session. Each vendored tree records its upstream commit and our patches in a `VENDOR.md`.

## Design

### SSH
- russh with mlkem768x25519 and curve25519 key exchange. No SHA-1, CBC or `ssh-rsa` signatures by default.
- Auth order: stored key, then stored password, then whatever the user chooses, then keyboard-interactive (covers 2FA).
- Trust on first use with fingerprint confirmation, or for one connection only. A changed host key blocks the connection with an explicit warning. A key of another type than the known one counts as changed: known types are negotiated first.

### Keys
- Generate: Ed25519, mldsa44-ed25519, RSA (default 4096, minimum 3072), ECDSA (default P-256, also P-384/P-521).
- Import from file or paste: OpenSSH, PEM/PKCS#8, PuTTY PPK, with passphrase support. RSA below 2048 bits and DSA are rejected.
- Copy or share the public key. Private export only as passphrase-encrypted OpenSSH, after authentication.
- Install on a server: choose an SSH or mosh connection, go through the same guided steps, and a small `sh` script appends the key to `~/.ssh/authorized_keys`. The key goes through standard input, never through the command line. The script only appends, creates what is missing with private permissions, and leaves a key that is already there alone.
- That login is a one-off, so nothing from it is saved, except the username if the user then chooses to connect with the key. If the connection is already set to use the new key, it is tried, in case the server has it, but a refusal is expected and not shown as a problem.
- Afterwards a second connection, which must present the same host key, asks the server whether the key would be accepted. That needs no signature, so the vault can stay locked. It reveals servers that use another file or distrust the directory.
- Private keys are encrypted blobs, not native Keystore keys: Keystore offers ML-DSA-65/87 only (API 37), not ML-DSA-44. One storage path therefore serves all types.

### Vault
- A random data key encrypts all secrets (AES-256-GCM, with the kind of secret as associated data). It is wrapped by a Keystore key that requires biometric or device credential via `BiometricPrompt` `CryptoObject`; StrongBox is used when present.
- The unwrapped data key lives in memory only and is wiped after the background timeout (default 5 min), on manual lock, and on process death.
- Secrets are deliberately not bound to their database row. Whoever can rewrite the app's database can also change the host and the known host key of a connection, so it would not stop them.
- "Always ask" identities and keys use a second data key and Keystore key, with a prompt for each use. The data key is never kept. A key that is attached to an "always ask" identity becomes "always ask" itself, or it could be used through another connection; it cannot be switched off while such an identity uses it. Logging in asks if either of the two does.
- Passwords and keys cross into Rust only at authentication and are zeroized there. No secrets in logs, backups or device transfers (`allowBackup=false`, data extraction rules), or screenshots (`FLAG_SECURE` on secret screens).
- Removing the device screen lock destroys Keystore keys. The app detects this and explains that secrets must be re-entered. Without a screen lock, secrets can be typed per connection but not saved.

### Identities and connections
- `Key`, `Identity` (username, password?, key?, always-ask), `Connection` (protocol, host, port, identity?, override username/password/key, snippets, background policy, copy permission, mosh options), `Snippet`, `KnownHost`.
- Each field resolves separately: connection override, then identity, then prompt. A connection works with no identity at all.

### Connecting
- A guided screen in the style of Termius covers the terminal until the shell is usable: Connect, Verify, Log in, and for mosh a fourth step. Each step asks at most one question at a time. Telnet has one step: its login happens in the terminal.
- If the server accepts both, the user picks password or key on the spot, also after a rejected attempt, and can add a key without losing the connection attempt.
- Answers can be saved with the connection. That happens only after a successful login, so a mistyped password never replaces anything. Saving a password is off by default, because it needs the vault.
- A failure names the step and the reason, and offers Try again and Edit connection. The log has every step, and never contains secrets.
- The terminal already exists underneath, so that the server gets the real window size from the start. Back or the cross cancels the attempt.

### Snippets
- A reusable library. Each connection has an ordered list, typed into the shell once output first settles after connect. They are also available from the session menu.
- They run again for a new shell (reconnect), never on a mosh resume or reattach.

### Mosh
- Bootstrap over SSH (`mosh-server new`), parse `MOSH CONNECT`, close SSH, continue over UDP.
- The vendored crate already has the protocol, screen state and local echo prediction. We add **IPv6, socket rebind, suspend/resume, and snapshot/restore**.
- **Pause:** when the app goes to background, stop all timers and traffic, close the socket, save a snapshot. **Resume:** new socket, immediate packet so the server learns the new address, repaint. Network changes in the foreground also rebind.
- **Snapshot:** session key, sequence number, SSP state numbers, unacknowledged input, and every screen state the server may still diff against. It is encrypted to an RSA-3072 public key, so it can be written while the vault is locked. The private key is sealed in the vault, so one unlock restores all sessions after an app kill.
- **Nonce safety (critical):** a snapshot is single-use. It is durably deleted *before* the first packet after resume, and the sequence number jumps forward as a second guard. A crash in the foreground therefore loses the session rather than risking AES-OCB nonce reuse.
- Limit to document: mosh only syncs the visible screen, so scrollback is limited, and a server-side timeout can still end a paused session. `mosh-server` also drops the bottom rows when the window gets smaller, as happens when the keyboard opens; the stock client has the same.

### Telnet
- ECHO, SGA, BINARY, TTYPE and NAWS negotiation. Clear "not encrypted" marker. Optional per-connection auto-login that answers the login and password prompts; off by default. It stops at the first shell prompt, so that a password prompt of a program in the shell gets nothing.
- Startup snippets wait for a line that looks like a shell prompt and then stays quiet. Typing a command into an unfinished login would be worse than not typing it.

### Background policy (SSH/telnet)
- Leaving a session inside the app with "ask" shows *Keep running / Disconnect*; going back once more means *Keep running*. Android does not allow a dialog when you press Home, so there the session stays alive and the notification offers *Disconnect*.
- *New connection* in the session menu leaves the session like Back does. Switching to another session never asks, because going back and forth is a reason to keep both, but it does disconnect if that is the policy.
- A `specialUse` foreground service runs only while an SSH/telnet session is open. Mosh never needs it. Publishing on Play requires justifying this service type.

### Local network permission
- The app targets SDK 37. From Android 17, reaching hosts on the local network needs the `ACCESS_LOCAL_NETWORK` runtime permission, also for sockets opened by native code.
- It is asked for only when needed: when a host resolves to a private, link-local or `.local` address. Internet hosts never trigger it.
- If it is refused, the connection error says why and links to the app's settings. Android reports a blocked TCP connection only as a timeout, so the explanation is already shown while connecting.

### Key bar
- Sits between terminal and keyboard: fixed keyboard toggle on the left, scrollable keys in the middle, fixed sessions button on the right.
- Default keys: Esc, Tab, Ctrl, Alt, `~`, arrows, PgUp, PgDn, Home, End. Ctrl/Alt: tap for the next key, double-tap to lock, also applied to the soft keyboard through termlib's `ModifierManager`.
- Long press opens a popup of alternates; slide and release to pick, like accented keys. Examples: `~` gives `` ` | \ / - _ ``, Esc gives F1–F12, Ctrl gives ^C ^D ^Z ^R. Keys without alternates (arrows) auto-repeat instead.
- An editor lets you add, remove, reorder and reset keys. A key is a label, an action (text, special key, modifier or combo) and a list of alternates.

### Home screen icons
- Pinned shortcuts. They start `ConnectActivity`, which is not exported: otherwise any app could make connections, which can run snippets. The main activity never takes a connection from an intent.
- Labels follow the connection's name. Deleting a connection disables its icon; only the user can remove it.

### Symbols
- Android's fonts lack some characters that terminal programs use (`⏵`, Powerline, legacy computing), and have others only as colour emoji (`⏸`). A 216 KB subset of Adwaita Mono, made by `tools/symbol-font.py`, covers them. Its cells are as wide as those of the system's monospace font.
- It is used for symbol ranges only, so text keeps the system font and its fast drawing path. Characters followed by the emoji selector, and symbols of two cells, stay emoji.

### Mouse
- termlib has no mouse support, but its bundled libvterm does. The patch exposes the mouse-mode property and calls `vterm_mouse_move` / `vterm_mouse_button`, so libvterm does the encoding (X10, SGR 1006 and others).
- When the remote app enables mouse mode: tap is click, a swipe with one or two fingers is the wheel (at the place where it began, along one axis), and holding still first is press/move/release. Physical mice get buttons, wheel and hover.
- A full-screen program that does not use the mouse, such as `less`, gets arrow keys for a swipe or the wheel: there is no local history to scroll.
- Pasted text loses its control characters, which could otherwise end a bracketed paste early. Links ask before they open and show their real target; only web links open.
- A toggle in the session menu returns touch to text selection while mouse mode is active.
- Files: `termlib/lib/src/main/cpp/Terminal.cpp`, `TerminalNative.kt`, `TerminalEmulator.kt`, and the gesture block in `Terminal.kt`.

## Milestones

All done, except for the checks on a real phone listed under Verification.

0. **Docs:** `README.md`, `docs/PLAN.md`, `git init`, licence and notices.
1. **Skeleton:** Gradle and Rust workspace, vendored termlib, UniFFI round trip on the emulator. Needs `rustup target add x86_64-linux-android` and `cargo install cargo-ndk`.
2. **SSH end to end:** password login, host-key trust, terminal, resize, session list.
3. **Vault, keys, identities:** storage, unlock, generate/import, overrides.
4. **Key bar and mouse.**
5. **Background policy, telnet, snippets.**
6. **Mosh:** connect, IPv6, rebind, pause/resume; then snapshot/restore.
7. **Hardening:** `cargo audit`, security review, accessibility, release build (R8, 16 KB pages).

Main risk: the mosh crate is young with few users, so it is treated as our own code and tested against the real server.

## Verification

Targets are local and already installed: OpenSSH 10.6 (supports `ssh-mldsa44-ed25519`), mosh-server 1.4.0, telnetd, and an Android 17 emulator with 16 KB pages (host reachable at `10.0.2.2`). sshd runs on a high port with its own throwaway config and keys.

- **Rust:** log in with every key type; import files made by `ssh-keygen` and read ours back with it; reject a changed host key; telnet negotiation; mosh against the real server with packet loss, rebind, and snapshot/restore in a new process. One test asserts that no nonce is ever sent twice across restore.
- **Kotlin (JVM):** override resolution, key bar config, gesture-to-mouse mapping, vault timeout.
- **Emulator, driven by adb:**
  - Vault: unlock with a simulated fingerprint, timeout relock, always-ask.
  - Mosh: background it, confirm with a packet capture that no traffic is sent, resume; repeat after `am kill`; repeat after a network change.
  - SSH: Home keeps it alive, notification disconnects.
  - Terminal: mouse in `vim`, `htop` and `tmux`; long-press popup; Ctrl with the soft keyboard.
- **Speed:** independent suites (Rust crates, Kotlin unit tests, lint) run in parallel. Emulator tests run one at a time, since they share a device.
- **On a real phone, by hand:** biometrics with StrongBox, real Wi-Fi to mobile roaming, and battery-saver behaviour.
