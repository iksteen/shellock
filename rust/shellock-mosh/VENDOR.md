# Vendored: wandcs/mosh-client-rs
- Upstream: https://github.com/wandcs/mosh-client-rs, tag v0.1.4, commit 8a45c8e68aa586afa5bebc241fad6d8d80259536
- Licence: MIT OR Apache-2.0
## Local changes
- IPv6 servers (`Bootstrap` takes any IP address; sockets bind to the matching family).
- `Session::suspend`, `resume`, `rebind` and `restore`, with `session/snapshot.rs`. Screen, history and
  synchronization state derive serde traits for this.
- Rebinds by itself after 10 s without contact, and treats `ConnectionAborted` as recoverable.
- `Session::move_to` continues at another address of the server, and falls back to the old one.
- Accepts packets from any address, as stock mosh does, because a server that listens on all addresses
  may answer from another one. Authentication and replay protection are unchanged.
- `SessionExit::CloseTimedOut` tells a close without an answer apart from a confirmed one.
- Terminal sequences that the screen does not model no longer end the session; they are ignored
  (upstream rejects, among others, invalid OSC 52 and long combining sequences).
- `terminal/clusters.rs` paints characters that a terminal may draw wider or narrower than mosh does
  (flags, emoji with a selector or skin tone, and so on) by themselves, so that they do not move other text.
- After a resize, repaints the whole screen at the size of the terminal. The server may still have the old
  size, and sends nothing if the size soon changes back.
- Passes requests to set the clipboard (OSC 52) on, once each, unless mosh-server cut them off.
