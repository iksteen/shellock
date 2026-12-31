//! Protocol core of shellock: SSH, mosh and telnet sessions plus SSH key handling.
//!
//! The API is deliberately synchronous. A [`session::Session`] runs on an internal
//! Tokio runtime; the app pulls events from it with a blocking `next_event` on a
//! thread of its own, so no native thread ever calls into the JVM.

mod check;
pub mod files;
pub mod hops;
mod install;
pub mod keys;
pub mod mosh;
pub mod session;
pub mod ssh;
mod startup;
pub mod telnet;

uniffi::setup_scaffolding!("shellock_core");
