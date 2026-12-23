//! Pictures on a message: the shape they travel in and the limits, the same as on the phone.
//!
//! Reading a file and shrinking it needs an image library, which lives with the window
//! (GTK already brings one). This module is the part that needs none.

use std::sync::Arc;

use serde_json::{json, Value};

use crate::json::JsonExt;

/// The longest side a picture is sent with. Larger ones are shrunk first.
pub const MAX_SIDE: i32 = 1568;
/// The most base64 characters one picture may be after shrinking.
pub const MAX_BASE64: usize = 6_000_000;
/// The most pictures on one message.
pub const MAX_PICKS: usize = 10;

/// One picture, ready to send: base64 data and its type. Cheap to clone.
#[derive(Clone, Debug)]
pub struct Picture {
    pub mime: String,
    pub data: Arc<str>,
}

impl PartialEq for Picture {
    fn eq(&self, other: &Picture) -> bool {
        // The same allocation is the usual case and costs nothing to see.
        Arc::ptr_eq(&self.data, &other.data) || (self.mime == other.mime && self.data == other.data)
    }
}
impl Eq for Picture {}

impl Picture {
    pub fn new(mime: &str, base64: &str) -> Picture {
        Picture { mime: mime.to_owned(), data: Arc::from(base64) }
    }

    /// The content part of a prompt: `{type:"image", data, mimeType}`.
    pub fn to_json(&self) -> Value {
        json!({"type": "image", "data": &*self.data, "mimeType": self.mime})
    }

    /// Reads an image content part. `None` for any other part, or one without data.
    pub fn from_json(part: &Value) -> Option<Picture> {
        if part.str_at("type") != Some("image") {
            return None;
        }
        let data = part.str_at("data").filter(|d| !d.is_empty())?;
        Some(Picture::new(part.str_at("mimeType").unwrap_or("image/jpeg"), data))
    }
}

/// The most pixels a picture may claim to have and still be opened at all (100 megapixels).
/// A small file can claim far more and would fill the memory when unpacked.
pub const MAX_PIXELS: i64 = 100_000_000;

/// The size to unpack a picture of `w` by `h` at so that its longest side is about `longest`
/// (never larger than it is), or `None` when it claims more pixels than are ever opened.
/// Asked before unpacking, so a huge picture is never held whole in memory.
pub fn decode_size(w: i32, h: i32, longest: i32) -> Option<(i32, i32)> {
    if w <= 0 || h <= 0 || (w as i64) * (h as i64) > MAX_PIXELS {
        return None;
    }
    let side = w.max(h);
    if side <= longest {
        return Some((w, h));
    }
    let f = longest as f64 / side as f64;
    Some((((w as f64 * f) as i32).max(1), ((h as f64 * f) as i32).max(1)))
}

/// The size to shrink to: the longest side at most `MAX_SIDE`, never larger than it was.
pub fn target(w: i32, h: i32) -> (i32, i32) {
    let longest = w.max(h);
    if longest <= MAX_SIDE {
        return (w, h);
    }
    let f = MAX_SIDE as f64 / longest as f64;
    (((w as f64 * f) as i32).max(1), ((h as f64 * f) as i32).max(1))
}

/// How many more pictures fit when `existing` are already on the message.
pub fn picks_fitting(existing: usize) -> usize {
    MAX_PICKS.saturating_sub(existing)
}

/// The line to show when `picked` pictures are added to `existing`; `None` when all fit.
pub fn pick_notice(existing: usize, picked: usize) -> Option<String> {
    let room = picks_fitting(existing);
    if picked <= room {
        None
    } else if room == 0 {
        Some(format!("Up to {MAX_PICKS} pictures at a time"))
    } else {
        Some(format!("Only {room} more picture{} can be attached", if room == 1 { "" } else { "s" }))
    }
}

/// True when a file of this name is a picture the app can read (by its ending, case ignored).
pub fn looks_like_a_picture(name: &str) -> bool {
    let low = name.to_lowercase();
    [".png", ".jpg", ".jpeg", ".webp", ".gif", ".bmp", ".tif", ".tiff"].iter().any(|e| low.ends_with(e))
}

#[cfg(test)]
mod tests {
    use super::*;
    use pretty_assertions::assert_eq;

    #[test]
    fn large_pictures_shrink_and_small_ones_are_left() {
        assert_eq!(target(800, 600), (800, 600));
        assert_eq!(target(1568, 1568), (1568, 1568));
        assert_eq!(target(3136, 1568), (1568, 784));
        assert_eq!(target(1000, 4000), (392, 1568));
        assert_eq!(target(100_000, 10), (1568, 1));
    }

    #[test]
    fn ten_at_a_time() {
        assert_eq!(pick_notice(0, 10), None);
        assert_eq!(pick_notice(8, 2), None);
        assert_eq!(pick_notice(9, 3).as_deref(), Some("Only 1 more picture can be attached"));
        assert_eq!(pick_notice(7, 5).as_deref(), Some("Only 3 more pictures can be attached"));
        assert_eq!(pick_notice(10, 1).as_deref(), Some("Up to 10 pictures at a time"));
        assert_eq!(picks_fitting(12), 0);
    }

    #[test]
    fn a_picture_travels_as_an_image_part() {
        let p = Picture::new("image/jpeg", "QUJD");
        assert_eq!(p.to_json(), json!({"type":"image","data":"QUJD","mimeType":"image/jpeg"}));
        assert_eq!(Picture::from_json(&p.to_json()), Some(p));
        assert_eq!(Picture::from_json(&json!({"type":"text","text":"x"})), None);
        assert_eq!(Picture::from_json(&json!({"type":"image","data":""})), None);
    }

    #[test]
    fn pictures_are_told_by_their_ending() {
        assert!(looks_like_a_picture("Holiday.JPG") && looks_like_a_picture("a.b.webp"));
        assert!(!looks_like_a_picture("notes.txt") && !looks_like_a_picture("png"));
    }

    #[test]
    fn a_picture_is_unpacked_small_and_a_huge_one_not_at_all() {
        assert_eq!(decode_size(800, 600, MAX_SIDE), Some((800, 600)));
        assert_eq!(decode_size(3000, 1500, MAX_SIDE), Some(target(3000, 1500)));
        assert_eq!(decode_size(8000, 6000, 192), Some((192, 144)));
        assert_eq!(decode_size(50_000, 50_000, MAX_SIDE), None, "2,500 megapixels");
        assert_eq!(decode_size(10_000, 10_000, MAX_SIDE), Some((1568, 1568)), "exactly the limit is opened");
        assert_eq!(decode_size(0, 10, MAX_SIDE), None);
    }
}
