//! The synced entities: their tables, columns, and the fields clients may write.
//! Columns not listed in `fields` are server-managed (ids, ownership, derived
//! values, `field_hlc`).

use chrono::{DateTime, SecondsFormat, Utc};
use serde_json::Value;
use uuid::Uuid;

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum Entity {
    Group,
    Item,
    SubItem,
    Attachment,
    Reminder,
}

/// Parent-before-child order, so a pull page never delivers a child ahead of its item.
pub const ALL: [Entity; 5] = [
    Entity::Group,
    Entity::Item,
    Entity::SubItem,
    Entity::Attachment,
    Entity::Reminder,
];

#[derive(Clone, Copy, Debug)]
pub enum Ty {
    Text {
        max: usize,
        required: bool,
    },
    OptText {
        max: usize,
    },
    /// The owning item. Set on create, immutable afterwards.
    ParentId,
    OptUuid,
    Time,
    OptTime,
    Int {
        min: i64,
        max: i64,
    },
    OptInt {
        min: i64,
        max: i64,
    },
    OptFloat {
        min: f64,
        max: f64,
    },
    OptObject {
        max_bytes: usize,
    },
    Enum(&'static [&'static str]),
    Hash,
    OptHash,
}

const SORT_KEY: Ty = Ty::Text {
    max: 256,
    required: true,
};

impl Entity {
    pub fn from_wire(s: &str) -> Option<Self> {
        ALL.into_iter().find(|e| e.wire() == s)
    }

    pub fn wire(self) -> &'static str {
        match self {
            Self::Group => "group",
            Self::Item => "item",
            Self::SubItem => "sub_item",
            Self::Attachment => "attachment",
            Self::Reminder => "reminder",
        }
    }

    pub fn table(self) -> &'static str {
        match self {
            Self::Group => "item_group",
            Self::Item => "item",
            Self::SubItem => "sub_item",
            Self::Attachment => "attachment",
            Self::Reminder => "reminder",
        }
    }

    pub fn is_child(self) -> bool {
        matches!(self, Self::SubItem | Self::Attachment | Self::Reminder)
    }

    /// Every column of the table; keeps dynamic SQL limited to known identifiers.
    pub fn columns(self) -> &'static [&'static str] {
        match self {
            Self::Group => &[
                "id",
                "owner_id",
                "name",
                "name_norm",
                "sort_key",
                "created_at",
                "deleted_at",
                "merged_into",
                "field_hlc",
            ],
            Self::Item => &[
                "id",
                "group_id",
                "creator_id",
                "assignee_id",
                "kind",
                "text",
                "description",
                "url",
                "link_meta",
                "priority",
                "geo_lat",
                "geo_lng",
                "geo_radius_m",
                "geo_label",
                "sort_key",
                "created_at",
                "updated_at",
                "done_at",
                "done_by",
                "deleted_at",
                "field_hlc",
            ],
            Self::SubItem => &[
                "id",
                "item_id",
                "text",
                "sort_key",
                "done_at",
                "deleted_at",
                "field_hlc",
            ],
            Self::Attachment => &[
                "id",
                "item_id",
                "blob_hash",
                "mime",
                "size_bytes",
                "file_name",
                "width",
                "height",
                "thumb_hash",
                "sort_key",
                "deleted_at",
                "field_hlc",
            ],
            Self::Reminder => &[
                "id",
                "item_id",
                "fire_at",
                "rrule",
                "snoozed_until",
                "fired_at",
                "deleted_at",
                "field_hlc",
            ],
        }
    }

    pub fn field(self, name: &str) -> Option<Ty> {
        self.fields()
            .iter()
            .find(|(n, _)| *n == name)
            .map(|(_, t)| *t)
    }

    fn fields(self) -> &'static [(&'static str, Ty)] {
        use Ty::*;
        match self {
            Self::Group => &[
                (
                    "name",
                    Text {
                        max: 200,
                        required: true,
                    },
                ),
                ("sort_key", SORT_KEY),
                ("created_at", Time),
                ("deleted_at", OptTime),
            ],
            Self::Item => &[
                ("group_id", OptUuid),
                ("assignee_id", OptUuid),
                ("kind", Enum(&["text", "link", "image", "file"])),
                (
                    "text",
                    Text {
                        max: 100_000,
                        required: false,
                    },
                ),
                (
                    "description",
                    Text {
                        max: 100_000,
                        required: false,
                    },
                ),
                ("url", OptText { max: 8192 }),
                ("link_meta", OptObject { max_bytes: 8192 }),
                ("priority", Int { min: 0, max: 3 }),
                (
                    "geo_lat",
                    OptFloat {
                        min: -90.0,
                        max: 90.0,
                    },
                ),
                (
                    "geo_lng",
                    OptFloat {
                        min: -180.0,
                        max: 180.0,
                    },
                ),
                (
                    "geo_radius_m",
                    OptInt {
                        min: 1,
                        max: 1_000_000,
                    },
                ),
                ("geo_label", OptText { max: 500 }),
                ("sort_key", SORT_KEY),
                ("created_at", Time),
                ("updated_at", Time),
                ("done_at", OptTime),
                ("done_by", OptUuid),
                ("deleted_at", OptTime),
            ],
            Self::SubItem => &[
                ("item_id", ParentId),
                (
                    "text",
                    Text {
                        max: 10_000,
                        required: false,
                    },
                ),
                ("sort_key", SORT_KEY),
                ("done_at", OptTime),
                ("deleted_at", OptTime),
            ],
            Self::Attachment => &[
                ("item_id", ParentId),
                ("blob_hash", Hash),
                (
                    "mime",
                    Text {
                        max: 255,
                        required: true,
                    },
                ),
                (
                    "size_bytes",
                    Int {
                        min: 0,
                        max: i64::MAX,
                    },
                ),
                ("file_name", OptText { max: 1024 }),
                (
                    "width",
                    OptInt {
                        min: 1,
                        max: 1_000_000,
                    },
                ),
                (
                    "height",
                    OptInt {
                        min: 1,
                        max: 1_000_000,
                    },
                ),
                ("thumb_hash", OptHash),
                ("sort_key", SORT_KEY),
                ("deleted_at", OptTime),
            ],
            Self::Reminder => &[
                ("item_id", ParentId),
                ("fire_at", Time),
                ("rrule", OptText { max: 1000 }),
                ("snoozed_until", OptTime),
                ("fired_at", OptTime),
                ("deleted_at", OptTime),
            ],
        }
    }
}

impl Ty {
    /// Checks a client value and returns its normalized form, or None if invalid.
    pub fn validate(self, v: &Value) -> Option<Value> {
        use Ty::*;
        if v.is_null() {
            return match self {
                OptText { .. }
                | OptUuid
                | OptTime
                | OptInt { .. }
                | OptFloat { .. }
                | OptObject { .. }
                | OptHash => Some(Value::Null),
                _ => None,
            };
        }
        match self {
            Text { max, required } => {
                let s = v.as_str()?;
                (s.chars().count() <= max && (!required || !s.trim().is_empty())).then(|| v.clone())
            }
            OptText { max } => (v.as_str()?.chars().count() <= max).then(|| v.clone()),
            ParentId | OptUuid => Uuid::try_parse(v.as_str()?)
                .ok()
                .map(|u| Value::String(u.hyphenated().to_string())),
            Time | OptTime => DateTime::parse_from_rfc3339(v.as_str()?).ok().map(|t| {
                Value::String(
                    t.with_timezone(&Utc)
                        .to_rfc3339_opts(SecondsFormat::Micros, true),
                )
            }),
            Int { min, max } | OptInt { min, max } => {
                (min..=max).contains(&v.as_i64()?).then(|| v.clone())
            }
            OptFloat { min, max } => {
                let f = v.as_f64()?;
                (f.is_finite() && (min..=max).contains(&f)).then(|| v.clone())
            }
            OptObject { max_bytes } => {
                (v.is_object() && v.to_string().len() <= max_bytes).then(|| v.clone())
            }
            Enum(allowed) => allowed.contains(&v.as_str()?).then(|| v.clone()),
            Hash | OptHash => is_sha256_hex(v.as_str()?).then(|| v.clone()),
        }
    }
}

pub fn is_sha256_hex(s: &str) -> bool {
    s.len() == 64 && s.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn writable_fields_are_columns() {
        for e in ALL {
            for (name, _) in e.fields() {
                assert!(e.columns().contains(name), "{}.{name}", e.table());
            }
        }
    }

    #[test]
    fn validates_values() {
        assert!(Ty::Int { min: 0, max: 3 }.validate(&json!(4)).is_none());
        assert!(
            Ty::Text {
                max: 5,
                required: true
            }
            .validate(&json!("  "))
            .is_none()
        );
        assert!(Ty::Time.validate(&Value::Null).is_none());
        assert_eq!(
            Ty::Time.validate(&json!("2026-12-03T10:00:00+02:00")),
            Some(json!("2026-12-03T08:00:00.000000Z"))
        );
        assert!(Ty::Hash.validate(&json!("ABC")).is_none());
        assert!(
            Ty::OptFloat {
                min: -90.0,
                max: 90.0
            }
            .validate(&json!(91.0))
            .is_none()
        );
    }
}
