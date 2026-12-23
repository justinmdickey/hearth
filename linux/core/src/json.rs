//! Forgiving readers for JSON that comes off the wire.
//!
//! The app must work with an older or newer server, so nothing here fails: a missing field,
//! a number sent as text or a field of the wrong type simply reads as "not there".

use serde_json::{Map, Value};

/// Short readers on a JSON value. Every one returns `None` (or an empty slice) instead of failing.
pub trait JsonExt {
    /// The text at `key`, when it is a string.
    fn str_at(&self, key: &str) -> Option<&str>;
    /// The whole number at `key`. Accepts a number or digits in a string.
    fn i64_at(&self, key: &str) -> Option<i64>;
    /// The number at `key`. Accepts a number or a number in a string.
    fn f64_at(&self, key: &str) -> Option<f64>;
    /// The boolean at `key`.
    fn bool_at(&self, key: &str) -> Option<bool>;
    /// The object at `key`.
    fn obj_at(&self, key: &str) -> Option<&Map<String, Value>>;
    /// The value at `key`, when it is an object (as a `Value`).
    fn val_at(&self, key: &str) -> Option<&Value>;
    /// The array at `key`, or an empty slice.
    fn arr_at(&self, key: &str) -> &[Value];
}

impl JsonExt for Value {
    fn str_at(&self, key: &str) -> Option<&str> {
        self.get(key)?.as_str()
    }
    fn i64_at(&self, key: &str) -> Option<i64> {
        match self.get(key)? {
            Value::Number(n) => n.as_i64().or_else(|| n.as_f64().map(|f| f as i64)),
            Value::String(s) => s.trim().parse().ok(),
            _ => None,
        }
    }
    fn f64_at(&self, key: &str) -> Option<f64> {
        match self.get(key)? {
            Value::Number(n) => n.as_f64(),
            Value::String(s) => s.trim().parse().ok(),
            _ => None,
        }
    }
    fn bool_at(&self, key: &str) -> Option<bool> {
        self.get(key)?.as_bool()
    }
    fn obj_at(&self, key: &str) -> Option<&Map<String, Value>> {
        self.get(key)?.as_object()
    }
    fn val_at(&self, key: &str) -> Option<&Value> {
        self.get(key).filter(|v| !v.is_null())
    }
    fn arr_at(&self, key: &str) -> &[Value] {
        self.get(key).and_then(Value::as_array).map(Vec::as_slice).unwrap_or(&[])
    }
}

/// The strings of an array, skipping anything that is not a string.
pub fn strings(values: &[Value]) -> Vec<String> {
    values.iter().filter_map(|v| v.as_str().map(str::to_owned)).collect()
}

/// Parses text as a JSON object; `None` for anything else.
pub fn parse_object(text: &str) -> Option<Value> {
    serde_json::from_str::<Value>(text).ok().filter(Value::is_object)
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn numbers_are_read_from_numbers_and_from_text() {
        let v = json!({"a": 5, "b": "7", "c": 2.9, "d": true, "e": "x"});
        assert_eq!(v.i64_at("a"), Some(5));
        assert_eq!(v.i64_at("b"), Some(7));
        assert_eq!(v.i64_at("c"), Some(2));
        assert_eq!(v.i64_at("d"), None);
        assert_eq!(v.i64_at("e"), None);
        assert_eq!(v.i64_at("missing"), None);
    }

    #[test]
    fn wrong_types_read_as_absent() {
        let v = json!({"s": 1, "a": "no", "o": []});
        assert_eq!(v.str_at("s"), None);
        assert!(v.arr_at("a").is_empty());
        assert!(v.obj_at("o").is_none());
        assert!(parse_object("[1]").is_none());
        assert!(parse_object("not json").is_none());
    }
}
