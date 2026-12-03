//! End-to-end tests through the router against a fresh database per test.
//! Needs DATABASE_URL pointing at a Postgres server where the user may create databases.

use axum::{
    Router,
    body::Body,
    http::{Method, Request, StatusCode},
};
use brainram_server::{AppState, Config, router};
use http_body_util::BodyExt;
use serde_json::{Value, json};
use sqlx::PgPool;
use tower::ServiceExt;
use uuid::Uuid;

fn app(db: PgPool, registration_open: bool) -> Router {
    let config = Config {
        database_url: String::new(),
        bind_addr: "127.0.0.1:0".parse().unwrap(),
        jwt_secret: "test-secret-test-secret-test-secret".into(),
        data_dir: std::env::temp_dir().join(format!("brainram-test-{}", Uuid::now_v7())),
        registration_open,
        max_blob_bytes: 1024 * 1024,
        link_enrichment: false,
    };
    router(AppState::new(db, config))
}

async fn call(
    app: &Router,
    method: Method,
    uri: &str,
    token: Option<&str>,
    body: Option<Value>,
) -> (StatusCode, Value) {
    let mut req = Request::builder()
        .method(method)
        .uri(uri)
        .header("x-brainram-protocol", "1");
    if let Some(t) = token {
        req = req.header("authorization", format!("Bearer {t}"));
    }
    let req = match body {
        Some(b) => req
            .header("content-type", "application/json")
            .body(Body::from(b.to_string())),
        None => req.body(Body::empty()),
    }
    .unwrap();
    let resp = app.clone().oneshot(req).await.unwrap();
    let status = resp.status();
    let bytes = resp.into_body().collect().await.unwrap().to_bytes();
    (
        status,
        serde_json::from_slice(&bytes).unwrap_or(Value::Null),
    )
}

/// One signed-in device with its own HLC counter.
struct Device {
    app: Router,
    token: String,
    user: Uuid,
    id: Uuid,
    tick: std::cell::Cell<u32>,
}

impl Device {
    async fn register(app: &Router, email: &str) -> Self {
        let body = json!({"email": email, "password": "correct horse", "display_name": email, "device_name": "phone"});
        let (status, v) = call(app, Method::POST, "/auth/register", None, Some(body)).await;
        assert_eq!(status, StatusCode::CREATED, "{v}");
        Self::from_tokens(app, &v)
    }

    async fn login(app: &Router, email: &str) -> Self {
        let body = json!({"email": email, "password": "correct horse", "device_name": "tablet"});
        let (status, v) = call(app, Method::POST, "/auth/login", None, Some(body)).await;
        assert_eq!(status, StatusCode::OK, "{v}");
        Self::from_tokens(app, &v)
    }

    fn from_tokens(app: &Router, v: &Value) -> Self {
        Self {
            app: app.clone(),
            token: v["access_token"].as_str().unwrap().into(),
            user: v["user_id"].as_str().unwrap().parse().unwrap(),
            id: v["device_id"].as_str().unwrap().parse().unwrap(),
            tick: Default::default(),
        }
    }

    /// HLCs at a fixed recent wall time; `wall_offset` lets tests order writes across devices.
    fn hlc(&self, wall_offset: u64) -> String {
        self.tick.set(self.tick.get() + 1);
        let wall = 1_790_000_000_000 + wall_offset;
        format!("{wall:015}-{:05}-{}", self.tick.get(), self.id)
    }

    fn op(&self, entity: &str, id: Uuid, fields: Value, wall_offset: u64) -> Value {
        let hlc = self.hlc(wall_offset);
        let fields: serde_json::Map<String, Value> = fields
            .as_object()
            .unwrap()
            .iter()
            .map(|(k, v)| (k.clone(), json!({"value": v, "hlc": hlc})))
            .collect();
        json!({"op_id": Uuid::now_v7(), "entity": entity, "id": id, "fields": fields})
    }

    async fn push(&self, ops: Vec<Value>) -> Value {
        let (status, v) = call(
            &self.app,
            Method::POST,
            "/sync/push",
            Some(&self.token),
            Some(json!({"ops": ops})),
        )
        .await;
        assert_eq!(status, StatusCode::OK, "{v}");
        v
    }

    async fn pull_all(&self) -> Vec<Value> {
        let (status, v) = call(
            &self.app,
            Method::GET,
            "/sync/pull?cursor=0",
            Some(&self.token),
            None,
        )
        .await;
        assert_eq!(status, StatusCode::OK, "{v}");
        v["changes"].as_array().unwrap().clone()
    }
}

fn new_item(group: Option<Uuid>, text: &str) -> Value {
    json!({
        "group_id": group, "kind": "text", "text": text, "sort_key": "a0",
        "created_at": "2026-12-03T10:00:00Z", "updated_at": "2026-12-03T10:00:00Z"
    })
}

fn new_group(name: &str) -> Value {
    json!({"name": name, "sort_key": "a0", "created_at": "2026-12-03T10:00:00Z"})
}

fn find(changes: &[Value], id: Uuid) -> &Value {
    changes
        .iter()
        .find(|c| c["id"] == id.to_string())
        .expect("change for id")
}

#[sqlx::test(migrator = "brainram_server::MIGRATOR")]
async fn auth_flow(db: PgPool) {
    let app = app(db, false);
    let dev = Device::register(&app, "a@example.com").await;

    let (status, me) = call(&app, Method::GET, "/me", Some(&dev.token), None).await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(me["email"], "a@example.com");

    // Registration closes once the first user exists.
    let body = json!({"email": "b@example.com", "password": "correct horse", "display_name": "B", "device_name": "x"});
    assert_eq!(
        call(&app, Method::POST, "/auth/register", None, Some(body))
            .await
            .0,
        StatusCode::FORBIDDEN
    );

    let bad = json!({"email": "a@example.com", "password": "wrong password", "device_name": "x"});
    assert_eq!(
        call(&app, Method::POST, "/auth/login", None, Some(bad))
            .await
            .0,
        StatusCode::UNAUTHORIZED
    );

    let body = json!({"email": "a@example.com", "password": "correct horse", "device_name": "x"});
    let (_, tokens) = call(&app, Method::POST, "/auth/login", None, Some(body)).await;
    let first = tokens["refresh_token"].clone();
    let (status, rotated) = call(
        &app,
        Method::POST,
        "/auth/refresh",
        None,
        Some(json!({"refresh_token": first})),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    assert_ne!(rotated["refresh_token"], first);
    // The previous token still works inside the grace window (lost response retry).
    let (status, _) = call(
        &app,
        Method::POST,
        "/auth/refresh",
        None,
        Some(json!({"refresh_token": first})),
    )
    .await;
    assert_eq!(status, StatusCode::OK);

    // Revoking a device locks out its access token at once.
    let (status, _) = call(&app, Method::POST, "/auth/logout", Some(&dev.token), None).await;
    assert_eq!(status, StatusCode::NO_CONTENT);
    assert_eq!(
        call(&app, Method::GET, "/me", Some(&dev.token), None)
            .await
            .0,
        StatusCode::UNAUTHORIZED
    );
}

#[sqlx::test(migrator = "brainram_server::MIGRATOR")]
async fn protocol_version_is_required(db: PgPool) {
    let app = app(db, true);
    let dev = Device::register(&app, "a@example.com").await;
    let req = |version: Option<&str>| {
        let mut r =
            Request::get("/sync/pull").header("authorization", format!("Bearer {}", dev.token));
        if let Some(v) = version {
            r = r.header("x-brainram-protocol", v);
        }
        r.body(Body::empty()).unwrap()
    };
    assert_eq!(
        app.clone().oneshot(req(None)).await.unwrap().status(),
        StatusCode::BAD_REQUEST
    );
    assert_eq!(
        app.clone().oneshot(req(Some("0"))).await.unwrap().status(),
        StatusCode::UPGRADE_REQUIRED
    );
    assert_eq!(
        app.clone().oneshot(req(Some("1"))).await.unwrap().status(),
        StatusCode::OK
    );
}

#[sqlx::test(migrator = "brainram_server::MIGRATOR")]
async fn push_then_pull_on_another_device(db: PgPool) {
    let app = app(db, true);
    let phone = Device::register(&app, "a@example.com").await;
    let tablet = Device::login(&app, "a@example.com").await;

    let (group, item, sub) = (Uuid::now_v7(), Uuid::now_v7(), Uuid::now_v7());
    let ops = vec![
        phone.op("group", group, new_group("Recipes"), 0),
        phone.op("item", item, new_item(Some(group), "Pasta"), 0),
        phone.op(
            "sub_item",
            sub,
            json!({"item_id": item, "text": "tomatoes", "sort_key": "a0"}),
            0,
        ),
    ];
    let resp = phone.push(ops).await;
    assert_eq!(resp["accepted"].as_array().unwrap().len(), 3, "{resp}");

    let (_, page) = call(
        &app,
        Method::GET,
        "/sync/pull?cursor=0",
        Some(&tablet.token),
        None,
    )
    .await;
    let changes = page["changes"].as_array().unwrap();
    let kinds: Vec<&str> = changes
        .iter()
        .map(|c| c["entity"].as_str().unwrap())
        .collect();
    assert_eq!(kinds, ["group", "item", "sub_item"]);
    let it = &find(changes, item)["data"];
    assert_eq!(it["text"], "Pasta");
    assert_eq!(it["creator_id"], phone.user.to_string());
    assert!(it["field_hlc"]["text"].is_string());
    assert_eq!(find(changes, group)["data"]["name_norm"], "recipes");

    // Nothing new past the returned cursor.
    let uri = format!("/sync/pull?cursor={}", page["cursor"]);
    let (_, next) = call(&app, Method::GET, &uri, Some(&tablet.token), None).await;
    assert!(next["changes"].as_array().unwrap().is_empty());
    assert_eq!(next["has_more"], false);
}

#[sqlx::test(migrator = "brainram_server::MIGRATOR")]
async fn last_writer_wins_per_field_and_retries_are_idempotent(db: PgPool) {
    let app = app(db, true);
    let phone = Device::register(&app, "a@example.com").await;
    let tablet = Device::login(&app, "a@example.com").await;
    let item = Uuid::now_v7();
    phone
        .push(vec![phone.op("item", item, new_item(None, "draft"), 0)])
        .await;

    // Tablet edits text later; phone's older offline edit of text loses,
    // but its edit of a different field still lands.
    tablet
        .push(vec![tablet.op(
            "item",
            item,
            json!({"text": "newer"}),
            2000,
        )])
        .await;
    let late = phone.op("item", item, json!({"text": "older", "priority": 2}), 1000);
    phone.push(vec![late.clone()]).await;
    let retry = phone.push(vec![late]).await;
    assert_eq!(retry["accepted"].as_array().unwrap().len(), 1);

    let changes = tablet.pull_all().await;
    let data = &find(&changes, item)["data"];
    assert_eq!(data["text"], "newer");
    assert_eq!(data["priority"], 2);
}

#[sqlx::test(migrator = "brainram_server::MIGRATOR")]
async fn rejects_bad_ops_without_failing_the_batch(db: PgPool) {
    let app = app(db, true);
    let dev = Device::register(&app, "a@example.com").await;
    let good = dev.op("item", Uuid::now_v7(), new_item(None, "ok"), 0);
    let bad_value = dev.op("item", Uuid::now_v7(), json!({"priority": 9}), 0);
    let orphan = dev.op(
        "sub_item",
        Uuid::now_v7(),
        json!({"item_id": Uuid::now_v7(), "text": "x", "sort_key": "a0"}),
        0,
    );
    let missing_required = dev.op("item", Uuid::now_v7(), json!({"text": "no kind"}), 0);
    let mut skewed = dev.op("item", Uuid::now_v7(), new_item(None, "future"), 0);
    let future = format!(
        "{:015}-00001-{}",
        brainram_server::hlc::now_ms() + 2 * 3_600_000,
        dev.id
    );
    for f in skewed["fields"].as_object_mut().unwrap().values_mut() {
        f["hlc"] = json!(future);
    }

    let resp = dev
        .push(vec![
            good.clone(),
            bad_value,
            orphan,
            missing_required,
            skewed,
        ])
        .await;
    assert_eq!(resp["accepted"], json!([good["op_id"]]));
    let reasons: Vec<&str> = resp["rejected"]
        .as_array()
        .unwrap()
        .iter()
        .map(|r| r["reason"].as_str().unwrap())
        .collect();
    assert_eq!(
        reasons,
        ["invalid", "parent_missing", "invalid", "clock_skew"]
    );
}

#[sqlx::test(migrator = "brainram_server::MIGRATOR")]
async fn inbox_is_private(db: PgPool) {
    let app = app(db, true);
    let alice = Device::register(&app, "a@example.com").await;
    let bob = Device::register(&app, "b@example.com").await;
    let item = Uuid::now_v7();
    alice
        .push(vec![alice.op("item", item, new_item(None, "secret"), 0)])
        .await;

    let resp = bob
        .push(vec![bob.op("item", item, json!({"text": "pwned"}), 5000)])
        .await;
    assert_eq!(resp["rejected"][0]["reason"], "forbidden");
    assert!(bob.pull_all().await.is_empty());
}

#[sqlx::test(migrator = "brainram_server::MIGRATOR")]
async fn duplicate_groups_created_offline_merge(db: PgPool) {
    let app = app(db, true);
    let phone = Device::register(&app, "a@example.com").await;
    let tablet = Device::login(&app, "a@example.com").await;
    let (first, second, item) = (Uuid::now_v7(), Uuid::now_v7(), Uuid::now_v7());

    phone
        .push(vec![phone.op("group", first, new_group("Films"), 0)])
        .await;
    let resp = tablet
        .push(vec![
            tablet.op("group", second, new_group(" films "), 0),
            tablet.op("item", item, new_item(Some(second), "Dune"), 0),
        ])
        .await;
    assert_eq!(resp["accepted"].as_array().unwrap().len(), 2, "{resp}");

    let changes = phone.pull_all().await;
    let dup = &find(&changes, second)["data"];
    assert_eq!(dup["merged_into"], first.to_string());
    assert!(dup["deleted_at"].is_string());
    assert_eq!(find(&changes, item)["data"]["group_id"], first.to_string());
}

#[sqlx::test(migrator = "brainram_server::MIGRATOR")]
async fn deleting_a_group_moves_items_to_inbox(db: PgPool) {
    let app = app(db, true);
    let dev = Device::register(&app, "a@example.com").await;
    let (group, item) = (Uuid::now_v7(), Uuid::now_v7());
    dev.push(vec![
        dev.op("group", group, new_group("Chores"), 0),
        dev.op("item", item, new_item(Some(group), "filter"), 0),
    ])
    .await;
    dev.push(vec![dev.op(
        "group",
        group,
        json!({"deleted_at": "2026-12-03T11:00:00Z"}),
        1000,
    )])
    .await;

    let changes = dev.pull_all().await;
    let data = &find(&changes, item)["data"];
    assert!(data["group_id"].is_null());
    assert!(
        data["field_hlc"]["group_id"]
            .as_str()
            .unwrap()
            .ends_with(&Uuid::nil().to_string())
    );

    // A late offline write into the deleted group lands in the Inbox too.
    let late = Uuid::now_v7();
    dev.push(vec![dev.op(
        "item",
        late,
        new_item(Some(group), "late"),
        500,
    )])
    .await;
    assert!(find(&dev.pull_all().await, late)["data"]["group_id"].is_null());
}

#[sqlx::test(migrator = "brainram_server::MIGRATOR")]
async fn moving_out_of_a_shared_group_revokes_for_members(db: PgPool) {
    let app = app(db.clone(), true);
    let alice = Device::register(&app, "a@example.com").await;
    let bob = Device::register(&app, "b@example.com").await;
    let (group, item, sub) = (Uuid::now_v7(), Uuid::now_v7(), Uuid::now_v7());
    alice
        .push(vec![alice.op("group", group, new_group("Groceries"), 0)])
        .await;
    // Membership management arrives with invites (M4); add Bob directly.
    sqlx::query("INSERT INTO group_member VALUES ($1, $2, 'editor', now())")
        .bind(group)
        .bind(bob.user)
        .execute(&db)
        .await
        .unwrap();
    alice
        .push(vec![
            alice.op("item", item, new_item(Some(group), "milk"), 0),
            alice.op(
                "sub_item",
                sub,
                json!({"item_id": item, "text": "2L", "sort_key": "a0"}),
                0,
            ),
        ])
        .await;
    let seen = bob.pull_all().await;
    assert_eq!(find(&seen, item)["revoked"], false);

    alice
        .push(vec![alice.op(
            "item",
            item,
            json!({"group_id": null}),
            1000,
        )])
        .await;
    let after = bob.pull_all().await;
    assert_eq!(find(&after, item)["revoked"], true);
    assert_eq!(find(&after, sub)["revoked"], true);
    assert_eq!(find(&alice.pull_all().await, item)["revoked"], false);
}

#[sqlx::test(migrator = "brainram_server::MIGRATOR")]
async fn blobs_require_an_attachment_and_matching_hash(db: PgPool) {
    use sha2::{Digest, Sha256};
    let app = app(db, true);
    let dev = Device::register(&app, "a@example.com").await;
    let other = Device::register(&app, "b@example.com").await;
    let bytes = b"%PDF-1.4 hello".to_vec();
    let hash = hex::encode(Sha256::digest(&bytes));
    let uri = format!("/blobs/{hash}");
    let put = |token: &str, body: Vec<u8>| {
        Request::put(&uri)
            .header("authorization", format!("Bearer {token}"))
            .body(Body::from(body))
            .unwrap()
    };

    // No attachment references it yet.
    assert_eq!(
        app.clone()
            .oneshot(put(&dev.token, bytes.clone()))
            .await
            .unwrap()
            .status(),
        StatusCode::NOT_FOUND
    );

    let item = Uuid::now_v7();
    let attachment = json!({"item_id": item, "blob_hash": hash, "mime": "application/pdf", "size_bytes": bytes.len(), "sort_key": "a0"});
    dev.push(vec![
        dev.op("item", item, new_item(None, "doc"), 0),
        dev.op("attachment", Uuid::now_v7(), attachment, 0),
    ])
    .await;

    assert_eq!(
        app.clone()
            .oneshot(put(&dev.token, b"tampered".to_vec()))
            .await
            .unwrap()
            .status(),
        StatusCode::BAD_REQUEST
    );
    assert_eq!(
        app.clone()
            .oneshot(put(&dev.token, bytes.clone()))
            .await
            .unwrap()
            .status(),
        StatusCode::CREATED
    );
    assert_eq!(
        app.clone()
            .oneshot(put(&dev.token, bytes.clone()))
            .await
            .unwrap()
            .status(),
        StatusCode::OK
    );

    let get = |token: &str| {
        Request::get(&uri)
            .header("authorization", format!("Bearer {token}"))
            .body(Body::empty())
            .unwrap()
    };
    let resp = app.clone().oneshot(get(&dev.token)).await.unwrap();
    assert_eq!(resp.status(), StatusCode::OK);
    assert_eq!(resp.headers()["content-disposition"], "attachment");
    assert_eq!(
        resp.into_body()
            .collect()
            .await
            .unwrap()
            .to_bytes()
            .as_ref(),
        bytes.as_slice()
    );
    assert_eq!(
        app.clone()
            .oneshot(get(&other.token))
            .await
            .unwrap()
            .status(),
        StatusCode::NOT_FOUND
    );
}

#[sqlx::test(migrator = "brainram_server::MIGRATOR")]
async fn image_upload_gets_a_server_thumbnail(db: PgPool) {
    use sha2::{Digest, Sha256};
    let app = app(db, true);
    let dev = Device::register(&app, "a@example.com").await;
    let mut png = std::io::Cursor::new(Vec::new());
    image::RgbImage::new(1200, 800)
        .write_to(&mut png, image::ImageFormat::Png)
        .unwrap();
    let bytes = png.into_inner();
    let hash = hex::encode(Sha256::digest(&bytes));

    let (item, att) = (Uuid::now_v7(), Uuid::now_v7());
    let meta = json!({"item_id": item, "blob_hash": hash, "mime": "image/png", "size_bytes": bytes.len(), "sort_key": "a0"});
    dev.push(vec![dev.op("item", item, json!({"kind": "image", "sort_key": "a0", "created_at": "2026-12-03T10:00:00Z", "updated_at": "2026-12-03T10:00:00Z"}), 0), dev.op("attachment", att, meta, 0)]).await;
    let put = Request::put(format!("/blobs/{hash}"))
        .header("authorization", format!("Bearer {}", dev.token))
        .body(Body::from(bytes))
        .unwrap();
    assert_eq!(
        app.clone().oneshot(put).await.unwrap().status(),
        StatusCode::CREATED
    );

    // Thumbnailing runs in the background.
    for _ in 0..50 {
        let changes = dev.pull_all().await;
        let data = &find(&changes, att)["data"];
        if let Some(thumb) = data["thumb_hash"].as_str() {
            assert_eq!(
                (data["width"].as_i64(), data["height"].as_i64()),
                (Some(1200), Some(800))
            );
            let get = Request::get(format!("/blobs/{thumb}"))
                .header("authorization", format!("Bearer {}", dev.token))
                .body(Body::empty())
                .unwrap();
            let resp = app.clone().oneshot(get).await.unwrap();
            assert_eq!(resp.status(), StatusCode::OK);
            assert_eq!(resp.headers()["content-type"], "image/jpeg");
            return;
        }
        tokio::time::sleep(std::time::Duration::from_millis(100)).await;
    }
    panic!("thumbnail never appeared");
}
