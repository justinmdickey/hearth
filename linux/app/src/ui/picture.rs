//! Pictures in the window: reading and shrinking one before it is sent, and drawing one that
//! is on a message. The limits themselves are in `hearth_core::pictures`.

use adw::prelude::*;
use gtk::gdk_pixbuf::{InterpType, Pixbuf, PixbufLoader};
use gtk::{gdk, glib};

use hearth_core::pictures::{self, Picture};

/// The largest file that is read at all.
const MAX_FILE: u64 = 60 * 1024 * 1024;

/// Reads picture bytes in any format GTK knows, shrinks to the phone's size, and makes it a
/// JPEG (quality 85) in base64. Slow for a large photo: call it off the main thread.
pub fn prepare(bytes: &[u8]) -> Result<Picture, String> {
    let unreadable = || "Could not read that picture".to_owned();
    let pixbuf = match unpack(bytes, pictures::MAX_SIDE) {
        Unpacked::Ok(p) => p,
        Unpacked::TooLarge => return Err("That picture is too large".to_owned()),
        Unpacked::Unreadable => return Err(unreadable()),
    };
    // A phone photo is often stored sideways with a note saying which way is up.
    let pixbuf = pixbuf.apply_embedded_orientation().unwrap_or(pixbuf);
    let (w, h) = pictures::target(pixbuf.width(), pixbuf.height());
    let pixbuf = if (w, h) == (pixbuf.width(), pixbuf.height()) { pixbuf } else { pixbuf.scale_simple(w, h, InterpType::Bilinear).ok_or_else(unreadable)? };
    // JPEG has no see-through: put it on white first.
    let pixbuf = if pixbuf.has_alpha() { pixbuf.composite_color_simple(w, h, InterpType::Nearest, 255, 8, 0xffffff, 0xffffff).unwrap_or(pixbuf) } else { pixbuf };
    let jpeg = pixbuf.save_to_bufferv("jpeg", &[("quality", "85")]).map_err(|_| unreadable())?;
    let base64 = glib::base64_encode(&jpeg);
    if base64.len() > pictures::MAX_BASE64 {
        return Err("That picture is too large".to_owned());
    }
    Ok(Picture::new("image/jpeg", &base64))
}

pub enum Unpacked {
    Ok(Pixbuf),
    /// It claims more pixels than are ever opened.
    TooLarge,
    Unreadable,
}

/// Unpacks picture bytes with the longest side at about `longest`. The size is decided when
/// the picture says how large it is, before any of it is unpacked: a huge one is refused
/// there, a large one is unpacked small, so neither is ever held whole in memory.
pub fn unpack(bytes: &[u8], longest: i32) -> Unpacked {
    let loader = PixbufLoader::new();
    let refused = std::rc::Rc::new(std::cell::Cell::new(false));
    let flag = refused.clone();
    loader.connect_size_prepared(move |loader, w, h| match pictures::decode_size(w, h, longest) {
        Some((w, h)) => loader.set_size(w, h),
        None => {
            flag.set(true);
            loader.set_size(1, 1);
        }
    });
    let written = loader.write(bytes);
    let closed = loader.close();
    if refused.get() {
        return Unpacked::TooLarge;
    }
    if written.is_err() || closed.is_err() {
        return Unpacked::Unreadable;
    }
    loader.pixbuf().map(Unpacked::Ok).unwrap_or(Unpacked::Unreadable)
}

/// Reads a file from disk for `prepare`. Refuses what is clearly not a picture or far too big.
pub fn read_file(path: &std::path::Path) -> Result<Vec<u8>, String> {
    let name = path.file_name().and_then(|n| n.to_str()).unwrap_or("");
    if !pictures::looks_like_a_picture(name) {
        return Err("Only pictures can be attached".to_owned());
    }
    match std::fs::metadata(path) {
        Ok(m) if m.len() > MAX_FILE => return Err("That picture is too large".to_owned()),
        Ok(_) => {}
        Err(_) => return Err("Could not read that picture".to_owned()),
    }
    std::fs::read(path).map_err(|_| "Could not read that picture".to_owned())
}

/// The size of a picture as it would be sent, for checks.
pub fn size(p: &Picture) -> Option<(i32, i32)> {
    let t = texture(p)?;
    Some((t.width(), t.height()))
}

fn texture(p: &Picture) -> Option<gdk::Texture> {
    let bytes = glib::base64_decode(&p.data);
    gdk::Texture::from_bytes(&glib::Bytes::from_owned(bytes)).ok()
}

thread_local! {
    /// Thumbnails already made, by a mark of the picture's data and the side: a row that is drawn again
    /// (and the strip above the box, redrawn on every pick) does not unpack them again.
    static THUMBS: std::cell::RefCell<Vec<(u64, i32, gdk::Texture)>> = const { std::cell::RefCell::new(Vec::new()) };
}

/// How many thumbnails are kept.
const THUMBS_KEPT: usize = 80;

/// A small square view of a picture with rounded corners: the middle of it, cut square. The
/// picture is unpacked on another thread and appears when it is ready; the frame has its size
/// from the start, so nothing moves.
pub fn thumb(p: &Picture, side: i32) -> gtk::Widget {
    let frame = gtk::Box::builder().halign(gtk::Align::Start).valign(gtk::Align::Start).overflow(gtk::Overflow::Hidden).build();
    frame.add_css_class("thumb");
    let image = gtk::Image::builder().pixel_size(side).build();
    let key = (mark(&p.data), side);
    let kept = THUMBS.with(|t| t.borrow().iter().find(|(k, s, _)| (*k, *s) == key).map(|(_, _, t)| t.clone()));
    match kept {
        Some(texture) => image.set_paintable(Some(&texture)),
        None => {
            let (picture, weak) = (p.clone(), image.downgrade());
            glib::spawn_future_local(async move {
                let made = gtk::gio::spawn_blocking(move || square(&picture, side * 2)).await.ok().flatten();
                let Some(texture) = made else { return };
                THUMBS.with(|t| {
                    let mut t = t.borrow_mut();
                    if t.len() >= THUMBS_KEPT {
                        t.remove(0);
                    }
                    t.push((key.0, key.1, texture.clone()));
                });
                if let Some(image) = weak.upgrade() {
                    image.set_paintable(Some(&texture));
                }
            });
        }
    }
    frame.append(&image);
    frame.upcast()
}

/// A number that tells one picture's data from another's without reading all of it: its
/// length and forty short samples spread over it.
fn mark(data: &str) -> u64 {
    use std::hash::{Hash, Hasher};
    let bytes = data.as_bytes();
    let mut h = std::collections::hash_map::DefaultHasher::new();
    bytes.len().hash(&mut h);
    let step = (bytes.len() / 40).max(1);
    for chunk in bytes.chunks(step) {
        chunk[..chunk.len().min(48)].hash(&mut h);
    }
    h.finish()
}

/// The middle square of a picture, `side` pixels wide, ready to draw. Safe on any thread.
fn square(p: &Picture, side: i32) -> Option<gdk::Texture> {
    small(&glib::base64_decode(&p.data), side)
}

/// A picture to look at: whole, the right way up, and no larger than a screen can show.
pub fn large(bytes: &[u8]) -> Option<gdk::Texture> {
    let Unpacked::Ok(pixbuf) = unpack(bytes, 4096) else { return None };
    Some(gdk::Texture::for_pixbuf(&pixbuf.apply_embedded_orientation().unwrap_or(pixbuf)))
}

/// The middle of a picture as a square.
pub fn small(bytes: &[u8], side: i32) -> Option<gdk::Texture> {
    // Unpacked so that the short side is still at least `side`: at most four times it.
    let Unpacked::Ok(pixbuf) = unpack(bytes, side * 4) else { return None };
    let edge = pixbuf.width().min(pixbuf.height());
    let middle = pixbuf.new_subpixbuf((pixbuf.width() - edge) / 2, (pixbuf.height() - edge) / 2, edge, edge);
    middle.scale_simple(side, side, InterpType::Bilinear).map(|p| gdk::Texture::for_pixbuf(&p))
}

/// A test picture of the given size: bands of colour, as PNG bytes.
pub fn sample_png(w: i32, h: i32) -> Vec<u8> {
    let Some(pixbuf) = Pixbuf::new(gtk::gdk_pixbuf::Colorspace::Rgb, false, 8, w, h) else { return Vec::new() };
    pixbuf.fill(0x2a6f97ff);
    let band = Pixbuf::new(gtk::gdk_pixbuf::Colorspace::Rgb, false, 8, w, (h / 3).max(1));
    if let Some(band) = band {
        band.fill(0xe9b949ff);
        band.copy_area(0, 0, w, (h / 3).max(1), &pixbuf, 0, h / 3);
    }
    pixbuf.save_to_bufferv("png", &[]).unwrap_or_default()
}
