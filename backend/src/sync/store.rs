//! Row access for synced entities, the change log, and server-originated writes.

use std::{collections::HashSet, sync::Arc};

use serde_json::{Map, Value};
use sqlx::{AssertSqlSafe, PgConnection, PgPool};
use uuid::Uuid;

use super::schema::Entity;
use crate::{
    AppState,
    hlc::{Clock, Hlc},
    ws::Nudge,
};

pub type Row = Map<String, Value>;

/// Every writer of synced data holds this transaction-scoped lock until it
/// commits. That makes `server_seq` order equal commit order, so a pull can
/// never skip past a change that commits later with a smaller sequence number.
const SYNC_LOCK: i64 = 0x4252_414d;

pub async fn lock_sync(conn: &mut PgConnection) -> sqlx::Result<()> {
    sqlx::query("SELECT pg_advisory_xact_lock($1)")
        .bind(SYNC_LOCK)
        .execute(conn)
        .await?;
    Ok(())
}

pub fn uuid_of(row: &Row, key: &str) -> Option<Uuid> {
    row.get(key)?.as_str().and_then(|s| Uuid::try_parse(s).ok())
}

pub fn str_of<'a>(row: &'a Row, key: &str) -> Option<&'a str> {
    row.get(key)?.as_str()
}

pub fn is_null(row: &Row, key: &str) -> bool {
    row.get(key).is_none_or(Value::is_null)
}

/// Sets `field` to `value` with a fresh server HLC that beats every HLC on the row.
pub fn server_set(clock: &Clock, row: &mut Row, field: &str, value: Value) {
    let hlcs = row
        .entry("field_hlc")
        .or_insert_with(|| Value::Object(Map::new()));
    if !hlcs.is_object() {
        *hlcs = Value::Object(Map::new());
    }
    let hlcs = hlcs.as_object_mut().expect("object");
    for h in hlcs
        .values()
        .filter_map(Value::as_str)
        .filter_map(Hlc::parse)
    {
        clock.observe(&h);
    }
    hlcs.insert(field.to_owned(), Value::String(clock.now().to_string()));
    row.insert(field.to_owned(), value);
}

pub async fn load(conn: &mut PgConnection, e: Entity, id: Uuid) -> sqlx::Result<Option<Row>> {
    let sql = format!("SELECT to_jsonb(t) FROM {} t WHERE id = $1", e.table());
    let v: Option<Value> = sqlx::query_scalar(AssertSqlSafe(sql))
        .bind(id)
        .fetch_optional(conn)
        .await?;
    Ok(v.and_then(into_row))
}

pub async fn load_many(conn: &mut PgConnection, e: Entity, ids: &[Uuid]) -> sqlx::Result<Vec<Row>> {
    let sql = format!("SELECT to_jsonb(t) FROM {} t WHERE id = ANY($1)", e.table());
    let rows: Vec<Value> = sqlx::query_scalar(AssertSqlSafe(sql))
        .bind(ids)
        .fetch_all(conn)
        .await?;
    Ok(rows.into_iter().filter_map(into_row).collect())
}

/// Inserts or updates the row from its JSON form and returns the stored row.
/// Only the keys present are written, so column defaults apply on insert.
pub async fn upsert(conn: &mut PgConnection, e: Entity, row: &Row) -> sqlx::Result<Row> {
    let cols: Vec<&str> = e
        .columns()
        .iter()
        .copied()
        .filter(|c| row.contains_key(*c))
        .collect();
    let list = cols.join(", ");
    let set = cols
        .iter()
        .filter(|c| **c != "id")
        .map(|c| format!("{c} = EXCLUDED.{c}"))
        .collect::<Vec<_>>()
        .join(", ");
    let t = e.table();
    let sql = format!(
        "INSERT INTO {t} AS t ({list}) SELECT {list} FROM jsonb_populate_record(NULL::{t}, $1)
         ON CONFLICT (id) DO UPDATE SET {set} RETURNING to_jsonb(t)"
    );
    let v: Value = sqlx::query_scalar(AssertSqlSafe(sql))
        .bind(Value::Object(row.clone()))
        .fetch_one(conn)
        .await?;
    Ok(into_row(v).unwrap_or_default())
}

fn into_row(v: Value) -> Option<Row> {
    match v {
        Value::Object(m) => Some(m),
        _ => None,
    }
}

/// Who a change must reach: members of these groups, and these users' Inboxes.
#[derive(Default)]
pub struct Touched {
    pub groups: HashSet<Uuid>,
    pub owners: HashSet<Uuid>,
}

impl Touched {
    pub fn absorb(&mut self, other: Touched) {
        self.groups.extend(other.groups);
        self.owners.extend(other.owners);
    }
}

async fn log(
    conn: &mut PgConnection,
    e: Entity,
    id: Uuid,
    group: Option<Uuid>,
    owner: Uuid,
    op: Option<Uuid>,
    touched: &mut Touched,
) -> sqlx::Result<()> {
    sqlx::query(
        "INSERT INTO change_log (entity, entity_id, group_id, owner_id, op_id, changed_at)
         VALUES ($1, $2, $3, $4, $5, now())",
    )
    .bind(e.wire())
    .bind(id)
    .bind(group)
    .bind(owner)
    .bind(op)
    .execute(conn)
    .await?;
    match group {
        Some(g) => touched.groups.insert(g),
        None => touched.owners.insert(owner),
    };
    Ok(())
}

/// Re-logs an item's children under a scope, so they reach new members or get
/// revoked for former ones when the item changes group.
async fn log_children(
    conn: &mut PgConnection,
    item_id: Uuid,
    group: Option<Uuid>,
    owner: Uuid,
    op: Option<Uuid>,
    touched: &mut Touched,
) -> sqlx::Result<()> {
    sqlx::query(
        "INSERT INTO change_log (entity, entity_id, group_id, owner_id, op_id, changed_at)
         SELECT e, id, $2, $3, $4, now() FROM (
           SELECT 'sub_item' AS e, id FROM sub_item WHERE item_id = $1
           UNION ALL SELECT 'attachment', id FROM attachment WHERE item_id = $1
           UNION ALL SELECT 'reminder', id FROM reminder WHERE item_id = $1
         ) c",
    )
    .bind(item_id)
    .bind(group)
    .bind(owner)
    .bind(op)
    .execute(conn)
    .await?;
    match group {
        Some(g) => touched.groups.insert(g),
        None => touched.owners.insert(owner),
    };
    Ok(())
}

/// The visibility scope of an item: its group, or its creator's Inbox.
pub async fn item_scope(
    conn: &mut PgConnection,
    item_id: Uuid,
) -> sqlx::Result<Option<(Option<Uuid>, Uuid)>> {
    sqlx::query_as("SELECT group_id, creator_id FROM item WHERE id = $1")
        .bind(item_id)
        .fetch_optional(conn)
        .await
}

/// Appends the change log rows for a written entity. For an item,
/// `prev_group` is its group before the write (None when it was created).
pub async fn log_entity(
    conn: &mut PgConnection,
    e: Entity,
    row: &Row,
    prev_group: Option<Option<Uuid>>,
    op: Option<Uuid>,
    touched: &mut Touched,
) -> sqlx::Result<()> {
    let id = uuid_of(row, "id").expect("row id");
    match e {
        Entity::Group => {
            let owner = uuid_of(row, "owner_id").expect("group owner");
            log(conn, e, id, Some(id), owner, op, touched).await
        }
        Entity::Item => {
            let group = uuid_of(row, "group_id");
            let creator = uuid_of(row, "creator_id").expect("item creator");
            log(conn, e, id, group, creator, op, touched).await?;
            if let Some(old) = prev_group.filter(|old| *old != group) {
                log(conn, e, id, old, creator, op, touched).await?;
                log_children(conn, id, old, creator, op, touched).await?;
                log_children(conn, id, group, creator, op, touched).await?;
            }
            Ok(())
        }
        _ => {
            let item_id = uuid_of(row, "item_id").expect("child item_id");
            let (group, creator) = item_scope(&mut *conn, item_id)
                .await?
                .ok_or(sqlx::Error::RowNotFound)?;
            log(conn, e, id, group, creator, op, touched).await
        }
    }
}

/// Writes fields on the server's behalf with HLCs that win over the stored ones.
/// The caller must hold the sync lock and log the returned row.
pub async fn server_update(
    conn: &mut PgConnection,
    clock: &Clock,
    e: Entity,
    id: Uuid,
    changes: Vec<(&str, Value)>,
) -> sqlx::Result<Option<Row>> {
    let Some(mut row) = load(&mut *conn, e, id).await? else {
        return Ok(None);
    };
    for (field, value) in changes {
        server_set(clock, &mut row, field, value);
    }
    upsert(conn, e, &row).await.map(Some)
}

/// Moves a deleted group's items to their creators' Inboxes.
pub async fn empty_group(
    conn: &mut PgConnection,
    clock: &Clock,
    group_id: Uuid,
    touched: &mut Touched,
) -> sqlx::Result<()> {
    let ids: Vec<Uuid> = sqlx::query_scalar("SELECT id FROM item WHERE group_id = $1")
        .bind(group_id)
        .fetch_all(&mut *conn)
        .await?;
    for id in ids {
        let changes = vec![("group_id", Value::Null), ("assignee_id", Value::Null)];
        if let Some(row) = server_update(&mut *conn, clock, Entity::Item, id, changes).await? {
            log_entity(
                &mut *conn,
                Entity::Item,
                &row,
                Some(Some(group_id)),
                None,
                touched,
            )
            .await?;
        }
    }
    Ok(())
}

/// Tells connected clients of the affected users that changes are available.
pub async fn notify(st: &AppState, touched: &Touched, origin_device: Option<Uuid>) {
    if touched.groups.is_empty() && touched.owners.is_empty() {
        return;
    }
    match affected_users(&st.db, touched).await {
        Ok(users) => st.hub.send(Nudge {
            users: Arc::new(users),
            origin_device,
        }),
        Err(e) => tracing::warn!(error = ?e, "nudge lookup failed"),
    }
}

async fn affected_users(db: &PgPool, touched: &Touched) -> sqlx::Result<HashSet<Uuid>> {
    let groups: Vec<Uuid> = touched.groups.iter().copied().collect();
    let mut users: HashSet<Uuid> =
        sqlx::query_scalar("SELECT DISTINCT user_id FROM group_member WHERE group_id = ANY($1)")
            .bind(&groups)
            .fetch_all(db)
            .await?
            .into_iter()
            .collect();
    users.extend(touched.owners.iter().copied());
    Ok(users)
}
