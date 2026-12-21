//! Tries a route: reaches the host through its hops and, for SSH, logs in. Nothing is run there.

use crate::hops::{self, Hop};
use crate::session::{CloseReason, Ended, Events, Secrets, SessionEvent, ended};
use crate::ssh::{self, SshConfig};

/// Without `log_in`, as for telnet, only whether the host can be reached.
pub(crate) async fn run(
    config: SshConfig,
    secrets: Secrets,
    hops: Vec<Hop>,
    log_in: bool,
    events: Events,
) -> Ended {
    if log_in {
        match ssh::connect(&config, secrets, hops, None, &events).await {
            Ok(connection) => connection.disconnect().await,
            Err(reason) => return reason,
        }
    } else {
        let host_events = events.at_hop(hops.len());
        match hops::reach(hops, &config.host, config.port, &host_events).await {
            Ok(reached) => {
                drop(reached.stream);
                reached.chain.close().await;
            }
            Err(reason) => return reason,
        }
    }
    events.send(SessionEvent::Connected).await;
    ended(CloseReason::LocalClose, "")
}
