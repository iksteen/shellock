# Vendored: wandcs/mosh-client-rs
- Upstream: https://github.com/wandcs/mosh-client-rs, tag v0.1.4, commit 8a45c8e68aa586afa5bebc241fad6d8d80259536
- Licence: MIT OR Apache-2.0
## Local changes
- IPv6 servers (`Bootstrap` takes any IP address; sockets bind to the matching family).
- `Session::suspend`, `resume`, `rebind` and `restore`, with `session/snapshot.rs`. Screen, history and
  synchronization state derive serde traits for this.
- Rebinds by itself after 10 s without contact, and treats `ConnectionAborted` as recoverable.
- Terminal sequences that the screen does not model no longer end the session; they are ignored
  (upstream rejects, among others, invalid OSC 52 and long combining sequences).
- Passes requests to set the clipboard (OSC 52) on, once each, unless mosh-server cut them off.
