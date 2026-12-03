use std::{env, net::SocketAddr, path::PathBuf};

use anyhow::{Context, bail};

#[derive(Clone, Debug)]
pub struct Config {
    pub database_url: String,
    pub bind_addr: SocketAddr,
    pub jwt_secret: String,
    /// Root for blob storage (`blobs/`) and in-flight uploads (`tmp/`).
    pub data_dir: PathBuf,
    /// When false, registration is only allowed while no user exists yet.
    pub registration_open: bool,
    pub max_blob_bytes: u64,
    /// Fetch link metadata for items with a URL.
    pub link_enrichment: bool,
}

impl Config {
    pub fn from_env() -> anyhow::Result<Self> {
        let jwt_secret = env::var("JWT_SECRET").context("JWT_SECRET is required")?;
        if jwt_secret.len() < 32 {
            bail!("JWT_SECRET must be at least 32 bytes");
        }
        Ok(Self {
            database_url: env::var("DATABASE_URL").context("DATABASE_URL is required")?,
            bind_addr: var_or("BIND_ADDR", "0.0.0.0:8080")
                .parse()
                .context("BIND_ADDR")?,
            jwt_secret,
            data_dir: var_or("DATA_DIR", "./data").into(),
            registration_open: flag("REGISTRATION_OPEN", false)?,
            max_blob_bytes: var_or("MAX_BLOB_BYTES", "104857600")
                .parse()
                .context("MAX_BLOB_BYTES")?,
            link_enrichment: flag("LINK_ENRICHMENT", true)?,
        })
    }
}

fn var_or(key: &str, default: &str) -> String {
    env::var(key).unwrap_or_else(|_| default.to_owned())
}

fn flag(key: &str, default: bool) -> anyhow::Result<bool> {
    match env::var(key) {
        Err(_) => Ok(default),
        Ok(v) => match v.to_ascii_lowercase().as_str() {
            "1" | "true" | "yes" => Ok(true),
            "0" | "false" | "no" => Ok(false),
            _ => bail!("{key} must be true or false"),
        },
    }
}
