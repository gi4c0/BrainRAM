//! Push/pull sync with per-field last-writer-wins on HLCs.
//!
//! Push applies each op in its own savepoint: an op is accepted (applied, or a
//! retry of an applied op) or rejected with a reason, independently of the
//! others. Pull replays the change log the user can see and returns each
//! entity's current state, or `revoked` when the user can no longer see it.

pub mod schema;
pub mod store;

use std::collections::{BTreeMap, HashMap, HashSet};

use axum::{
    Json,
    extract::{Query, Request, State},
    http::HeaderMap,
    middleware::Next,
    response::Response,
};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use sqlx::{Acquire, PgConnection};
use uuid::Uuid;

use self::{
    schema::{ALL, Entity, Ty},
    store::{Row, Touched, is_null, server_set, str_of, uuid_of},
};
use crate::{
    AppState, SharedState,
    auth::AuthUser,
    blobs,
    error::{AppError, AppResult},
    hlc::{Hlc, now_ms},
    links,
};

pub const PROTOCOL_HEADER: &str = "x-brainram-protocol";
pub const PROTOCOL_CURRENT: u32 = 1;
/// Oldest protocol version still served (the PRD keeps current and previous).
pub const PROTOCOL_MIN: u32 = 1;

const MAX_PUSH_OPS: usize = 500;
/// HLCs further ahead of the server clock are rejected, so one device with a
/// wrong clock can't make its writes unbeatable.
const MAX_SKEW_MS: u64 = 60 * 60 * 1000;

/// Rejects requests without a supported protocol version header.
pub async fn require_protocol(req: Request, next: Next) -> Result<Response, AppError> {
    let version = protocol_version(req.headers())?;
    if version < PROTOCOL_MIN {
        return Err(AppError::UpgradeRequired);
    }
    if version > PROTOCOL_CURRENT {
        return Err(AppError::BadRequest(format!(
            "unknown protocol version {version}"
        )));
    }
    Ok(next.run(req).await)
}

fn protocol_version(headers: &HeaderMap) -> AppResult<u32> {
    headers
        .get(PROTOCOL_HEADER)
        .and_then(|v| v.to_str().ok())
        .and_then(|v| v.parse().ok())
        .ok_or_else(|| AppError::BadRequest(format!("missing {PROTOCOL_HEADER} header")))
}

#[derive(Deserialize)]
pub struct PushRequest {
    pub ops: Vec<Op>,
}

#[derive(Deserialize)]
pub struct Op {
    pub op_id: Uuid,
    pub entity: String,
    pub id: Uuid,
    pub fields: BTreeMap<String, FieldWrite>,
}

#[derive(Deserialize)]
pub struct FieldWrite {
    #[serde(default)]
    pub value: Value,
    pub hlc: String,
}

#[derive(Serialize)]
pub struct PushResponse {
    pub accepted: Vec<Uuid>,
    pub rejected: Vec<Rejected>,
}

#[derive(Serialize)]
pub struct Rejected {
    pub op_id: Uuid,
    pub reason: &'static str,
}

#[derive(Deserialize)]
pub struct PullQuery {
    #[serde(default)]
    pub cursor: i64,
    pub limit: Option<i64>,
}

#[derive(Serialize)]
pub struct PullResponse {
    pub changes: Vec<Change>,
    pub cursor: i64,
    pub has_more: bool,
}

#[derive(Serialize)]
pub struct Change {
    pub entity: &'static str,
    pub id: Uuid,
    /// Current state including `field_hlc`; null when revoked.
    pub data: Option<Row>,
    /// The user can no longer see this entity: purge it locally.
    pub revoked: bool,
}

/// Why an op was not applied. Clients revert rejected ops locally.
enum OpError {
    Reject(&'static str),
    Db(sqlx::Error),
}

impl From<sqlx::Error> for OpError {
    fn from(e: sqlx::Error) -> Self {
        Self::Db(e)
    }
}

const INVALID: OpError = OpError::Reject("invalid");
const FORBIDDEN: OpError = OpError::Reject("forbidden");

/// Side effects of one op, kept only if the op commits.
#[derive(Default)]
struct Effects {
    touched: Touched,
    new_groups: Vec<Uuid>,
    enrich: Vec<Uuid>,
    thumbs: Vec<String>,
}

impl Effects {
    fn absorb(&mut self, other: Effects) {
        self.touched.absorb(other.touched);
        self.new_groups.extend(other.new_groups);
        self.enrich.extend(other.enrich);
        self.thumbs.extend(other.thumbs);
    }
}

pub async fn push(
    State(st): State<SharedState>,
    auth: AuthUser,
    Json(req): Json<PushRequest>,
) -> AppResult<Json<PushResponse>> {
    if req.ops.len() > MAX_PUSH_OPS {
        return Err(AppError::BadRequest(format!(
            "at most {MAX_PUSH_OPS} ops per push"
        )));
    }
    let mut tx = st.db.begin().await?;
    store::lock_sync(&mut tx).await?;
    let mut ctx = PushCtx {
        st: &st,
        user: auth.user_id,
        device: auth.device_id,
        groups: member_groups(&mut tx, auth.user_id)
            .await?
            .into_iter()
            .collect(),
        now_ms: now_ms(),
    };

    let mut all = Effects::default();
    let mut resp = PushResponse {
        accepted: Vec::new(),
        rejected: Vec::new(),
    };
    for op in &req.ops {
        let mut fx = Effects::default();
        let mut sp = tx.begin().await?;
        match ctx.apply(&mut sp, op, &mut fx).await {
            Ok(applied) => {
                if applied {
                    sqlx::query("INSERT INTO applied_op (op_id, user_id, applied_at) VALUES ($1, $2, now())")
                        .bind(op.op_id)
                        .bind(auth.user_id)
                        .execute(&mut *sp)
                        .await?;
                }
                sp.commit().await?;
                ctx.groups.extend(fx.new_groups.iter().copied());
                all.absorb(fx);
                resp.accepted.push(op.op_id);
            }
            Err(OpError::Reject(reason)) => {
                sp.rollback().await?;
                resp.rejected.push(Rejected {
                    op_id: op.op_id,
                    reason,
                });
            }
            // Constraint violations etc. mean the op itself is bad.
            Err(OpError::Db(sqlx::Error::Database(e))) => {
                tracing::info!(op = %op.op_id, error = %e, "op rejected by database");
                sp.rollback().await?;
                resp.rejected.push(Rejected {
                    op_id: op.op_id,
                    reason: "invalid",
                });
            }
            // Anything else is ours: fail the request so the client retries later.
            Err(OpError::Db(e)) => return Err(e.into()),
        }
    }
    tx.commit().await?;
    after_commit(&st, all, Some(auth.device_id)).await;
    Ok(Json(resp))
}

async fn after_commit(st: &SharedState, fx: Effects, origin: Option<Uuid>) {
    store::notify(st, &fx.touched, origin).await;
    if st.config.link_enrichment {
        for id in fx.enrich {
            tokio::spawn(links::enrich_item(st.clone(), id));
        }
    }
    for hash in fx.thumbs.into_iter().collect::<HashSet<_>>() {
        tokio::spawn(blobs::make_thumbnail(st.clone(), hash));
    }
}

async fn member_groups(conn: &mut PgConnection, user: Uuid) -> sqlx::Result<Vec<Uuid>> {
    sqlx::query_scalar("SELECT group_id FROM group_member WHERE user_id = $1")
        .bind(user)
        .fetch_all(conn)
        .await
}

async fn is_member(conn: &mut PgConnection, group: Uuid, user: Uuid) -> sqlx::Result<bool> {
    sqlx::query_scalar(
        "SELECT EXISTS(SELECT 1 FROM group_member WHERE group_id = $1 AND user_id = $2)",
    )
    .bind(group)
    .bind(user)
    .fetch_one(conn)
    .await
}

struct PushCtx<'s> {
    st: &'s AppState,
    user: Uuid,
    device: Uuid,
    groups: HashSet<Uuid>,
    now_ms: u64,
}

impl PushCtx<'_> {
    fn can_access(&self, group: Option<Uuid>, creator: Option<Uuid>) -> bool {
        match group {
            Some(g) => self.groups.contains(&g),
            None => creator == Some(self.user),
        }
    }

    fn server_set(&self, row: &mut Row, field: &str, value: Value) {
        server_set(&self.st.clock, row, field, value);
    }

    /// Returns Ok(false) for a retried op that was already applied.
    async fn apply(
        &self,
        conn: &mut PgConnection,
        op: &Op,
        fx: &mut Effects,
    ) -> Result<bool, OpError> {
        let e = Entity::from_wire(&op.entity).ok_or(INVALID)?;
        let seen: bool =
            sqlx::query_scalar("SELECT EXISTS(SELECT 1 FROM applied_op WHERE op_id = $1)")
                .bind(op.op_id)
                .fetch_one(&mut *conn)
                .await?;
        if seen {
            return Ok(false);
        }

        let mut writes = Vec::with_capacity(op.fields.len());
        for (name, w) in &op.fields {
            let ty = e.field(name).ok_or(INVALID)?;
            let hlc = Hlc::parse(&w.hlc).ok_or(INVALID)?;
            if hlc.node != self.device {
                return Err(INVALID);
            }
            if hlc.wall_ms > self.now_ms + MAX_SKEW_MS {
                return Err(OpError::Reject("clock_skew"));
            }
            writes.push((
                name.as_str(),
                ty,
                ty.validate(&w.value).ok_or(INVALID)?,
                hlc,
            ));
        }

        let before = store::load(&mut *conn, e, op.id).await?;
        let mut after = before.clone().unwrap_or_else(|| {
            Row::from_iter([("id".to_owned(), Value::String(op.id.to_string()))])
        });
        let mut hlcs = after
            .remove("field_hlc")
            .and_then(|v| match v {
                Value::Object(m) => Some(m),
                _ => None,
            })
            .unwrap_or_default();
        let mut changed: Vec<&str> = Vec::new();
        for (name, ty, value, hlc) in writes {
            self.st.clock.observe(&hlc);
            if matches!(ty, Ty::ParentId) && before.is_some() {
                if after.get(name) != Some(&value) {
                    return Err(INVALID);
                }
                continue;
            }
            let current = hlcs.get(name).and_then(Value::as_str).and_then(Hlc::parse);
            if current.is_none_or(|cur| hlc > cur) {
                after.insert(name.to_owned(), value);
                hlcs.insert(name.to_owned(), Value::String(hlc.to_string()));
                changed.push(name);
            }
        }
        if before.is_some() && changed.is_empty() {
            return Ok(true); // every field lost to a newer write: nothing to do
        }
        after.insert("field_hlc".to_owned(), Value::Object(hlcs));

        match e {
            Entity::Group => {
                self.apply_group(conn, op, before, after, &changed, fx)
                    .await?
            }
            Entity::Item => {
                self.apply_item(conn, op, before, after, &changed, fx)
                    .await?
            }
            _ => self.apply_child(conn, e, op, after, fx).await?,
        }
        Ok(true)
    }

    async fn apply_group(
        &self,
        conn: &mut PgConnection,
        op: &Op,
        before: Option<Row>,
        mut after: Row,
        changed: &[&str],
        fx: &mut Effects,
    ) -> Result<(), OpError> {
        match &before {
            Some(b) if uuid_of(b, "owner_id") != Some(self.user) => return Err(FORBIDDEN),
            Some(_) => {}
            None => {
                after.insert("owner_id".into(), Value::String(self.user.to_string()));
            }
        }
        let name_norm = str_of(&after, "name").map(|n| n.trim().to_lowercase());
        if let Some(norm) = &name_norm {
            after.insert("name_norm".into(), Value::String(norm.clone()));
        }

        let live = is_null(&after, "deleted_at");
        let renamed =
            before.is_none() || changed.contains(&"name") || changed.contains(&"deleted_at");
        if let (true, true, Some(norm)) = (live, renamed, &name_norm) {
            let existing: Option<Uuid> = sqlx::query_scalar(
                "SELECT id FROM item_group
                 WHERE owner_id = $1 AND name_norm = $2 AND deleted_at IS NULL AND id <> $3",
            )
            .bind(self.user)
            .bind(norm)
            .bind(op.id)
            .fetch_optional(&mut *conn)
            .await?;
            if let Some(existing) = existing {
                if before.is_some() {
                    return Err(OpError::Reject("conflict"));
                }
                // Same group created on two devices offline: keep the first,
                // tombstone this one and point clients at the survivor.
                after.insert("merged_into".into(), Value::String(existing.to_string()));
                let now = Value::String(chrono::Utc::now().to_rfc3339());
                self.server_set(&mut after, "deleted_at", now);
            }
        }

        let after = store::upsert(&mut *conn, Entity::Group, &after).await?;
        if before.is_none() {
            sqlx::query(
                "INSERT INTO group_member (group_id, user_id, role, joined_at)
                 VALUES ($1, $2, 'owner', now()) ON CONFLICT DO NOTHING",
            )
            .bind(op.id)
            .bind(self.user)
            .execute(&mut *conn)
            .await?;
            fx.new_groups.push(op.id);
        }
        store::log_entity(
            &mut *conn,
            Entity::Group,
            &after,
            None,
            Some(op.op_id),
            &mut fx.touched,
        )
        .await?;

        let was_live = before.as_ref().is_some_and(|b| is_null(b, "deleted_at"));
        if was_live && !is_null(&after, "deleted_at") {
            store::empty_group(conn, &self.st.clock, op.id, &mut fx.touched).await?;
        }
        Ok(())
    }

    async fn apply_item(
        &self,
        conn: &mut PgConnection,
        op: &Op,
        before: Option<Row>,
        mut after: Row,
        changed: &[&str],
        fx: &mut Effects,
    ) -> Result<(), OpError> {
        let creator = match &before {
            Some(b) => {
                let creator = uuid_of(b, "creator_id");
                if !self.can_access(uuid_of(b, "group_id"), creator) {
                    return Err(FORBIDDEN);
                }
                creator.ok_or(INVALID)?
            }
            None => {
                after.insert("creator_id".into(), Value::String(self.user.to_string()));
                self.user
            }
        };

        if before.is_none() || changed.contains(&"group_id") {
            if let Some(g) = uuid_of(&after, "group_id") {
                match resolve_group(&mut *conn, g).await? {
                    Resolved::Live(id) if id == g => {}
                    Resolved::Live(id) => {
                        self.server_set(&mut after, "group_id", Value::String(id.to_string()))
                    }
                    // Filed offline into a group deleted meanwhile: falls back to the Inbox.
                    Resolved::Deleted => self.server_set(&mut after, "group_id", Value::Null),
                    Resolved::Unknown => return Err(INVALID),
                }
            }
            let allowed = match uuid_of(&after, "group_id") {
                Some(g) => self.groups.contains(&g),
                None => creator == self.user, // only the creator can file into their Inbox
            };
            if !allowed {
                return Err(FORBIDDEN);
            }
        }
        let group = uuid_of(&after, "group_id");

        if let Some(assignee) = uuid_of(&after, "assignee_id") {
            let valid = match group {
                None => assignee == creator,
                Some(g) => is_member(&mut *conn, g, assignee).await?,
            };
            if !valid {
                if changed.contains(&"assignee_id") {
                    return Err(INVALID);
                }
                // The item moved somewhere its assignee can't follow.
                self.server_set(&mut after, "assignee_id", Value::Null);
            }
        }

        if changed.contains(&"done_by")
            && uuid_of(&after, "done_by").is_some_and(|u| u != self.user)
        {
            return Err(INVALID);
        }

        if changed.contains(&"url")
            && !changed.contains(&"link_meta")
            && !is_null(&after, "link_meta")
        {
            self.server_set(&mut after, "link_meta", Value::Null);
        }
        if changed.contains(&"url") && !is_null(&after, "url") && is_null(&after, "link_meta") {
            fx.enrich.push(op.id);
        }

        let after = store::upsert(&mut *conn, Entity::Item, &after).await?;
        let prev_group = before.as_ref().map(|b| uuid_of(b, "group_id"));
        store::log_entity(
            conn,
            Entity::Item,
            &after,
            prev_group,
            Some(op.op_id),
            &mut fx.touched,
        )
        .await?;
        Ok(())
    }

    async fn apply_child(
        &self,
        conn: &mut PgConnection,
        e: Entity,
        op: &Op,
        after: Row,
        fx: &mut Effects,
    ) -> Result<(), OpError> {
        let item_id = uuid_of(&after, "item_id").ok_or(INVALID)?;
        let (group, creator) = store::item_scope(&mut *conn, item_id)
            .await?
            .ok_or(OpError::Reject("parent_missing"))?;
        if !self.can_access(group, Some(creator)) {
            return Err(FORBIDDEN);
        }
        let after = store::upsert(&mut *conn, e, &after).await?;
        store::log_entity(conn, e, &after, None, Some(op.op_id), &mut fx.touched).await?;
        if e == Entity::Attachment
            && str_of(&after, "mime").is_some_and(|m| m.starts_with("image/"))
            && is_null(&after, "thumb_hash")
            && let Some(hash) = str_of(&after, "blob_hash")
        {
            fx.thumbs.push(hash.to_owned());
        }
        Ok(())
    }
}

enum Resolved {
    Live(Uuid),
    Deleted,
    Unknown,
}

/// Follows `merged_into` links to the group an item should really go to.
async fn resolve_group(conn: &mut PgConnection, mut id: Uuid) -> sqlx::Result<Resolved> {
    for _ in 0..8 {
        let row: Option<(Option<Uuid>, bool)> = sqlx::query_as(
            "SELECT merged_into, deleted_at IS NOT NULL FROM item_group WHERE id = $1",
        )
        .bind(id)
        .fetch_optional(&mut *conn)
        .await?;
        match row {
            None => return Ok(Resolved::Unknown),
            Some((Some(target), _)) => id = target,
            Some((None, true)) => return Ok(Resolved::Deleted),
            Some((None, false)) => return Ok(Resolved::Live(id)),
        }
    }
    Ok(Resolved::Deleted)
}

pub async fn pull(
    State(st): State<SharedState>,
    auth: AuthUser,
    Query(q): Query<PullQuery>,
) -> AppResult<Json<PullResponse>> {
    let limit = q.limit.unwrap_or(500).clamp(1, 1000);
    let mut conn = st.db.acquire().await?;
    let groups = member_groups(&mut conn, auth.user_id).await?;

    let mut log: Vec<(i64, String, Uuid)> = sqlx::query_as(
        "SELECT server_seq, entity, entity_id FROM change_log
         WHERE server_seq > $1 AND (group_id = ANY($2) OR (group_id IS NULL AND owner_id = $3))
         ORDER BY server_seq LIMIT $4",
    )
    .bind(q.cursor)
    .bind(&groups)
    .bind(auth.user_id)
    .bind(limit + 1)
    .fetch_all(&mut *conn)
    .await?;
    let has_more = log.len() as i64 > limit;
    log.truncate(limit as usize);
    let cursor = log.last().map_or(q.cursor, |(seq, ..)| *seq);

    // Each entity once, at its first position, so parents precede children.
    let mut seen = HashSet::new();
    let order: Vec<(Entity, Uuid)> = log
        .into_iter()
        .filter_map(|(_, e, id)| Entity::from_wire(&e).map(|e| (e, id)))
        .filter(|key| seen.insert(*key))
        .collect();

    let mut rows: HashMap<(Entity, Uuid), Row> = HashMap::new();
    for e in ALL {
        let ids: Vec<Uuid> = order
            .iter()
            .filter(|(k, _)| *k == e)
            .map(|(_, id)| *id)
            .collect();
        if ids.is_empty() {
            continue;
        }
        for row in store::load_many(&mut conn, e, &ids).await? {
            if let Some(id) = uuid_of(&row, "id") {
                rows.insert((e, id), row);
            }
        }
    }

    // Visibility is decided on current state, not on the logged scope: that's
    // what turns "item moved out of my group" into a revocation.
    let groups: HashSet<Uuid> = groups.into_iter().collect();
    let parent_ids: Vec<Uuid> = rows
        .iter()
        .filter(|((e, _), _)| e.is_child())
        .filter_map(|(_, row)| uuid_of(row, "item_id"))
        .collect();
    let parents: HashMap<Uuid, (Option<Uuid>, Uuid)> =
        sqlx::query_as::<_, (Uuid, Option<Uuid>, Uuid)>(
            "SELECT id, group_id, creator_id FROM item WHERE id = ANY($1)",
        )
        .bind(&parent_ids)
        .fetch_all(&mut *conn)
        .await?
        .into_iter()
        .map(|(id, g, c)| (id, (g, c)))
        .collect();
    let item_visible = |group: Option<Uuid>, creator: Option<Uuid>| match group {
        Some(g) => groups.contains(&g),
        None => creator == Some(auth.user_id),
    };

    let changes = order
        .into_iter()
        .map(|(e, id)| {
            let row = rows.remove(&(e, id));
            let visible = row.as_ref().is_some_and(|row| match e {
                Entity::Group => groups.contains(&id),
                Entity::Item => item_visible(uuid_of(row, "group_id"), uuid_of(row, "creator_id")),
                _ => uuid_of(row, "item_id")
                    .and_then(|p| parents.get(&p))
                    .is_some_and(|(g, c)| item_visible(*g, Some(*c))),
            });
            Change {
                entity: e.wire(),
                id,
                revoked: !visible,
                data: if visible { row } else { None },
            }
        })
        .collect();

    Ok(Json(PullResponse {
        changes,
        cursor,
        has_more,
    }))
}

/// Server-originated update of one entity in its own transaction, then nudge.
pub async fn server_write(
    st: &SharedState,
    e: Entity,
    id: Uuid,
    changes: Vec<(&str, Value)>,
    guard: impl FnOnce(&Row) -> bool,
) -> anyhow::Result<()> {
    let mut tx = st.db.begin().await?;
    store::lock_sync(&mut tx).await?;
    let Some(current) = store::load(&mut tx, e, id).await? else {
        return Ok(());
    };
    if !guard(&current) {
        return Ok(());
    }
    let mut touched = Touched::default();
    if let Some(row) = store::server_update(&mut tx, &st.clock, e, id, changes).await? {
        store::log_entity(&mut tx, e, &row, None, None, &mut touched).await?;
    }
    tx.commit().await?;
    store::notify(st, &touched, None).await;
    Ok(())
}
