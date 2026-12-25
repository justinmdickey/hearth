//! Charts and the ring of a meter. The value under the pointer, or the one picked with the arrow
//! keys, is written beside it.

use std::cell::{Cell, RefCell};
use std::rc::Rc;

use adw::prelude::*;
use gtk::{gdk, glib};

use hearth_core::rich_axis;
use hearth_core::rich_blocks::{with_unit, Chart, ChartKind};
use hearth_core::rich_copy::{chart_rows, tabbed};

use super::rich::{column, words, Env};
use super::rich_draw::{faded, set_color, At, Canvas, Pen};
use super::rich_pick::Whole;

const TEXT: f64 = 14.0;
const SMALL: f64 = 12.0;
/// The height of a chart with columns or lines, without its labels.
const PLOT: f32 = 190.0;

/// The values of one label: "30 · 20 · 50%".
fn values_of(c: &Chart, row: usize) -> String {
    let show = |v: Option<f64>, unit: &str| v.map(|v| with_unit(v, unit)).unwrap_or_else(|| "—".to_owned());
    if let [one] = c.series.as_slice() {
        return show(one.values[row], &c.unit);
    }
    if hearth_core::rich_pieces::money(&c.unit) {
        return c.series.iter().map(|s| show(s.values[row], &c.unit)).collect::<Vec<_>>().join(" · ");
    }
    // Money with words behind the sign: the sign at every value, the words once ("$650 · $487 per month").
    if let Some((sign, rest)) = hearth_core::rich_pieces::money_parts(&c.unit) {
        return c.series.iter().map(|s| show(s.values[row], sign)).collect::<Vec<_>>().join(" · ") + if rest.starts_with('/') { "" } else { " " } + rest;
    }
    let tail = if c.unit.is_empty() { String::new() } else { with_unit(0.0, &c.unit).trim_start_matches('0').to_owned() };
    c.series.iter().map(|s| show(s.values[row], "")).collect::<Vec<_>>().join(" · ") + &tail
}

fn reference_line(c: &Chart) -> Option<String> {
    let (v, label) = c.reference.as_ref()?;
    Some(format!("{} {}", if label.is_empty() { "Reference" } else { label }, with_unit(*v, &c.unit)))
}

/// All of a chart in words, for a screen reader.
fn spoken(c: &Chart) -> String {
    let mut out = vec![if c.kind == ChartKind::Bar { "Bar chart".to_owned() } else { "Line chart".to_owned() }];
    if c.series.len() > 1 {
        out.push(c.series.iter().map(|s| s.name.as_str()).collect::<Vec<_>>().join(", "));
    }
    out.extend((0..c.labels.len()).map(|r| format!("{} {}", c.labels[r], values_of(c, r))));
    out.extend(reference_line(c));
    out.join(". ")
}

/// Where the parts of a chart lie for its size.
struct Plan {
    /// Horizontal bars: the widths of the label and value columns, and whether both stand on a
    /// line above the bars.
    label: f32,
    value: f32,
    above: bool,
    /// How much of the room it takes: the values stand right beside bars that end earlier.
    wide: f32,
}

/// The longest a horizontal bar gets. A longer one is no easier to read.
const BAR: f32 = 640.0;
const ROW: f32 = 30.0;
const ROW_ABOVE: f32 = 46.0;

fn plan(on: &Canvas, c: &Chart, width: f32) -> Plan {
    let widest = |all: &mut dyn Iterator<Item = String>| all.map(|t| on.width_of(&t, TEXT)).fold(0.0, f32::max).ceil();
    let label = widest(&mut c.labels.iter().cloned());
    let value = widest(&mut (0..c.labels.len()).map(|r| values_of(c, r)));
    let above = label > width * 0.45 || value > width * 0.4;
    Plan { label: label.min(width * 0.45), value, above, wide: taken(width, label, value, above) }
}

fn taken(width: f32, label: f32, value: f32, above: bool) -> f32 {
    width.min(if above { BAR } else { label + 12.0 + BAR + 12.0 + value })
}

/// A chart as it is shown: without the series that are hidden, on a scale of its own. How it is
/// drawn is told by all of it, so nothing turns over when a series goes.
struct Seen {
    all: Chart,
    now: Chart,
    /// The place of each shown series among all: its color.
    hue: Vec<usize>,
}

impl Seen {
    fn new(all: &Chart, hidden: &[usize]) -> Seen {
        let hue: Vec<usize> = (0..all.series.len()).filter(|i| !hidden.contains(i)).collect();
        let now = Chart { series: hue.iter().map(|i| all.series[*i].clone()).collect(), ..all.clone() };
        Seen { all: all.clone(), now, hue }
    }
}

fn sideways(c: &Chart) -> bool {
    c.kind == ChartKind::Bar && (c.stacked || c.series.len() == 1)
}

/// Bars of several series side by side, each with its own bar.
fn grouped(c: &Chart) -> bool {
    c.kind == ChartKind::Bar && !c.stacked && c.series.len() > 1
}

/// Whether the bars lie down at this width: always for one series or a pile; for groups when a
/// label would not fit under its group uncut (`rich_pieces::bars_upright`).
fn lies(on: &Canvas, seen: &Seen, width: f32) -> bool {
    let c = &seen.all;
    if !grouped(c) {
        return sideways(c);
    }
    let labels: Vec<f64> = c.labels.iter().map(|l| f64::from(on.width_of(l, SMALL))).collect();
    !hearth_core::rich_pieces::bars_upright(&labels, f64::from(Plot::new(on, c, width).w))
}

/// The height of one row of lying bars: a group has one thin bar a series.
fn row_height(seen: &Seen, above: bool) -> f32 {
    (if above { ROW_ABOVE } else { ROW }) + if grouped(&seen.all) { (seen.now.series.len() - 1) as f32 * 11.0 } else { 0.0 }
}

fn dashed(pen: &Pen, from: (f32, f32), to: (f32, f32)) {
    pen.lines(|cr| {
        set_color(cr, &pen.c.muted);
        cr.set_line_width(1.0);
        cr.set_dash(&[6.0, 5.0], 0.0);
        cr.move_to(from.0.into(), from.1.into());
        cr.line_to(to.0.into(), to.1.into());
        let _ = cr.stroke();
    });
}

fn draw_sideways(pen: &Pen, seen: &Seen, pick: Option<usize>) {
    let c = &seen.now;
    let p = plan(pen.on, c, pen.w);
    let group = grouped(&seen.all);
    let total = |r: usize| {
        let all = c.series.iter().filter_map(|s| s.values[r]).map(f64::abs);
        if group {
            all.fold(0.0, f64::max)
        } else {
            all.sum::<f64>()
        }
    };
    let top = (0..c.labels.len()).map(total).chain(c.reference.iter().map(|r| r.0.abs())).fold(0.0, f64::max);
    let top = if top > 0.0 { top } else { 1.0 };
    let (x0, x1) = if p.above { (0.0, p.wide) } else { (p.label + 12.0, p.wide - p.value - 12.0) };
    let (room, row) = ((x1 - x0).max(10.0), row_height(seen, p.above));
    let more = row - if p.above { ROW_ABOVE } else { ROW };
    for (r, label) in c.labels.iter().enumerate() {
        let dim = pick.is_some_and(|n| n != r);
        let y = r as f32 * row;
        let (text_y, bar_y) = if p.above { (y + 12.0, y + 32.0 + more / 2.0) } else { (y + row / 2.0, y + row / 2.0) };
        let most = if p.above { p.wide - p.value - 12.0 } else { p.label + 1.0 };
        pen.text(label, 0.0, text_y, TEXT, false, At::Left, Some(most), if dim { &pen.c.muted } else { &pen.c.text2 });
        pen.text(&values_of(c, r), p.wide, text_y, TEXT, false, At::Right, None, if dim { &pen.c.muted } else { &pen.c.text });
        let mut x = x0;
        let shown = c.series.iter().enumerate().filter_map(|(i, s)| Some((i, s.values[r]?)));
        for (i, v) in shown {
            if group {
                // One thin bar a series, one under the other, each from the same start.
                let w = ((v.abs() / top) as f32 * room).clamp(room * 0.02, room);
                let color = if v < 0.0 { pen.c.error } else { pen.c.series(seen.hue[i]) };
                pen.rect(x0, bar_y - more / 2.0 - 4.0 + i as f32 * 11.0, w, 8.0, 4.0, &faded(color, if dim { 0.4 } else { 1.0 }));
                continue;
            }
            // A value is never invisible; a part of a pile leaves a thin gap to the next.
            let least = if c.series.len() == 1 { room * 0.02 } else { 1.0 };
            let w = ((v.abs() / top) as f32 * room).clamp(least, room);
            let color = if v < 0.0 { pen.c.error } else { pen.c.series(seen.hue[i]) };
            let gap = if c.series.len() > 1 && w > 4.0 { 2.0 } else { 0.0 };
            pen.rect(x, bar_y - 5.0, w - gap, 10.0, if c.series.len() == 1 { 5.0 } else { 3.0 }, &faded(color, if dim { 0.4 } else { 1.0 }));
            x += w;
        }
    }
    if let Some((v, _)) = &c.reference {
        let x = x0 + (v.abs() / top) as f32 * room;
        dashed(pen, (x, 0.0), (x, c.labels.len() as f32 * row));
    }
}

/// The plot of a chart with a value axis: where it begins and how values become heights.
struct Plot {
    x: f32,
    w: f32,
    ticks: Vec<f64>,
}

impl Plot {
    fn new(on: &Canvas, c: &Chart, width: f32) -> Plot {
        let ticks = rich_axis::scale(c);
        let axis = rich_axis::labels(c, &ticks).iter().map(|t| on.width_of(t, SMALL)).fold(0.0, f32::max).ceil();
        let x = axis + 10.0;
        Plot { x, w: (width - x - 6.0).max(20.0), ticks }
    }
    fn y(&self, v: f64) -> f32 {
        let (lo, hi) = (self.ticks[0], self.ticks[self.ticks.len() - 1]);
        8.0 + PLOT - (PLOT as f64 * (v - lo) / (hi - lo)) as f32
    }
    /// The middle of the nth label's place.
    fn at(&self, c: &Chart, n: usize) -> f32 {
        let count = c.labels.len();
        if c.kind == ChartKind::Line {
            let inset = 6.0;
            self.x + inset + if count <= 1 { self.w / 2.0 - inset } else { (self.w - 2.0 * inset) * n as f32 / (count - 1) as f32 }
        } else {
            self.x + self.w * (n as f32 + 0.5) / count as f32
        }
    }
    fn nearest(&self, c: &Chart, x: f32) -> usize {
        (0..c.labels.len()).min_by(|a, b| (self.at(c, *a) - x).abs().total_cmp(&(self.at(c, *b) - x).abs())).unwrap_or(0)
    }
}

fn draw_upright(pen: &Pen, seen: &Seen, pick: Option<usize>) {
    let c = &seen.now;
    let p = Plot::new(pen.on, c, pen.w);
    let n = c.labels.len();
    for (t, label) in p.ticks.iter().zip(rich_axis::labels(c, &p.ticks)) {
        let y = p.y(*t);
        pen.rect(p.x, y - 0.5, p.w, 1.0, 0.0, if *t == 0.0 { &pen.c.track } else { &pen.c.hairline });
        pen.text(&label, p.x - 10.0, y, SMALL, false, At::Right, None, &pen.c.muted);
    }
    // As many labels as fit without touching, the first always, evenly apart.
    let widest = c.labels.iter().map(|l| pen.on.width_of(l, SMALL)).fold(0.0, f32::max).min(110.0);
    let apart = if n > 1 { p.at(c, 1) - p.at(c, 0) } else { p.w };
    let every = ((widest + 10.0) / apart).ceil().max(1.0) as usize;
    let mut end = f32::MIN;
    for i in (0..n).step_by(every) {
        let (x, half) = (p.at(c, i), pen.on.width_of(&c.labels[i], SMALL).min(110.0) / 2.0);
        // At an edge a label is moved in; one that would then touch the one before is left out.
        let x = x.min(pen.w - half).max(half);
        if x - half < end {
            continue;
        }
        end = x + half + 4.0;
        let color = if pick.is_some_and(|k| k != i) { &pen.c.muted } else { &pen.c.text2 };
        pen.text(&c.labels[i], x, p.y(p.ticks[0]) + 16.0, SMALL, false, At::Middle, Some((apart * every as f32 - 4.0).clamp(20.0, 110.0)), color);
    }
    if c.kind == ChartKind::Bar {
        let (group, k) = (p.w / n as f32, c.series.len() as f32);
        let gap = 2.0;
        let bar = ((group * 0.72 - gap * (k - 1.0)) / k).clamp(1.0, 26.0);
        for (i, s) in c.series.iter().enumerate() {
            for (r, v) in s.values.iter().enumerate().filter_map(|(r, v)| Some((r, (*v)?))) {
                let x = p.at(c, r) - (bar * k + gap * (k - 1.0)) / 2.0 + i as f32 * (bar + gap);
                let (top, h) = (p.y(v.max(0.0)), (p.y(v) - p.y(0.0)).abs().max(1.0));
                let color = if v < 0.0 { pen.c.error } else { pen.c.series(seen.hue[i]) };
                pen.rect(x, top, bar, h, 3.0, &faded(color, if pick.is_some_and(|k| k != r) { 0.35 } else { 1.0 }));
            }
        }
    } else {
        if let Some(k) = pick {
            pen.rect(p.at(c, k) - 0.5, 8.0, 1.0, PLOT, 0.0, &pen.c.muted);
        }
        pen.lines(|cr| {
            cr.set_line_width(2.0);
            cr.set_line_join(gtk::cairo::LineJoin::Round);
            cr.set_line_cap(gtk::cairo::LineCap::Round);
            for (i, s) in c.series.iter().enumerate() {
                set_color(cr, &pen.c.series(seen.hue[i]));
                let mut down = false;
                for (r, v) in s.values.iter().enumerate() {
                    // A missing value is a gap in the line, not a zero.
                    match v {
                        Some(v) if down => cr.line_to(p.at(c, r).into(), p.y(*v).into()),
                        Some(v) => cr.move_to(p.at(c, r).into(), p.y(*v).into()),
                        None => {}
                    }
                    down = v.is_some();
                }
                let _ = cr.stroke();
                for (r, v) in s.values.iter().enumerate().filter_map(|(r, v)| Some((r, (*v)?))) {
                    let radius = if pick == Some(r) {
                        5.0
                    // One reading between two gaps has no line to it: only its dot says it is there.
                    } else if n <= 16 || (r == 0 || s.values[r - 1].is_none()) && s.values.get(r + 1).is_none_or(Option::is_none) {
                        3.0
                    } else {
                        1.0
                    };
                    cr.arc(p.at(c, r).into(), p.y(v).into(), radius, 0.0, std::f64::consts::TAU);
                    let _ = cr.fill();
                }
            }
        });
    }
    if let Some((v, _)) = &c.reference {
        dashed(pen, (p.x, p.y(*v)), (p.x + p.w, p.y(*v)));
    }
    if let Some(k) = pick {
        tag(pen, seen, k, p.at(c, k));
    }
}

/// The picked values in a small box beside their place, never over the edge.
fn tag(pen: &Pen, seen: &Seen, k: usize, x: f32) {
    let c = &seen.now;
    let show = |v: Option<f64>| v.map(|v| with_unit(v, &c.unit)).unwrap_or_else(|| "—".to_owned());
    let lines: Vec<(String, String)> = c.series.iter().map(|s| (if c.series.len() > 1 { s.name.clone() } else { String::new() }, show(s.values[k]))).collect();
    let width = |t: &str| pen.on.width_of(t, SMALL);
    let names = lines.iter().map(|l| width(&l.0)).fold(0.0, f32::max).min(140.0);
    let values = lines.iter().map(|l| width(&l.1)).fold(0.0, f32::max) + 4.0;
    let dots = if c.series.len() > 1 { 14.0 } else { 0.0 };
    let middle = if names > 0.0 { 14.0 } else { 0.0 };
    let w = (dots + names + middle + values).max(width(&c.labels[k]).min(190.0) + 4.0) + 20.0;
    let h = 30.0 + lines.len() as f32 * 18.0;
    let left = if x + 12.0 + w <= pen.w { x + 12.0 } else { (x - 12.0 - w).max(0.0) };
    let y = 12.0;
    pen.rect(left - 1.0, y - 1.0, w + 2.0, h + 2.0, 9.0, &pen.c.track);
    pen.rect(left, y, w, h, 8.0, &pen.c.raised);
    pen.text(&c.labels[k], left + 10.0, y + 14.0, SMALL, true, At::Left, Some(w - 16.0), &pen.c.text);
    for (i, (name, value)) in lines.iter().enumerate() {
        let ly = y + 33.0 + i as f32 * 18.0;
        if dots > 0.0 {
            pen.rect(left + 10.0, ly - 4.0, 8.0, 8.0, 4.0, &pen.c.series(seen.hue[i]));
            pen.text(name, left + 24.0, ly, SMALL, false, At::Left, Some(names + 2.0), &pen.c.text2);
        }
        pen.text(value, left + w - 10.0, ly, SMALL, false, At::Right, None, &pen.c.text);
    }
}

/// The arrow keys' next pick among `n`.
fn step(pick: Option<usize>, n: usize, forward: bool) -> Option<usize> {
    match (pick, forward) {
        (None, true) => Some(0),
        (None, false) => n.checked_sub(1),
        (Some(k), true) => Some((k + 1).min(n.saturating_sub(1))),
        (Some(k), false) => Some(k.saturating_sub(1)),
    }
}

/// `key` names it for what is remembered while the app runs.
pub fn chart(env: &Rc<Env>, c: &Chart, key: &str) -> gtk::Widget {
    let key = format!("{key}#hide");
    let hidden: Vec<usize> = env.recall(&key).unwrap_or_default().split(',').filter_map(|i| i.parse().ok()).filter(|i| *i < c.series.len()).collect();
    let seen = Rc::new(RefCell::new(Seen::new(c, &hidden)));
    let hidden = Rc::new(RefCell::new(hidden));
    let c = Rc::new(c.clone());
    let pick: Rc<Cell<Option<usize>>> = Rc::default();
    let (c1, c2, p2) = (seen.clone(), seen.clone(), pick.clone());
    let height = move |on: &Canvas, w: i32| {
        let seen = c1.borrow();
        if lies(on, &seen, w as f32) {
            (seen.now.labels.len() as f32 * row_height(&seen, plan(on, &seen.now, w as f32).above)) as i32
        } else {
            PLOT as i32 + 36
        }
    };
    let canvas = Canvas::new(&spoken(&seen.borrow().now), (200, 640), height, move |pen| {
        let seen = c2.borrow();
        if lies(pen.on, &seen, pen.w) {
            draw_sideways(pen, &seen, p2.get());
        } else {
            draw_upright(pen, &seen, p2.get());
        }
    });
    canvas.set_focusable(true);
    let set = {
        let (weak, seen, pick) = (canvas.downgrade(), seen.clone(), pick.clone());
        move |now: Option<usize>| {
            let Some(canvas) = weak.upgrade().filter(|_| pick.get() != now) else { return };
            pick.set(now);
            let c = &seen.borrow().now;
            let said = now.map(|k| format!("{} {}", c.labels[k], values_of(c, k))).unwrap_or_else(|| spoken(c));
            canvas.update_property(&[gtk::accessible::Property::Label(&said)]);
            canvas.queue_draw();
        }
    };
    let motion = gtk::EventControllerMotion::new();
    let (weak, c3, s) = (canvas.downgrade(), seen.clone(), set.clone());
    motion.connect_motion(move |_, x, y| {
        let Some(on) = weak.upgrade() else { return };
        let w = on.width() as f32;
        let seen = c3.borrow();
        let c = &seen.now;
        s(Some(if lies(&on, &seen, w) {
            let row = row_height(&seen, plan(&on, c, w).above);
            ((y as f32 / row).max(0.0) as usize).min(c.labels.len() - 1)
        } else {
            Plot::new(&on, c, w).nearest(c, x as f32)
        }));
    });
    let s = set.clone();
    motion.connect_leave(move |_| s(None));
    canvas.add_controller(motion);
    let keys = gtk::EventControllerKey::new();
    let (n, s) = (c.labels.len(), set.clone());
    keys.connect_key_pressed(move |_, key, _, _| {
        let next = match key {
            gdk::Key::Right | gdk::Key::Down => step(pick.get(), n, true),
            gdk::Key::Left | gdk::Key::Up => step(pick.get(), n, false),
            gdk::Key::Escape if pick.get().is_some() => None,
            _ => return glib::Propagation::Proceed,
        };
        s(next);
        glib::Propagation::Stop
    });
    canvas.add_controller(keys);
    let focus = gtk::EventControllerFocus::new();
    focus.connect_leave(move |_| set(None));
    canvas.add_controller(focus);

    let out = column(8);
    if c.series.len() > 1 {
        let legend = adw::WrapBox::builder().child_spacing(16).line_spacing(0).accessible_role(gtk::AccessibleRole::Group).build();
        legend.add_css_class("legend");
        let mut all = Vec::new();
        for (i, s) in c.series.iter().enumerate() {
            let one = gtk::Box::builder().spacing(6).build();
            let dot = Canvas::new("", (8, 8), |_, _| 8, move |pen| pen.rect(0.0, 0.0, 8.0, 8.0, 4.0, &pen.c.series(i)));
            dot.set_valign(gtk::Align::Center);
            one.append(&dot);
            let name = gtk::Label::builder().label(s.name.as_str()).ellipsize(gtk::pango::EllipsizeMode::End).max_width_chars(30).build();
            one.append(&name);
            let b = gtk::Button::builder().child(&one).build();
            b.add_css_class("series");
            b.update_property(&[gtk::accessible::Property::Label(&s.name)]);
            legend.append(&b);
            all.push(b);
        }
        let show = {
            let (buttons, names) = (all.iter().map(|b| b.downgrade()).collect::<Vec<_>>(), c.series.iter().map(|s| s.name.clone()).collect::<Vec<_>>());
            move |hidden: &[usize]| {
                for (i, b) in buttons.iter().enumerate() {
                    let (Some(b), on) = (b.upgrade(), !hidden.contains(&i)) else { continue };
                    if on {
                        b.remove_css_class("gone");
                    } else {
                        b.add_css_class("gone");
                    }
                    b.set_tooltip_text(Some(&format!("{} {}", if on { "Hide" } else { "Show" }, names[i])));
                    b.update_state(&[gtk::accessible::State::Pressed(if on { gtk::AccessibleTristate::True } else { gtk::AccessibleTristate::False })]);
                }
            }
        };
        show(&hidden.borrow());
        let show = Rc::new(show);
        for (i, b) in all.iter().enumerate() {
            let (env, key, c, seen, hidden, show, canvas) = (env.clone(), key.clone(), c.clone(), seen.clone(), hidden.clone(), show.clone(), canvas.downgrade());
            b.connect_clicked(move |_| {
                let next = rich_axis::hide(&hidden.borrow(), i, c.series.len());
                env.remember(&key, next.iter().map(usize::to_string).collect::<Vec<_>>().join(","));
                seen.replace(Seen::new(&c, &next));
                show(&next);
                hidden.replace(next);
                if let Some(canvas) = canvas.upgrade() {
                    canvas.update_property(&[gtk::accessible::Property::Label(&spoken(&seen.borrow().now))]);
                    canvas.queue_resize();
                    canvas.queue_draw();
                }
            });
        }
        out.append(&legend);
    }
    // The words of a unit are said once above an upright plot; its ticks carry the bare numbers.
    let once = hearth_core::rich_pieces::axis_unit(&c.unit).1;
    if !sideways(&c) && !once.is_empty() {
        out.append(&words(once, &["small", "muted"]));
    }
    out.append(&Whole::new(&canvas, tabbed(&chart_rows(&c))));
    if let Some(line) = reference_line(&c) {
        out.append(&words(&format!("┄ {line}"), &["small", "muted"]));
    }
    out.upcast()
}

/// A ring filled to `part`, with its value in the middle.
pub fn ring(part: f64, value: &str, color: impl Fn(&Pen) -> gdk::RGBA + 'static) -> Canvas {
    let text = value.to_owned();
    let c = Canvas::new(
        value,
        (68, 68),
        |_, _| 68,
        move |pen| {
            let (r, middle) = (pen.w.min(pen.h) / 2.0 - 4.0, (pen.w / 2.0, pen.h / 2.0));
            pen.lines(|cr| {
                use std::f64::consts::{FRAC_PI_2, TAU};
                cr.set_line_width(6.0);
                cr.set_line_cap(gtk::cairo::LineCap::Round);
                set_color(cr, &pen.c.track);
                cr.arc(middle.0.into(), middle.1.into(), r.into(), 0.0, TAU);
                let _ = cr.stroke();
                if part > 0.0 {
                    set_color(cr, &color(pen));
                    cr.arc(middle.0.into(), middle.1.into(), r.into(), -FRAC_PI_2, -FRAC_PI_2 + TAU * part.min(1.0));
                    let _ = cr.stroke();
                }
            });
            pen.text(&text, middle.0, middle.1, 13.0, true, At::Middle, Some(pen.w - 16.0), &pen.c.text);
        },
    );
    c.set_valign(gtk::Align::Center);
    c
}

/// A bar filled to `part`, with a mark (a limit) at `mark`.
pub fn bar(name: &str, part: f64, mark: Option<f64>, color: impl Fn(&Pen) -> gdk::RGBA + 'static) -> Canvas {
    Canvas::new(
        name,
        (60, 200),
        |_, _| 16,
        move |pen| {
            pen.rect(0.0, 3.0, pen.w, 10.0, 5.0, &pen.c.track);
            if part > 0.0 {
                pen.rect(0.0, 3.0, (pen.w * part.min(1.0) as f32).max(10.0), 10.0, 5.0, &color(pen));
            }
            if let Some(m) = mark {
                pen.rect((pen.w * m as f32 - 2.0).clamp(0.0, pen.w - 2.0), 0.0, 2.0, 16.0, 1.0, &pen.c.text);
            }
        },
    )
}

#[cfg(test)]
mod tests {
    use super::*;
    use hearth_core::rich_blocks::Series;

    fn made(kind: ChartKind, all: &[(&str, &[Option<f64>])], unit: &str, reference: Option<(f64, String)>) -> Chart {
        let labels = (0..all[0].1.len()).map(|i| format!("L{i}")).collect();
        Chart { kind, labels, series: all.iter().map(|(n, v)| Series { name: (*n).to_owned(), values: v.to_vec() }).collect(), unit: unit.to_owned(), stacked: false, reference }
    }

    #[test]
    fn a_bar_keeps_a_readable_length_with_its_value_beside_it() {
        assert_eq!(taken(1100.0, 90.0, 40.0, false), 90.0 + 12.0 + 640.0 + 12.0 + 40.0);
        assert_eq!(taken(1100.0, 700.0, 40.0, true), 640.0);
        assert_eq!(taken(380.0, 90.0, 40.0, false), 380.0);
    }

    #[test]
    fn a_chart_is_spoken_with_all_its_values() {
        let c = made(ChartKind::Line, &[("In", &[Some(18.0), None]), ("Out", &[Some(2.5), Some(-1.0)])], "°", Some((20.0, "target".into())));
        assert_eq!(spoken(&c), "Line chart. In, Out. L0 18 · 2.5°. L1 — · -1°. target 20°");
        let c = made(ChartKind::Bar, &[("", &[Some(1200.0)])], "GB", Some((5.0, String::new())));
        assert_eq!(rich_axis::scale(&c), [0.0, 500.0, 1000.0, 1500.0]);
        assert!(spoken(&c).ends_with("Reference 5 GB"), "{}", spoken(&c));
    }

    #[test]
    fn empty_and_flat_charts_still_have_a_scale() {
        let ends = |v: &[Option<f64>]| {
            let t = rich_axis::scale(&made(ChartKind::Bar, &[("", v)], "", None));
            (t[0], t[t.len() - 1])
        };
        assert_eq!(ends(&[None, None]), (0.0, 1.0));
        assert_eq!(ends(&[Some(0.0)]), (0.0, 1.0));
        assert_eq!(ends(&[Some(-4.0)]), (-4.0, 0.0));
    }

    #[test]
    fn arrow_keys_stay_on_the_chart() {
        assert_eq!((step(None, 3, true), step(None, 3, false), step(Some(2), 3, true), step(Some(0), 3, false)), (Some(0), Some(2), Some(2), Some(0)));
    }
}
