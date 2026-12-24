//! Colours and the stylesheet. This file is the only place a colour is written down; the
//! stylesheet (`assets/style.css`) has `{{placeholders}}` that are filled from the palette.
//! The values are the Justin Design System's, the same as the phone app's.

/// One theme's colours (hex).
pub struct Palette {
    pub bg: &'static str,
    pub surface: &'static str,
    pub raised: &'static str,
    pub hairline: &'static str,
    pub track: &'static str,
    pub text: &'static str,
    pub text2: &'static str,
    pub muted: &'static str,
    pub error: &'static str,
    pub success: &'static str,
    pub warning: &'static str,
    /// Neutral news, and the second colour of a chart.
    pub info: &'static str,
    /// The accent as a fill (Send, Connect, the live caret).
    pub accent: &'static str,
    /// The accent as text on the ground.
    pub accent_text: &'static str,
    /// Text on an accent fill.
    pub on_accent: &'static str,
    /// The wash behind the person's own messages.
    pub bubble: &'static str,
}

pub const DARK: Palette = Palette {
    bg: "#000000",
    surface: "#0E0E0E",
    raised: "#141414",
    hairline: "#1A1A1A",
    track: "#262626",
    text: "#F2F2F2",
    text2: "#A6A6A6",
    muted: "#8C8C8C",
    error: "#CF6679",
    success: "#22C55E",
    warning: "#F59E0B",
    info: "#3B82F6",
    accent: "#E9B949",
    accent_text: "#E9B949",
    on_accent: "#161616",
    bubble: "#141414",
};

pub const LIGHT: Palette = Palette {
    bg: "#F1F1EE",
    surface: "#F9F9F7",
    raised: "#FFFFFF",
    hairline: "#E4E4E0",
    track: "#D6D6D1",
    text: "#161616",
    text2: "#575757",
    muted: "#696969",
    error: "#B3261E",
    success: "#157A3C",
    warning: "#A3530A",
    info: "#1F5FCC",
    accent: "#E9B949",
    accent_text: "#8A6100",
    on_accent: "#161616",
    bubble: "#FFFFFF",
};

/// An accent color: its name, its fill, and its darker form for text on the light ground.
/// The same eight as the phone app.
pub const ACCENTS: [(&str, &str, &str); 8] = [
    ("Gold", "#E9B949", "#8A6100"),
    ("Orange", "#F08A4B", "#AC5002"),
    ("Red", "#E5646E", "#C53046"),
    ("Pink", "#E883B5", "#B0417D"),
    ("Purple", "#A98BFF", "#7950D2"),
    ("Blue", "#5B9BF5", "#1A68CC"),
    ("Teal", "#3CC4B5", "#03776D"),
    ("Green", "#6CC56F", "#017C1C"),
];

/// The name of the accent in use: `name` when it is one of the eight, else Gold.
pub fn accent_name(name: &str) -> &'static str {
    ACCENTS.iter().find(|a| a.0 == name).unwrap_or(&ACCENTS[0]).0
}

/// The palette for a theme.
pub fn palette(dark: bool) -> &'static Palette {
    if dark {
        &DARK
    } else {
        &LIGHT
    }
}

/// The accent's form for text and links in a theme.
pub fn accent_text(dark: bool, accent: &str) -> &'static str {
    // Gold is the palette's own.
    match ACCENTS.iter().skip(1).find(|a| a.0 == accent) {
        Some(&(_, fill, light_text)) => {
            if dark {
                fill
            } else {
                light_text
            }
        }
        None => palette(dark).accent_text,
    }
}

/// The stylesheet for a theme and an accent. `scale` sizes the few things GTK draws outside
/// the scaled window: tooltips and the menus of text fields.
pub fn css(dark: bool, accent: &str, scale: f64) -> String {
    let p = palette(dark);
    // Gold is the palette's own; another accent replaces the fill and the text form.
    let (fill, accent_text) = match ACCENTS.iter().skip(1).find(|a| a.0 == accent) {
        Some(&(_, fill, light_text)) => (fill, if dark { fill } else { light_text }),
        None => (p.accent, p.accent_text),
    };
    let mut css = concat!(include_str!("../assets/style.css"), include_str!("../assets/rich.css")).to_owned();
    css.push_str(&format!(".avatar.own {{ background: alpha({fill}, .22); color: {}; }}\n", if dark { fill } else { p.text }));
    // One class per accent, for the swatches in Settings and the pictures of the profiles.
    for (name, fill, _) in ACCENTS {
        let class = name.to_lowercase();
        css.push_str(&format!("button.swatch.{class} {{ background: {fill}; }}\n"));
        // No profile wears gold unless it is the app's own accent (`.avatar.own`).
        if name != "Gold" {
            css.push_str(&format!(".avatar.{class} {{ background: alpha({fill}, .22); color: {}; }}\n", if dark { fill } else { p.text }));
        }
    }
    for (key, value) in [
        ("bg", p.bg),
        ("surface", p.surface),
        ("raised", p.raised),
        ("hairline", p.hairline),
        ("track", p.track),
        ("text2", p.text2),
        ("text", p.text),
        ("muted", p.muted),
        ("error", p.error),
        ("success", p.success),
        ("warning", p.warning),
        ("info", p.info),
        ("accent_text", accent_text),
        ("on_accent", p.on_accent),
        ("accent", fill),
        ("bubble", p.bubble),
    ] {
        css = css.replace(&format!("{{{{{key}}}}}"), value);
    }
    css.replace("{{scale}}", &format!("{scale:.3}"))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn every_placeholder_is_filled_in_both_themes() {
        for dark in [true, false] {
            let css = css(dark, "", 1.0);
            assert!(!css.contains("{{"), "an unfilled placeholder is left: {}", css.split("{{").nth(1).unwrap_or("").chars().take(30).collect::<String>());
        }
    }

    #[test]
    fn an_accent_colors_fills_and_text() {
        assert_eq!((accent_name("nonsense"), accent_name("Blue")), ("Gold", "Blue"));
        assert!(css(true, "", 1.0).contains("background: #E9B949") && css(false, "", 1.0).contains("color: #8A6100"));
        let (dark, light) = (css(true, "Teal", 1.0), css(false, "Teal", 1.0));
        assert!(dark.contains(".accent-text { color: #3CC4B5; }") && light.contains(".accent-text { color: #03776D; }"));
        assert!(!dark.replace("button.swatch.gold { background: #E9B949; }", "").contains("#E9B949"), "no gold is left under another accent");
    }

    #[test]
    fn the_approved_values() {
        assert_eq!([DARK.bg, DARK.surface, DARK.raised, DARK.hairline], ["#000000", "#0E0E0E", "#141414", "#1A1A1A"]);
        assert_eq!([LIGHT.bg, LIGHT.surface, LIGHT.raised, LIGHT.hairline], ["#F1F1EE", "#F9F9F7", "#FFFFFF", "#E4E4E0"]);
        assert_eq!(DARK.accent, "#E9B949");
        assert_eq!(LIGHT.accent_text, "#8A6100");
    }
}
