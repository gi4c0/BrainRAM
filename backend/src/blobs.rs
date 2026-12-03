//! Content-addressed blob store on the local filesystem.
//!
//! The attachment row syncs first; the blob is uploaded afterwards under its
//! SHA-256. A user may read or write a blob only if they can see an attachment
//! that references it, so hashes can't be used to probe other users' files.

use std::{io::Cursor, path::PathBuf};

use axum::{
    body::Body,
    extract::{Path, State},
    http::{HeaderValue, StatusCode, header},
    response::{IntoResponse, Response},
};
use futures_util::StreamExt;
use image::{ImageReader, Limits, codecs::jpeg::JpegEncoder};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use tokio::{fs, io::AsyncWriteExt};
use tokio_util::io::ReaderStream;
use uuid::Uuid;

use crate::{
    SharedState,
    auth::AuthUser,
    error::{AppError, AppResult},
    sync::{
        self,
        schema::{Entity, is_sha256_hex},
        store::is_null,
    },
};

const THUMB_MAX_SIDE: u32 = 512;
/// Image types served inline; anything else is a download, never rendered.
const INLINE_TYPES: [&str; 4] = ["image/jpeg", "image/png", "image/gif", "image/webp"];

pub fn blob_path(st: &SharedState, hash: &str) -> PathBuf {
    st.config.data_dir.join("blobs").join(&hash[..2]).join(hash)
}

/// The MIME type to serve the blob with, if `user` can see an attachment using it.
async fn accessible_mime(st: &SharedState, hash: &str, user: Uuid) -> AppResult<Option<String>> {
    Ok(sqlx::query_scalar(
        "SELECT CASE WHEN a.blob_hash = $1 THEN a.mime ELSE 'image/jpeg' END
         FROM attachment a
         JOIN item i ON i.id = a.item_id
         LEFT JOIN group_member m ON m.group_id = i.group_id AND m.user_id = $2
         WHERE (a.blob_hash = $1 OR a.thumb_hash = $1)
           AND ((i.group_id IS NULL AND i.creator_id = $2) OR m.user_id IS NOT NULL)
         LIMIT 1",
    )
    .bind(hash)
    .bind(user)
    .fetch_optional(&st.db)
    .await?)
}

async fn authorize(st: &SharedState, hash: &str, user: Uuid) -> AppResult<String> {
    if !is_sha256_hex(hash) {
        return Err(AppError::BadRequest(
            "blob id must be a lowercase sha256 hex digest".into(),
        ));
    }
    accessible_mime(st, hash, user)
        .await?
        .ok_or(AppError::NotFound)
}

pub async fn head_blob(
    State(st): State<SharedState>,
    auth: AuthUser,
    Path(hash): Path<String>,
) -> AppResult<StatusCode> {
    authorize(&st, &hash, auth.user_id).await?;
    match fs::try_exists(blob_path(&st, &hash)).await? {
        true => Ok(StatusCode::OK),
        false => Err(AppError::NotFound),
    }
}

pub async fn get_blob(
    State(st): State<SharedState>,
    auth: AuthUser,
    Path(hash): Path<String>,
) -> AppResult<Response> {
    let mime = authorize(&st, &hash, auth.user_id).await?;
    let file = match fs::File::open(blob_path(&st, &hash)).await {
        Ok(f) => f,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Err(AppError::NotFound),
        Err(e) => return Err(e.into()),
    };
    let len = file.metadata().await?.len();
    let inline = INLINE_TYPES.contains(&mime.as_str());
    let content_type = if inline {
        mime.as_str()
    } else {
        "application/octet-stream"
    };
    let mut resp = Body::from_stream(ReaderStream::new(file)).into_response();
    let h = resp.headers_mut();
    h.insert(
        header::CONTENT_TYPE,
        HeaderValue::from_str(content_type).map_err(anyhow::Error::from)?,
    );
    h.insert(header::CONTENT_LENGTH, len.into());
    h.insert(
        header::X_CONTENT_TYPE_OPTIONS,
        HeaderValue::from_static("nosniff"),
    );
    h.insert(
        header::CONTENT_SECURITY_POLICY,
        HeaderValue::from_static("sandbox"),
    );
    // Content-addressed: the bytes behind a hash never change.
    h.insert(
        header::CACHE_CONTROL,
        HeaderValue::from_static("private, max-age=31536000, immutable"),
    );
    if !inline {
        h.insert(
            header::CONTENT_DISPOSITION,
            HeaderValue::from_static("attachment"),
        );
    }
    Ok(resp)
}

/// Uploads a blob. Idempotent: 200 if it already exists, 201 when stored.
pub async fn put_blob(
    State(st): State<SharedState>,
    auth: AuthUser,
    Path(hash): Path<String>,
    body: Body,
) -> AppResult<StatusCode> {
    authorize(&st, &hash, auth.user_id).await?;
    let path = blob_path(&st, &hash);
    if fs::try_exists(&path).await? {
        tokio::spawn(make_thumbnail(st.clone(), hash));
        return Ok(StatusCode::OK);
    }

    let tmp_dir = st.config.data_dir.join("tmp");
    fs::create_dir_all(&tmp_dir).await?;
    let tmp = tmp_dir.join(Uuid::now_v7().to_string());
    let result = receive(&st, body, &tmp).await;
    let digest = match result {
        Ok(d) => d,
        Err(e) => {
            let _ = fs::remove_file(&tmp).await;
            return Err(e);
        }
    };
    if digest != hash {
        let _ = fs::remove_file(&tmp).await;
        return Err(AppError::BadRequest(
            "content does not match its sha256".into(),
        ));
    }
    fs::create_dir_all(path.parent().expect("blob dir")).await?;
    fs::rename(&tmp, &path).await?;
    tokio::spawn(make_thumbnail(st.clone(), hash));
    Ok(StatusCode::CREATED)
}

/// Streams the body to `tmp`, enforcing the size limit; returns its sha256 hex.
async fn receive(st: &SharedState, body: Body, tmp: &std::path::Path) -> AppResult<String> {
    let mut file = fs::File::create(tmp).await?;
    let mut hasher = Sha256::new();
    let mut size: u64 = 0;
    let mut stream = body.into_data_stream();
    while let Some(chunk) = stream.next().await {
        let chunk = chunk.map_err(|e| AppError::BadRequest(format!("upload interrupted: {e}")))?;
        size += chunk.len() as u64;
        if size > st.config.max_blob_bytes {
            return Err(AppError::PayloadTooLarge(format!(
                "blobs are limited to {} bytes",
                st.config.max_blob_bytes
            )));
        }
        hasher.update(&chunk);
        file.write_all(&chunk).await?;
    }
    file.sync_all().await?;
    Ok(hex::encode(hasher.finalize()))
}

/// Generates a JPEG thumbnail for an image blob and records it, with the
/// image's dimensions, on every attachment that references the blob.
pub async fn make_thumbnail(st: SharedState, hash: String) {
    if let Err(e) = try_make_thumbnail(&st, &hash).await {
        tracing::warn!(blob = %hash, error = ?e, "thumbnail failed");
    }
}

async fn try_make_thumbnail(st: &SharedState, hash: &str) -> anyhow::Result<()> {
    let pending: Vec<Uuid> = sqlx::query_scalar(
        "SELECT id FROM attachment
         WHERE blob_hash = $1 AND thumb_hash IS NULL AND mime LIKE 'image/%' AND deleted_at IS NULL",
    )
    .bind(hash)
    .fetch_all(&st.db)
    .await?;
    let path = blob_path(st, hash);
    if pending.is_empty() || !fs::try_exists(&path).await? {
        return Ok(()); // runs again once the blob is uploaded
    }

    let (jpeg, width, height) =
        tokio::task::spawn_blocking(move || render_thumbnail(&path)).await??;
    let thumb_hash = hex::encode(Sha256::digest(&jpeg));
    let thumb_path = blob_path(st, &thumb_hash);
    if !fs::try_exists(&thumb_path).await? {
        fs::create_dir_all(thumb_path.parent().expect("blob dir")).await?;
        let tmp = st
            .config
            .data_dir
            .join("tmp")
            .join(Uuid::now_v7().to_string());
        fs::create_dir_all(tmp.parent().expect("tmp dir")).await?;
        fs::write(&tmp, &jpeg).await?;
        fs::rename(&tmp, &thumb_path).await?;
    }

    for id in pending {
        let changes = vec![
            ("thumb_hash", Value::String(thumb_hash.clone())),
            ("width", json!(width)),
            ("height", json!(height)),
        ];
        sync::server_write(st, Entity::Attachment, id, changes, |row| {
            is_null(row, "thumb_hash")
        })
        .await?;
    }
    Ok(())
}

fn render_thumbnail(path: &std::path::Path) -> anyhow::Result<(Vec<u8>, u32, u32)> {
    let mut reader = ImageReader::open(path)?.with_guessed_format()?;
    let mut limits = Limits::default();
    limits.max_image_width = Some(20_000);
    limits.max_image_height = Some(20_000);
    limits.max_alloc = Some(512 * 1024 * 1024);
    reader.limits(limits);
    let img = reader.decode()?;
    let (width, height) = (img.width(), img.height());
    let thumb = img.thumbnail(THUMB_MAX_SIDE, THUMB_MAX_SIDE).to_rgb8();
    let mut out = Cursor::new(Vec::new());
    thumb.write_with_encoder(JpegEncoder::new_with_quality(&mut out, 80))?;
    Ok((out.into_inner(), width, height))
}
