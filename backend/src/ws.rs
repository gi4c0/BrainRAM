//! Realtime nudge: an open client holds a WebSocket and receives the text
//! frame `changes` whenever something it can see changed; it then pulls.

use std::{collections::HashSet, sync::Arc};

use axum::{
    extract::{
        State,
        ws::{Message, WebSocket, WebSocketUpgrade},
    },
    response::Response,
};
use tokio::sync::broadcast::{self, error::RecvError};
use uuid::Uuid;

use crate::{SharedState, auth::AuthUser};

#[derive(Clone, Debug)]
pub struct Nudge {
    pub users: Arc<HashSet<Uuid>>,
    /// The device that made the change already knows about it.
    pub origin_device: Option<Uuid>,
}

pub struct Hub {
    tx: broadcast::Sender<Nudge>,
}

impl Default for Hub {
    fn default() -> Self {
        Self {
            tx: broadcast::channel(256).0,
        }
    }
}

impl Hub {
    pub fn send(&self, nudge: Nudge) {
        let _ = self.tx.send(nudge); // no subscribers is fine
    }
}

pub async fn connect(
    ws: WebSocketUpgrade,
    State(st): State<SharedState>,
    auth: AuthUser,
) -> Response {
    let rx = st.hub.tx.subscribe();
    ws.on_upgrade(move |socket| run(socket, rx, auth))
}

async fn run(mut socket: WebSocket, mut rx: broadcast::Receiver<Nudge>, auth: AuthUser) {
    loop {
        tokio::select! {
            nudge = rx.recv() => {
                let wanted = match nudge {
                    Ok(n) => n.users.contains(&auth.user_id) && n.origin_device != Some(auth.device_id),
                    Err(RecvError::Lagged(_)) => true, // missed some: pull to be safe
                    Err(RecvError::Closed) => break,
                };
                if wanted && socket.send(Message::Text("changes".into())).await.is_err() {
                    break;
                }
            }
            incoming = socket.recv() => match incoming {
                None | Some(Err(_)) | Some(Ok(Message::Close(_))) => break,
                Some(Ok(_)) => {} // pings are answered by axum; nothing else is expected
            }
        }
    }
}
