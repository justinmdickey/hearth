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
    let loader = PixbufLoader::new();
    let written = loader.write(bytes);
    let closed = loader.close();
    if written.is_err() || closed.is_err() {
        return Err(unreadable());
    }
    let pixbuf = loader.pixbuf().ok_or_else(unreadable)?;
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

/// A small square view of a picture with rounded corners: the middle of it, cut square.
pub fn thumb(p: &Picture, side: i32) -> gtk::Widget {
    let frame = gtk::Box::builder().halign(gtk::Align::Start).valign(gtk::Align::Start).overflow(gtk::Overflow::Hidden).build();
    frame.add_css_class("thumb");
    let image = gtk::Image::builder().pixel_size(side).build();
    if let Some(square) = square(p, side * 2) {
        image.set_paintable(Some(&gdk::Texture::for_pixbuf(&square)));
    }
    frame.append(&image);
    frame.upcast()
}

/// The middle square of a picture, `side` pixels wide.
fn square(p: &Picture, side: i32) -> Option<Pixbuf> {
    let loader = PixbufLoader::new();
    loader.write(&glib::base64_decode(&p.data)).ok()?;
    loader.close().ok()?;
    let pixbuf = loader.pixbuf()?;
    let edge = pixbuf.width().min(pixbuf.height());
    let middle = pixbuf.new_subpixbuf((pixbuf.width() - edge) / 2, (pixbuf.height() - edge) / 2, edge, edge);
    middle.scale_simple(side, side, InterpType::Bilinear)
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
