//! Link previews: title, site, image, reading time and a type for known domains.
//!
//! URLs come from users, so fetching refuses any host that resolves to a
//! non-public address, pins the connection to the checked addresses, and
//! re-checks every redirect hop.

use std::{
    net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr},
    time::Duration,
};

use anyhow::{Context, bail};
use axum::{Json, extract::Query};
use reqwest::{header, redirect::Policy};
use scraper::{Html, Selector};
use serde::{Deserialize, Serialize};
use url::{Host, Url};
use uuid::Uuid;

use crate::{
    SharedState,
    auth::AuthUser,
    error::{AppError, AppResult},
    sync::{
        self,
        schema::Entity,
        store::{is_null, str_of},
    },
};

const MAX_HTML_BYTES: usize = 2 * 1024 * 1024;
const MAX_REDIRECTS: usize = 5;
const WORDS_PER_MINUTE: usize = 230;

#[derive(Serialize, Default, Debug, PartialEq)]
pub struct LinkMeta {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub title: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub site: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub image: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub reading_min: Option<u32>,
    #[serde(rename = "type", skip_serializing_if = "Option::is_none")]
    pub kind: Option<&'static str>,
}

#[derive(Deserialize)]
pub struct PreviewQuery {
    pub url: String,
}

pub async fn preview(_auth: AuthUser, Query(q): Query<PreviewQuery>) -> AppResult<Json<LinkMeta>> {
    let url = Url::parse(&q.url).map_err(|_| AppError::BadRequest("invalid url".into()))?;
    Ok(Json(fetch_meta(url).await))
}

/// Fills `link_meta` on an item whose URL was just set.
pub async fn enrich_item(st: SharedState, item_id: Uuid) {
    let url: Option<String> =
        match sqlx::query_scalar("SELECT url FROM item WHERE id = $1 AND link_meta IS NULL")
            .bind(item_id)
            .fetch_optional(&st.db)
            .await
        {
            Ok(url) => url.flatten(),
            Err(e) => return tracing::warn!(error = ?e, "enrich lookup failed"),
        };
    let Some(url) = url else { return };
    let Ok(parsed) = Url::parse(&url) else { return };
    let meta = serde_json::to_value(fetch_meta(parsed).await).expect("serializable");
    // Skip if the URL changed or metadata appeared while we were fetching.
    let unchanged =
        |row: &sync::store::Row| str_of(row, "url") == Some(&url) && is_null(row, "link_meta");
    if let Err(e) = sync::server_write(
        &st,
        Entity::Item,
        item_id,
        vec![("link_meta", meta)],
        unchanged,
    )
    .await
    {
        tracing::warn!(error = ?e, "enrich write failed");
    }
}

/// Best effort: what can't be fetched falls back to what the URL itself says.
pub async fn fetch_meta(url: Url) -> LinkMeta {
    let mut meta = match fetch_html(url.clone()).await {
        Ok(Some((final_url, html))) => parse_html(&html, &final_url),
        Ok(None) => LinkMeta::default(),
        Err(e) => {
            tracing::debug!(%url, error = ?e, "link fetch failed");
            LinkMeta::default()
        }
    };
    let host = url.host_str().unwrap_or_default();
    if meta.site.is_none() && !host.is_empty() {
        meta.site = Some(host.trim_start_matches("www.").to_owned());
    }
    meta.kind = detect_type(host);
    meta
}

pub fn detect_type(host: &str) -> Option<&'static str> {
    let host = host.trim_start_matches("www.").trim_start_matches("m.");
    let is = |domain: &str| host == domain || host.ends_with(&format!(".{domain}"));
    if is("youtube.com") || is("youtu.be") {
        Some("video")
    } else if is("imdb.com") || is("letterboxd.com") || is("boxd.it") {
        Some("film")
    } else if is("goodreads.com") {
        Some("book")
    } else {
        None
    }
}

/// Fetches an HTML page; Ok(None) if the URL isn't HTML.
async fn fetch_html(mut url: Url) -> anyhow::Result<Option<(Url, String)>> {
    for _ in 0..=MAX_REDIRECTS {
        let client = pinned_client(&url).await?;
        let mut resp = client.get(url.clone()).send().await?;
        if resp.status().is_redirection() {
            let location = resp
                .headers()
                .get(header::LOCATION)
                .and_then(|v| v.to_str().ok())
                .context("redirect without location")?;
            url = url.join(location)?;
            continue;
        }
        if !resp.status().is_success() {
            bail!("status {}", resp.status());
        }
        let is_html = resp
            .headers()
            .get(header::CONTENT_TYPE)
            .and_then(|v| v.to_str().ok())
            .is_some_and(|ct| ct.contains("text/html") || ct.contains("application/xhtml"));
        if !is_html {
            return Ok(None);
        }
        let mut body = Vec::new();
        while let Some(chunk) = resp.chunk().await? {
            let room = MAX_HTML_BYTES - body.len();
            body.extend_from_slice(&chunk[..chunk.len().min(room)]);
            if body.len() >= MAX_HTML_BYTES {
                break;
            }
        }
        return Ok(Some((url, String::from_utf8_lossy(&body).into_owned())));
    }
    bail!("too many redirects")
}

/// A client that can only connect to the vetted public addresses of `url`'s host.
async fn pinned_client(url: &Url) -> anyhow::Result<reqwest::Client> {
    if !matches!(url.scheme(), "http" | "https") {
        bail!("unsupported scheme");
    }
    let port = url.port_or_known_default().context("no port")?;
    let builder = reqwest::Client::builder()
        .redirect(Policy::none())
        .timeout(Duration::from_secs(10))
        .user_agent("BrainRAM link preview");
    let addrs: Vec<SocketAddr> = match url.host().context("no host")? {
        Host::Ipv4(ip) => vec![SocketAddr::new(IpAddr::V4(ip), port)],
        Host::Ipv6(ip) => vec![SocketAddr::new(IpAddr::V6(ip), port)],
        Host::Domain(d) => tokio::net::lookup_host((d, port)).await?.collect(),
    };
    if addrs.is_empty() || !addrs.iter().all(|a| is_public(a.ip())) {
        bail!("host is not publicly routable");
    }
    Ok(match url.host() {
        Some(Host::Domain(d)) => builder.resolve_to_addrs(d, &addrs),
        _ => builder,
    }
    .build()?)
}

pub fn is_public(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => is_public_v4(v4),
        IpAddr::V6(v6) => match v6.to_ipv4_mapped() {
            Some(v4) => is_public_v4(v4),
            None => is_public_v6(v6),
        },
    }
}

fn is_public_v4(ip: Ipv4Addr) -> bool {
    let [a, b, c, _] = ip.octets();
    !(ip.is_private()
        || ip.is_loopback()
        || ip.is_link_local()
        || ip.is_broadcast()
        || ip.is_documentation()
        || ip.is_unspecified()
        || ip.is_multicast()
        || a == 0
        || (a == 100 && (64..128).contains(&b)) // CGNAT
        || (a == 192 && b == 0 && c == 0)
        || (a == 198 && (b == 18 || b == 19)) // benchmarking
        || a >= 240)
}

fn is_public_v6(ip: Ipv6Addr) -> bool {
    let s = ip.segments();
    !(ip.is_loopback()
        || ip.is_unspecified()
        || ip.is_multicast()
        || (s[0] & 0xfe00) == 0xfc00 // unique local
        || (s[0] & 0xffc0) == 0xfe80 // link local
        || (s[0] == 0x2001 && s[1] == 0x0db8) // documentation
        || (s[0] == 0x64 && s[1] == 0xff9b)) // NAT64 can reach internal v4
}

fn parse_html(html: &str, base: &Url) -> LinkMeta {
    let doc = Html::parse_document(html);
    let meta = |keys: &[&str]| -> Option<String> {
        keys.iter().find_map(|k| {
            let sel =
                Selector::parse(&format!(r#"meta[property="{k}"], meta[name="{k}"]"#)).ok()?;
            doc.select(&sel)
                .filter_map(|e| e.value().attr("content"))
                .map(|s| s.trim().to_owned())
                .find(|s| !s.is_empty())
        })
    };
    let title = meta(&["og:title", "twitter:title"]).or_else(|| {
        let sel = Selector::parse("title").ok()?;
        let t = doc.select(&sel).next()?.text().collect::<String>();
        Some(t.split_whitespace().collect::<Vec<_>>().join(" ")).filter(|t| !t.is_empty())
    });
    let image = meta(&["og:image", "og:image:url", "twitter:image"])
        .and_then(|src| base.join(&src).ok())
        .filter(|u| matches!(u.scheme(), "http" | "https"))
        .map(String::from);
    let words: usize = Selector::parse("p, li")
        .map(|sel| {
            doc.select(&sel)
                .map(|e| {
                    e.text()
                        .map(|t| t.split_whitespace().count())
                        .sum::<usize>()
                })
                .sum()
        })
        .unwrap_or(0);
    LinkMeta {
        title: title.map(|t| truncate(&t, 500)),
        site: meta(&["og:site_name"]).map(|s| truncate(&s, 200)),
        image,
        reading_min: (words >= 150).then(|| words.div_ceil(WORDS_PER_MINUTE) as u32),
        kind: None,
    }
}

fn truncate(s: &str, max: usize) -> String {
    s.chars().take(max).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn blocks_internal_addresses() {
        for ip in [
            "127.0.0.1",
            "10.1.2.3",
            "192.168.1.1",
            "169.254.169.254",
            "100.64.0.1",
            "0.0.0.0",
            "::1",
            "fd00::1",
            "fe80::1",
            "::ffff:127.0.0.1",
        ] {
            assert!(!is_public(ip.parse().unwrap()), "{ip}");
        }
        for ip in ["1.1.1.1", "93.184.216.34", "2606:4700:4700::1111"] {
            assert!(is_public(ip.parse().unwrap()), "{ip}");
        }
    }

    #[test]
    fn detects_types() {
        assert_eq!(detect_type("www.youtube.com"), Some("video"));
        assert_eq!(detect_type("m.imdb.com"), Some("film"));
        assert_eq!(detect_type("www.goodreads.com"), Some("book"));
        assert_eq!(detect_type("notyoutube.com"), None);
    }

    #[test]
    fn parses_open_graph() {
        let html = r#"<html><head><title>Fallback</title>
            <meta property="og:title" content="Dune: Part Two">
            <meta property="og:site_name" content="IMDb">
            <meta property="og:image" content="/poster.jpg"></head>
            <body><p>short</p></body></html>"#;
        let meta = parse_html(html, &Url::parse("https://www.imdb.com/title/x/").unwrap());
        assert_eq!(meta.title.as_deref(), Some("Dune: Part Two"));
        assert_eq!(meta.site.as_deref(), Some("IMDb"));
        assert_eq!(
            meta.image.as_deref(),
            Some("https://www.imdb.com/poster.jpg")
        );
        assert_eq!(meta.reading_min, None);
    }
}
