// Not a part of the vt100 crate: OSC 8 hyperlinks, see PATCH.md.

use std::collections::{BTreeMap, BTreeSet};
use std::sync::Arc;

use crate::term::BufWrite as _;

/// Longer addresses are not kept, as links.
pub const MAX_URI_BYTES: usize = 2048;
/// More links than this on one screen are not kept either.
const MAX_LINKS: usize = 256;

/// The addresses of the links on a screen, by the number that cells have.
///
/// A number keeps meaning the same address in every screen that is made from this one, so that
/// two such screens can be compared by their cells. Numbers are never used twice.
#[derive(Clone, Debug, Default)]
pub struct Links {
    last: u32,
    uris: Arc<BTreeMap<u32, Arc<str>>>,
}

impl Links {
    /// The address of a link, if `link` is one.
    pub fn uri(&self, link: u32) -> Option<&str> {
        self.uris.get(&link).map(|uri| &**uri)
    }

    /// The number for a link to `uri`, or 0 for none. When the table is full, it keeps only the
    /// links in `in_use`.
    pub fn intern(&mut self, uri: &str, in_use: impl FnOnce() -> BTreeSet<u32>) -> u32 {
        if uri.is_empty() || uri.len() > MAX_URI_BYTES || uri.chars().any(char::is_control) {
            return 0;
        }
        if let Some((link, _)) = self.uris.iter().find(|(_, known)| ***known == *uri) {
            return *link;
        }
        if self.uris.len() >= MAX_LINKS {
            let in_use = in_use();
            Arc::make_mut(&mut self.uris).retain(|link, _| in_use.contains(link));
            if self.uris.len() >= MAX_LINKS {
                return 0;
            }
        }
        let Some(link) = self.last.checked_add(1) else {
            return 0;
        };
        self.last = link;
        Arc::make_mut(&mut self.uris).insert(link, uri.into());
        link
    }

    /// Starts the link `link`, or ends the one that a terminal has.
    pub fn write(&self, link: u32, contents: &mut Vec<u8>) {
        Hyperlink(self.uri(link).unwrap_or_default()).write_buf(contents);
    }
}

/// OSC 8, which starts a link to its address, or ends a link if that is empty.
pub struct Hyperlink<'a>(pub &'a str);

impl crate::term::BufWrite for Hyperlink<'_> {
    fn write_buf(&self, buf: &mut Vec<u8>) {
        buf.extend_from_slice(b"\x1b]8;;");
        buf.extend_from_slice(self.0.as_bytes());
        buf.extend_from_slice(b"\x1b\\");
    }
}
