//! Email + password accounts, one device row per sign-in, short-lived access
//! JWTs and rotating per-device refresh tokens.

use std::sync::LazyLock;

use argon2::{
    Argon2,
    password_hash::{PasswordHasher, PasswordVerifier},
};
use axum::{
    Json,
    extract::{FromRequestParts, Path, State},
    http::{StatusCode, header, request::Parts},
};
use chrono::{DateTime, Duration, Utc};
use jsonwebtoken::{Algorithm, DecodingKey, EncodingKey, Header, Validation};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use sqlx::PgConnection;
use uuid::Uuid;

use crate::{
    SharedState,
    error::{AppError, AppResult},
};

const ACCESS_TTL: Duration = Duration::minutes(15);
/// A device that hasn't refreshed for this long must sign in again.
const REFRESH_IDLE_TTL: Duration = Duration::days(90);
/// A refresh token that was just rotated stays usable this long, so a client
/// that lost the rotation response can retry instead of being signed out.
const ROTATION_GRACE: Duration = Duration::minutes(2);
const REGISTRATION_LOCK: i64 = 0x4252_0001;

pub struct Keys {
    enc: EncodingKey,
    dec: DecodingKey,
}

impl Keys {
    pub fn new(secret: &str) -> Self {
        Self {
            enc: EncodingKey::from_secret(secret.as_bytes()),
            dec: DecodingKey::from_secret(secret.as_bytes()),
        }
    }
}

#[derive(Serialize, Deserialize)]
struct Claims {
    sub: Uuid,
    did: Uuid,
    iat: i64,
    exp: i64,
}

/// An authenticated request: a valid access token for a device that is not revoked.
#[derive(Clone, Copy, Debug)]
pub struct AuthUser {
    pub user_id: Uuid,
    pub device_id: Uuid,
}

impl FromRequestParts<SharedState> for AuthUser {
    type Rejection = AppError;

    async fn from_request_parts(parts: &mut Parts, st: &SharedState) -> Result<Self, AppError> {
        let token = parts
            .headers
            .get(header::AUTHORIZATION)
            .and_then(|v| v.to_str().ok())
            .and_then(|v| v.strip_prefix("Bearer "))
            .ok_or(AppError::Unauthorized)?;
        let claims =
            jsonwebtoken::decode::<Claims>(token, &st.keys.dec, &Validation::new(Algorithm::HS256))
                .map_err(|_| AppError::Unauthorized)?
                .claims;
        let active: bool = sqlx::query_scalar(
            "SELECT EXISTS(SELECT 1 FROM device WHERE id = $1 AND user_id = $2 AND revoked_at IS NULL)",
        )
        .bind(claims.did)
        .bind(claims.sub)
        .fetch_one(&st.db)
        .await?;
        if !active {
            return Err(AppError::Unauthorized);
        }
        Ok(Self {
            user_id: claims.sub,
            device_id: claims.did,
        })
    }
}

#[derive(Deserialize)]
pub struct RegisterRequest {
    pub email: String,
    pub password: String,
    pub display_name: String,
    pub device_name: String,
}

#[derive(Deserialize)]
pub struct LoginRequest {
    pub email: String,
    pub password: String,
    pub device_name: String,
}

#[derive(Deserialize)]
pub struct RefreshRequest {
    pub refresh_token: String,
}

#[derive(Serialize)]
pub struct TokenResponse {
    pub access_token: String,
    pub access_expires_in: i64,
    pub refresh_token: String,
    pub user_id: Uuid,
    pub device_id: Uuid,
}

#[derive(Serialize)]
pub struct Me {
    pub id: Uuid,
    pub email: String,
    pub display_name: String,
}

#[derive(Serialize, sqlx::FromRow)]
pub struct DeviceInfo {
    pub id: Uuid,
    pub name: String,
    pub created_at: DateTime<Utc>,
    pub last_seen_at: DateTime<Utc>,
    #[sqlx(skip)]
    pub current: bool,
}

pub async fn register(
    State(st): State<SharedState>,
    Json(req): Json<RegisterRequest>,
) -> AppResult<(StatusCode, Json<TokenResponse>)> {
    let email = normalize_email(&req.email)?;
    let display_name = req.display_name.trim().to_owned();
    if display_name.is_empty() || display_name.chars().count() > 100 {
        return Err(AppError::BadRequest(
            "display_name must be 1-100 characters".into(),
        ));
    }
    let device_name = device_name(&req.device_name)?;
    check_password_rules(&req.password)?;
    let hash = hash_password(req.password).await?;

    let mut tx = st.db.begin().await?;
    sqlx::query("SELECT pg_advisory_xact_lock($1)")
        .bind(REGISTRATION_LOCK)
        .execute(&mut *tx)
        .await?;
    if !st.config.registration_open {
        let any_user: bool = sqlx::query_scalar("SELECT EXISTS(SELECT 1 FROM app_user)")
            .fetch_one(&mut *tx)
            .await?;
        if any_user {
            return Err(AppError::Forbidden);
        }
    }
    let user_id = Uuid::now_v7();
    let inserted = sqlx::query(
        "INSERT INTO app_user (id, email, display_name, password_hash, created_at)
         VALUES ($1, $2, $3, $4, now()) ON CONFLICT (email) DO NOTHING",
    )
    .bind(user_id)
    .bind(&email)
    .bind(&display_name)
    .bind(&hash)
    .execute(&mut *tx)
    .await?
    .rows_affected();
    if inserted == 0 {
        return Err(AppError::Conflict("email already registered".into()));
    }
    let tokens = create_device(&mut tx, &st, user_id, &device_name).await?;
    tx.commit().await?;
    Ok((StatusCode::CREATED, Json(tokens)))
}

pub async fn login(
    State(st): State<SharedState>,
    Json(req): Json<LoginRequest>,
) -> AppResult<Json<TokenResponse>> {
    let email = req.email.trim().to_lowercase();
    let device_name = device_name(&req.device_name)?;
    let user: Option<(Uuid, String)> =
        sqlx::query_as("SELECT id, password_hash FROM app_user WHERE email = $1")
            .bind(&email)
            .fetch_optional(&st.db)
            .await?;
    // Verify against a dummy hash for unknown emails so timing doesn't reveal accounts.
    let (user_id, hash) = match user {
        Some((id, hash)) => (Some(id), hash),
        None => (None, DUMMY_HASH.clone()),
    };
    let ok = verify_password(req.password, hash).await?;
    let user_id = user_id.filter(|_| ok).ok_or(AppError::Unauthorized)?;

    let mut tx = st.db.begin().await?;
    let tokens = create_device(&mut tx, &st, user_id, &device_name).await?;
    tx.commit().await?;
    Ok(Json(tokens))
}

pub async fn refresh(
    State(st): State<SharedState>,
    Json(req): Json<RefreshRequest>,
) -> AppResult<Json<TokenResponse>> {
    let presented = sha256(req.refresh_token.as_bytes());
    let mut tx = st.db.begin().await?;
    let current: Option<(Uuid, Uuid, DateTime<Utc>)> = sqlx::query_as(
        "SELECT id, user_id, last_seen_at FROM device
         WHERE refresh_hash = $1 AND revoked_at IS NULL FOR UPDATE",
    )
    .bind(&presented)
    .fetch_optional(&mut *tx)
    .await?;

    let (device_id, user_id) = match current {
        Some((id, user, last_seen)) if Utc::now() - last_seen < REFRESH_IDLE_TTL => (id, user),
        Some(_) => return Err(AppError::Unauthorized),
        None => {
            let previous: Option<(Uuid, Uuid, DateTime<Utc>)> = sqlx::query_as(
                "SELECT id, user_id, rotated_at FROM device
                 WHERE prev_refresh_hash = $1 AND revoked_at IS NULL FOR UPDATE",
            )
            .bind(&presented)
            .fetch_optional(&mut *tx)
            .await?;
            match previous {
                Some((id, user, rotated_at)) if Utc::now() - rotated_at < ROTATION_GRACE => {
                    (id, user)
                }
                Some((id, ..)) => {
                    // An old token came back after the grace window: treat it as stolen.
                    sqlx::query("UPDATE device SET revoked_at = now() WHERE id = $1")
                        .bind(id)
                        .execute(&mut *tx)
                        .await?;
                    tx.commit().await?;
                    tracing::warn!(device = %id, "refresh token reuse, device revoked");
                    return Err(AppError::Unauthorized);
                }
                None => return Err(AppError::Unauthorized),
            }
        }
    };

    let refresh_token = new_refresh_token();
    sqlx::query(
        "UPDATE device SET prev_refresh_hash = refresh_hash, refresh_hash = $2,
                rotated_at = now(), last_seen_at = now()
         WHERE id = $1",
    )
    .bind(device_id)
    .bind(sha256(refresh_token.as_bytes()))
    .execute(&mut *tx)
    .await?;
    tx.commit().await?;
    Ok(Json(issue(&st, user_id, device_id, refresh_token)?))
}

pub async fn logout(State(st): State<SharedState>, auth: AuthUser) -> AppResult<StatusCode> {
    revoke(&st, auth.user_id, auth.device_id).await
}

pub async fn me(State(st): State<SharedState>, auth: AuthUser) -> AppResult<Json<Me>> {
    let (email, display_name): (String, String) =
        sqlx::query_as("SELECT email, display_name FROM app_user WHERE id = $1")
            .bind(auth.user_id)
            .fetch_one(&st.db)
            .await?;
    Ok(Json(Me {
        id: auth.user_id,
        email,
        display_name,
    }))
}

pub async fn list_devices(
    State(st): State<SharedState>,
    auth: AuthUser,
) -> AppResult<Json<Vec<DeviceInfo>>> {
    let mut devices: Vec<DeviceInfo> = sqlx::query_as(
        "SELECT id, name, created_at, last_seen_at FROM device
         WHERE user_id = $1 AND revoked_at IS NULL ORDER BY created_at",
    )
    .bind(auth.user_id)
    .fetch_all(&st.db)
    .await?;
    for d in &mut devices {
        d.current = d.id == auth.device_id;
    }
    Ok(Json(devices))
}

pub async fn revoke_device(
    State(st): State<SharedState>,
    auth: AuthUser,
    Path(device_id): Path<Uuid>,
) -> AppResult<StatusCode> {
    revoke(&st, auth.user_id, device_id).await
}

async fn revoke(st: &SharedState, user_id: Uuid, device_id: Uuid) -> AppResult<StatusCode> {
    let n = sqlx::query(
        "UPDATE device SET revoked_at = now() WHERE id = $1 AND user_id = $2 AND revoked_at IS NULL",
    )
    .bind(device_id)
    .bind(user_id)
    .execute(&st.db)
    .await?
    .rows_affected();
    if n == 0 {
        return Err(AppError::NotFound);
    }
    Ok(StatusCode::NO_CONTENT)
}

async fn create_device(
    conn: &mut PgConnection,
    st: &SharedState,
    user_id: Uuid,
    name: &str,
) -> AppResult<TokenResponse> {
    let device_id = Uuid::now_v7();
    let refresh_token = new_refresh_token();
    sqlx::query(
        "INSERT INTO device (id, user_id, name, refresh_hash, rotated_at, created_at, last_seen_at)
         VALUES ($1, $2, $3, $4, now(), now(), now())",
    )
    .bind(device_id)
    .bind(user_id)
    .bind(name)
    .bind(sha256(refresh_token.as_bytes()))
    .execute(conn)
    .await?;
    issue(st, user_id, device_id, refresh_token)
}

fn issue(
    st: &SharedState,
    user_id: Uuid,
    device_id: Uuid,
    refresh_token: String,
) -> AppResult<TokenResponse> {
    let now = Utc::now();
    let claims = Claims {
        sub: user_id,
        did: device_id,
        iat: now.timestamp(),
        exp: (now + ACCESS_TTL).timestamp(),
    };
    let access_token = jsonwebtoken::encode(&Header::new(Algorithm::HS256), &claims, &st.keys.enc)
        .map_err(|e| AppError::Internal(e.into()))?;
    Ok(TokenResponse {
        access_token,
        access_expires_in: ACCESS_TTL.num_seconds(),
        refresh_token,
        user_id,
        device_id,
    })
}

fn new_refresh_token() -> String {
    hex::encode(rand::random::<[u8; 32]>())
}

fn sha256(bytes: &[u8]) -> Vec<u8> {
    Sha256::digest(bytes).to_vec()
}

fn normalize_email(email: &str) -> AppResult<String> {
    let email = email.trim().to_lowercase();
    let valid = email.len() <= 254
        && email
            .split_once('@')
            .is_some_and(|(local, domain)| !local.is_empty() && domain.contains('.'));
    if !valid {
        return Err(AppError::BadRequest("invalid email".into()));
    }
    Ok(email)
}

fn device_name(name: &str) -> AppResult<String> {
    let name = name.trim();
    if name.is_empty() || name.chars().count() > 100 {
        return Err(AppError::BadRequest(
            "device_name must be 1-100 characters".into(),
        ));
    }
    Ok(name.to_owned())
}

fn check_password_rules(password: &str) -> AppResult<()> {
    let n = password.chars().count();
    if !(8..=1024).contains(&n) {
        return Err(AppError::BadRequest(
            "password must be 8-1024 characters".into(),
        ));
    }
    Ok(())
}

static DUMMY_HASH: LazyLock<String> = LazyLock::new(|| {
    Argon2::default()
        .hash_password(b"dummy password for timing")
        .expect("argon2 dummy hash")
        .to_string()
});

async fn hash_password(password: String) -> AppResult<String> {
    tokio::task::spawn_blocking(move || {
        Argon2::default()
            .hash_password(password.as_bytes())
            .map(|h| h.to_string())
            .map_err(|e| anyhow::anyhow!("hash password: {e}"))
    })
    .await
    .map_err(|e| AppError::Internal(e.into()))?
    .map_err(AppError::Internal)
}

async fn verify_password(password: String, hash: String) -> AppResult<bool> {
    tokio::task::spawn_blocking(move || {
        Argon2::default()
            .verify_password(password.as_bytes(), hash.as_str())
            .is_ok()
    })
    .await
    .map_err(|e| AppError::Internal(e.into()))
}
