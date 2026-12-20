//! The shared library loaded by the Android app. All exported types live in
//! `shellock-core`; this crate only turns them into a `cdylib`.

shellock_core::uniffi_reexport_scaffolding!();
