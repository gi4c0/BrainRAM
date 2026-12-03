pub mod auth;
pub mod blobs;
pub mod config;
pub mod error;
pub mod hlc;
pub mod links;
pub mod sync;
pub mod ws;

use std::sync::Arc;

use axum::{
    Router,
    extract::DefaultBodyLimit,
    middleware,
    routing::{delete, get, post},
};
use sqlx::PgPool;
use tower_http::{limit::RequestBodyLimitLayer, trace::TraceLayer};

pub use config::Config;

pub struct AppState {
    pub db: PgPool,
    pub config: Config,
    pub keys: auth::Keys,
    pub clock: hlc::Clock,
    pub hub: ws::Hub,
}

pub type SharedState = Arc<AppState>;

impl AppState {
    pub fn new(db: PgPool, config: Config) -> SharedState {
        Arc::new(Self {
            keys: auth::Keys::new(&config.jwt_secret),
            db,
            config,
            clock: hlc::Clock::default(),
            hub: ws::Hub::default(),
        })
    }
}

pub static MIGRATOR: sqlx::migrate::Migrator = sqlx::migrate!();

pub fn router(st: SharedState) -> Router {
    let sync = Router::new()
        .route("/push", post(sync::push))
        .route("/pull", get(sync::pull))
        .route("/ws", get(ws::connect))
        .layer(middleware::from_fn(sync::require_protocol))
        .layer(DefaultBodyLimit::max(16 * 1024 * 1024));

    // Blob bodies are streamed; the layer caps them before the handler's own count.
    let blob_limit = usize::try_from(st.config.max_blob_bytes).unwrap_or(usize::MAX);
    let blobs = Router::new()
        .route(
            "/{hash}",
            get(blobs::get_blob)
                .head(blobs::head_blob)
                .put(blobs::put_blob),
        )
        .layer(RequestBodyLimitLayer::new(blob_limit));

    Router::new()
        .route("/health", get(|| async { "ok" }))
        .route("/auth/register", post(auth::register))
        .route("/auth/login", post(auth::login))
        .route("/auth/refresh", post(auth::refresh))
        .route("/auth/logout", post(auth::logout))
        .route("/me", get(auth::me))
        .route("/devices", get(auth::list_devices))
        .route("/devices/{id}", delete(auth::revoke_device))
        .route("/links/preview", get(links::preview))
        .nest("/sync", sync)
        .nest("/blobs", blobs)
        .layer(TraceLayer::new_for_http())
        .with_state(st)
}
