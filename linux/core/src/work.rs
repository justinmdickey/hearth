//! The rows of a conversation: work steps in a row fold into one, as on the phone
//! (`ChatLogic.segment`, `folded`, `workingMeta`, `cardRows`).

use crate::rich_sub::SubState;
use crate::transcript::{Block, Ending, ItemRef, StepState};

/// Assistant words this long or longer are an answer, never a note between steps.
pub const FOLD_MAX: usize = 300;
/// So many rows of an opened group are drawn at first; the rest waits behind a press.
pub const PAGE: usize = 40;

/// What is known about a run of work.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum WorkState {
    /// Still going.
    Live,
    /// Cut off, or a saved copy that cannot say.
    Unknown,
    /// Finished.
    Done,
}

/// Steps, and the short notes between them.
#[derive(Clone, Debug, PartialEq)]
pub struct Work {
    pub key: String,
    pub items: Vec<ItemRef>,
    pub state: WorkState,
}

/// One row of the page.
#[derive(Clone, Debug, PartialEq)]
pub enum Row {
    Item(ItemRef),
    Work(Work),
}

/// What the chat says about its run right now.
#[derive(Clone, Copy, Debug, Default)]
pub struct Now {
    /// A run goes on.
    pub running: bool,
    /// The run paused while subagents still work.
    pub waiting: bool,
    /// A saved copy: what it shows as going on may be over.
    pub saved: bool,
}

fn is_step(i: &ItemRef) -> bool {
    matches!(i.block, Block::Step(_) | Block::Subagent(_))
}

fn is_user(i: &ItemRef) -> bool {
    matches!(i.block, Block::User { .. })
}

fn at_work(i: &ItemRef) -> bool {
    match &i.block {
        Block::Step(s) => s.state == StepState::Running,
        Block::Subagent(s) => matches!(s.state, SubState::Queued | SubState::Running),
        _ => false,
    }
}

fn failed(i: &ItemRef) -> bool {
    match &i.block {
        Block::Step(s) => s.state == StepState::Failed,
        Block::Subagent(s) => s.state == SubState::Failed,
        _ => false,
    }
}

fn was_stopped(i: &ItemRef) -> bool {
    match &i.block {
        Block::Text { ending, .. } => *ending == Ending::Stopped,
        Block::Note(_) => i.key.ends_with(":stopped"),
        _ => false,
    }
}

/// Marks the texts that are only notes between steps. The last text of a turn, a long one, one
/// that holds a card and one that ended the turn are answers. (Old chats marked every text as
/// the end of its turn: there only the length counts.)
fn notes(items: &[ItemRef]) -> Vec<bool> {
    let mut out = vec![false; items.len()];
    let mut a = 0;
    while a < items.len() {
        let b = (a + 1..items.len()).find(|&i| is_user(&items[i])).unwrap_or(items.len());
        let texts: Vec<usize> = (a..b).filter(|&i| matches!(&items[i].block, Block::Text { text, ending } if !text.trim().is_empty() && *ending != Ending::Failed)).collect();
        if let (Some(last_step), Some(&last_text)) = ((a..b).rfind(|&i| is_step(&items[i])), texts.last()) {
            let mid: Vec<usize> = texts.into_iter().filter(|&i| i < last_step && i != last_text).collect();
            let ended = |i: usize| matches!(items[i].block, Block::Text { ending: Ending::End, .. });
            let nameless = items[a..b].iter().any(|i| matches!(&i.block, Block::Step(s) if s.name.is_empty()));
            let old = nameless || mid.iter().filter(|&&i| ended(i)).count() >= 3;
            for i in mid {
                if let Block::Text { text, .. } = &items[i].block {
                    out[i] = !items[i].live && text.chars().count() < FOLD_MAX && !text.contains("```") && (old || !ended(i));
                }
            }
        }
        a = b;
    }
    out
}

/// The rows of a conversation, oldest first.
pub fn rows(items: &[ItemRef], now: Now) -> Vec<Row> {
    let note = notes(items);
    let mut out: Vec<Row> = Vec::with_capacity(items.len());
    let mut i = 0;
    while i < items.len() {
        if !is_step(&items[i]) {
            out.push(Row::Item(items[i].clone()));
            i += 1;
            continue;
        }
        let end = (i + 1..items.len()).find(|&j| !is_step(&items[j]) && !note[j]).unwrap_or(items.len());
        let run = items[i..end].to_vec();
        let state = if run.iter().any(at_work) || (now.saved && end == items.len()) { WorkState::Unknown } else { WorkState::Done };
        out.push(Row::Work(Work { key: format!("work:{}", items[i].key), items: run, state }));
        i = end;
    }
    // Work right before the place where the person stopped it was stopped, not finished.
    let mut last: Option<usize> = None;
    for n in 0..out.len() {
        match &out[n] {
            Row::Work(_) => last = Some(n),
            Row::Item(i) if is_user(i) => last = None,
            Row::Item(i) if was_stopped(i) => {
                if let Some(Row::Work(w)) = last.take().and_then(|n| out.get_mut(n)) {
                    w.state = WorkState::Unknown;
                }
            }
            _ => {}
        }
    }
    // The newest work of a run that goes on.
    if (now.running || now.waiting) && !now.saved {
        let newest = out.iter().rposition(|r| matches!(r, Row::Work(_)));
        let user = out.iter().rposition(|r| matches!(r, Row::Item(i) if is_user(i)));
        if let Some(Row::Work(w)) = newest.filter(|n| user.is_none_or(|u| u < *n)).map(|n| &mut out[n]) {
            if now.running || w.items.iter().any(at_work) {
                w.state = WorkState::Live;
            }
        }
    }
    out
}

fn plural(n: usize, word: &str) -> String {
    format!("{n} {word}{}", if n == 1 { "" } else { "s" })
}

impl Work {
    /// "Working" only while the run goes on, "Work" when that is not known, else "Work done".
    pub fn label(&self) -> &'static str {
        match self.state {
            WorkState::Live => "Working",
            WorkState::Unknown => "Work",
            WorkState::Done => "Work done",
        }
    }

    /// "4 steps".
    pub fn steps(&self) -> String {
        plural(self.items.iter().filter(|i| is_step(i)).count(), "step")
    }

    /// "1 error", or nothing when all went well.
    pub fn errors(&self) -> Option<String> {
        Some(self.items.iter().filter(|i| failed(i)).count()).filter(|n| *n > 0).map(|n| plural(n, "error"))
    }

    /// The whole line, for a screen reader.
    pub fn line(&self) -> String {
        [Some(self.label().to_owned()), Some(self.steps()), self.errors()].into_iter().flatten().collect::<Vec<_>>().join(", ")
    }

    /// What is drawn under the line, and how many earlier rows are not: all of it when open (the
    /// newest `shown`), else only what is going on right now.
    pub fn drawn(&self, open: bool, shown: usize) -> (Vec<ItemRef>, usize) {
        if open {
            let hidden = self.items.len().saturating_sub(shown.max(1));
            return (self.items[hidden..].to_vec(), hidden);
        }
        let going = self.items.iter().filter(|i| self.state == WorkState::Live && at_work(i));
        (going.cloned().collect(), 0)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::transcript::{Item, Step};

    fn item(key: &str, block: Block) -> ItemRef {
        Item { key: key.into(), block, live: false, entry: String::new() }.into()
    }
    fn user(key: &str) -> ItemRef {
        item(key, Block::User { text: "Hi".into(), images: vec![] })
    }
    fn say(key: &str, text: &str, ending: Ending) -> ItemRef {
        item(key, Block::Text { text: text.into(), ending })
    }
    fn step(key: &str, state: StepState) -> ItemRef {
        item(key, Block::Step(Step { call_id: key.into(), name: "bash".into(), args: serde_json::Value::Null, state, result: String::new() }))
    }
    /// `u` a message, `[a b]` a fold.
    fn shape(rows: &[Row]) -> String {
        let one = |r: &Row| match r {
            Row::Item(i) => i.key.clone(),
            Row::Work(w) => format!("[{}]", w.items.iter().map(|i| i.key.as_str()).collect::<Vec<_>>().join(" ")),
        };
        rows.iter().map(one).collect::<Vec<_>>().join(" ")
    }
    fn work(rows: &[Row], n: usize) -> &Work {
        rows.iter().filter_map(|r| if let Row::Work(w) = r { Some(w) } else { None }).nth(n).expect("a fold")
    }
    use StepState::{Done, Failed, Running};
    const RUNNING: Now = Now { running: true, waiting: false, saved: false };

    #[test]
    fn finished_steps_and_the_notes_between_them_are_one_line() {
        let items = [user("u"), say("hello", "Let me look.", Ending::Open), step("a", Done), step("b", Done), say("n", "Now the other file.", Ending::Open), step("c", Done), say("answer", "All good.", Ending::End)];
        let r = rows(&items, Now::default());
        assert_eq!(shape(&r), "u hello [a b n c] answer");
        assert_eq!(work(&r, 0).line(), "Work done, 3 steps");
        assert_eq!(work(&r, 0).drawn(false, PAGE).0.len(), 0);
        assert_eq!(work(&r, 0).drawn(true, PAGE).0.len(), 4);
    }

    #[test]
    fn an_answer_never_folds() {
        let long = "word ".repeat(70);
        let card = "```card\nA: b\n```";
        for text in [(long.as_str(), Ending::Open), (card, Ending::Open), ("Short, but it ended the turn.", Ending::End)] {
            let items = [user("u"), step("a", Done), say("x", text.0, text.1), step("b", Done), say("end", "Done.", Ending::End)];
            assert_eq!(shape(&rows(&items, Now::default())), "u [a] x [b] end", "{}", text.0);
        }
        // The last words of a turn stay out even when a step came after them.
        let items = [user("u"), step("a", Done), say("x", "Almost.", Ending::Open), step("b", Done), user("u2")];
        assert_eq!(shape(&rows(&items, Now::default())), "u [a] x [b] u2");
        // Old chats ended the turn with every text.
        let e = Ending::End;
        let items = [step("a", Done), say("1", "x", e), step("b", Done), say("2", "x", e), step("c", Done), say("3", "x", e), step("d", Done), say("end", "x", e)];
        assert_eq!(shape(&rows(&items, Now::default())), "[a 1 b 2 c 3 d] end");
    }

    #[test]
    fn a_running_step_stays_in_sight_and_only_while_the_run_goes_on() {
        let items = [user("u"), step("a", Done), step("b", Running)];
        let r = rows(&items, RUNNING);
        assert_eq!((work(&r, 0).label(), shape(&r)), ("Working", "u [a b]".to_owned()));
        assert_eq!(work(&r, 0).drawn(false, PAGE).0.iter().map(|i| i.key.as_str()).collect::<Vec<_>>(), ["b"]);
        // Cut off, or a saved copy: nobody knows, so nothing claims to run.
        for now in [Now::default(), Now { running: true, waiting: false, saved: true }] {
            let r = rows(&items, now);
            assert_eq!(work(&r, 0).label(), "Work");
            assert!(work(&r, 0).drawn(false, PAGE).0.is_empty());
        }
        // Between two steps of a run it is still working; an earlier turn is not.
        let items = [user("u"), step("a", Done), user("u2"), step("b", Done)];
        let r = rows(&items, RUNNING);
        assert_eq!((work(&r, 0).label(), work(&r, 1).label()), ("Work done", "Working"));
        let r = rows(&items[..3], RUNNING);
        assert_eq!(work(&r, 0).label(), "Work done");
    }

    #[test]
    fn a_failed_step_is_told_in_the_line_and_a_stopped_run_is_not_done() {
        let r = rows(&[user("u"), step("a", Failed), step("b", Done), step("c", Failed)], Now::default());
        assert_eq!(work(&r, 0).errors().as_deref(), Some("2 errors"));
        assert_eq!(work(&r, 0).line(), "Work done, 3 steps, 2 errors");
        let r = rows(&[user("u"), step("a", Done), item("x:stopped", Block::Note("Stopped".into()))], Now::default());
        assert_eq!((work(&r, 0).label(), work(&r, 0).steps()), ("Work", "1 step".to_owned()));
    }

    #[test]
    fn a_long_fold_opens_its_newest_rows_first() {
        let items: Vec<ItemRef> = (0..100).map(|i| step(&i.to_string(), Done)).collect();
        let r = rows(&items, Now::default());
        let (drawn, hidden) = work(&r, 0).drawn(true, PAGE);
        assert_eq!((drawn.len(), hidden, drawn[0].key.as_str()), (40, 60, "60"));
        // The key stays the same while the run grows.
        assert_eq!(work(&rows(&items[..5], RUNNING), 0).key, work(&r, 0).key);
    }
}
