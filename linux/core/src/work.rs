//! The rows of a conversation: work steps in a row fold into one, as on the phone
//! (`ChatLogic.segment`, `folded`, `workingMeta`, `cardRows`).

use std::collections::HashSet;

use crate::rich_sub::SubState;
use crate::steps::{self, Kind};
use crate::transcript::{Block, Ending, ItemRef, Step, StepState};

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
    /// Steps of the same turn that stand in lines above this one.
    pub before: usize,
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

/// A turn begins here.
fn is_user(i: &ItemRef) -> bool {
    matches!(i.block, Block::User { .. } | Block::Automation(_))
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
    // The live cards that no answer has stand after the work that made them.
    let (items, cards) = crate::chat_cards::loose(items, now);
    let (items, mut cards) = (items.as_ref(), cards.into_iter().peekable());
    let note = notes(items);
    let mut out: Vec<Row> = Vec::with_capacity(items.len());
    let mut i = 0;
    while i < items.len() {
        while let Some((_, card)) = cards.next_if(|c| c.0 <= i) {
            out.push(Row::Item(card));
        }
        if !is_step(&items[i]) {
            out.push(Row::Item(items[i].clone()));
            i += 1;
            continue;
        }
        let end = (i + 1..items.len()).find(|&j| !is_step(&items[j]) && !note[j]).unwrap_or(items.len());
        let run = items[i..end].to_vec();
        let state = if run.iter().any(at_work) || (now.saved && end == items.len()) { WorkState::Unknown } else { WorkState::Done };
        let before = out.iter().rev().take_while(|r| !matches!(r, Row::Item(i) if is_user(i))).map(|r| if let Row::Work(w) = r { w.count() } else { 0 }).sum();
        out.push(Row::Work(Work { key: format!("work:{}", items[i].key), items: run, state, before }));
        i = end;
    }
    out.extend(cards.map(|c| Row::Item(c.1)));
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

    fn count(&self) -> usize {
        self.items.iter().filter(|i| is_step(i)).count()
    }

    /// "4 steps".
    pub fn steps(&self) -> String {
        plural(self.count(), "step")
    }

    /// "1 failed", or nothing when all went well.
    pub fn errors(&self) -> Option<String> {
        Some(self.items.iter().filter(|i| failed(i)).count()).filter(|n| *n > 0).map(|n| format!("{n} failed"))
    }

    /// What happens now, or what was done: "Running tests · step 7", "Ran 6 commands, changed
    /// 2 files".
    pub fn says(&self) -> String {
        if self.state == WorkState::Live {
            let steps = self.before + self.count();
            let subs = self.items.iter().filter(|i| matches!(i.block, Block::Subagent(_)) && at_work(i)).count();
            let now = self.items.iter().rev().find_map(|i| if let Block::Step(s) = &i.block { at_work(i).then(|| steps::step_line(s)) } else { None });
            let now = if subs > 0 { format!("Working with {}", plural(subs, "subagent")) } else { now.unwrap_or_else(|| "Working".to_owned()) };
            return format!("{now} · step {steps}");
        }
        // Never more than what is known to have ended.
        let done: Vec<&Step> = self.items.iter().filter(|i| !at_work(i)).filter_map(|i| if let Block::Step(s) = &i.block { Some(s) } else { None }).collect();
        let n = |k: Kind| done.iter().filter(|s| steps::kind(s) == k).count();
        let files = |k: Kind| {
            let all: HashSet<Option<&str>> = done.iter().filter(|s| steps::kind(s) == k && s.state != StepState::Failed).map(|s| steps::file(s)).collect();
            all.len()
        };
        let subs = self.items.iter().filter(|i| matches!(i.block, Block::Subagent(_))).count();
        let all = [
            (n(Kind::Command), format!("ran {}", plural(n(Kind::Command), "command"))),
            (files(Kind::Change), format!("changed {}", plural(files(Kind::Change), "file"))),
            (subs, format!("asked {}", plural(subs, "subagent"))),
            (files(Kind::Read), format!("read {}", plural(files(Kind::Read), "file"))),
            (n(Kind::Look), "searched files".to_owned()),
            (n(Kind::Web), "looked on the web".to_owned()),
            (n(Kind::Other), format!("used {}", plural(n(Kind::Other), "tool"))),
        ];
        let said: Vec<String> = all.into_iter().filter(|a| a.0 > 0).map(|a| a.1).take(3).collect();
        if said.is_empty() {
            return format!("{} · {}", self.label(), self.steps());
        }
        steps::capital(&said.join(", "))
    }

    /// How long finished work took, from its first step to its last.
    pub fn took(&self) -> Option<String> {
        if self.state != WorkState::Done {
            return None;
        }
        let steps = || self.items.iter().filter_map(|i| if let Block::Step(s) = &i.block { Some(s) } else { None });
        // An end that is not known would make it look shorter than it was.
        steps().next_back()?.at.1?;
        steps::lasted(steps().filter_map(|s| s.at.1).max()? - steps().filter_map(|s| s.at.0).min()?)
    }

    /// The whole line, for a screen reader.
    pub fn line(&self) -> String {
        [Some(self.says()), self.took(), self.errors()].into_iter().flatten().collect::<Vec<_>>().join(", ")
    }

    /// The subagents at work: their cards stay in the chat, where they can be stopped.
    pub fn going(&self) -> Vec<ItemRef> {
        self.items.iter().filter(|i| self.state == WorkState::Live && at_work(i) && matches!(i.block, Block::Subagent(_))).cloned().collect()
    }

    /// The steps that failed.
    pub fn failures(&self) -> Vec<ItemRef> {
        self.items.iter().filter(|i| failed(i)).cloned().collect()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::transcript::Item;

    fn item(key: &str, block: Block) -> ItemRef {
        Item { key: key.into(), block, live: false, entry: String::new() }.into()
    }
    fn user(key: &str) -> ItemRef {
        item(key, Block::User { text: "Hi".into(), images: vec![], files: vec![] })
    }
    fn say(key: &str, text: &str, ending: Ending) -> ItemRef {
        item(key, Block::Text { text: text.into(), ending })
    }
    fn step(key: &str, state: StepState) -> ItemRef {
        item(key, Block::Step(Step { call_id: key.into(), name: "bash".into(), args: serde_json::Value::Null, state, result: String::new(), at: (None, None) }))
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
        assert_eq!(work(&r, 0).line(), "Ran 3 commands");
        assert!(work(&r, 0).going().is_empty());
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
    fn the_line_says_what_runs_and_only_while_the_run_goes_on() {
        let items = [user("u"), step("a", Done), step("b", Running)];
        let r = rows(&items, RUNNING);
        assert_eq!((work(&r, 0).label(), shape(&r)), ("Working", "u [a b]".to_owned()));
        assert_eq!(work(&r, 0).says(), "Running a command · step 2");
        // The steps of a turn are counted on, whatever is said between them.
        let more = [user("u"), step("a", Done), step("b", Done), say("x", "Now the shed.", Ending::Open), step("c", Running)];
        assert_eq!(work(&rows(&more, RUNNING), 1).says(), "Running a command · step 3");
        let next = [step("z", Done), user("u"), step("a", Running)];
        assert_eq!(work(&rows(&next, RUNNING), 1).says(), "Running a command · step 1");
        // Cut off, or a saved copy: nobody knows, so nothing claims to run.
        for now in [Now::default(), Now { running: true, waiting: false, saved: true }] {
            let r = rows(&items, now);
            assert_eq!(work(&r, 0).label(), "Work");
            // One command is known to have ended; of the other nothing is claimed.
            assert_eq!(work(&r, 0).says(), "Ran 1 command");
            assert_eq!(work(&rows(&items[2..], now), 0).says(), "Work · 1 step");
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
        assert_eq!(work(&r, 0).errors().as_deref(), Some("2 failed"));
        assert_eq!(work(&r, 0).line(), "Ran 3 commands, 2 failed");
        let r = rows(&[user("u"), step("a", Done), item("x:stopped", Block::Note("Stopped".into()))], Now::default());
        assert_eq!((work(&r, 0).label(), work(&r, 0).steps()), ("Work", "1 step".to_owned()));
    }

    #[test]
    fn a_group_keeps_its_key_while_it_grows() {
        let items: Vec<ItemRef> = (0..100).map(|i| step(&i.to_string(), Done)).collect();
        assert_eq!(work(&rows(&items[..5], RUNNING), 0).key, work(&rows(&items, Now::default()), 0).key);
    }

    #[test]
    fn done_work_is_told_by_what_it_did_and_how_long_it_took() {
        let of = |key: &str, name: &str, path: &str, state: StepState, at: (Option<i64>, Option<i64>)| {
            item(key, Block::Step(Step { call_id: key.into(), name: name.into(), args: serde_json::json!({"path": path}), state, result: String::new(), at }))
        };
        let items = [
            of("a", "bash", "", Done, (Some(1000), None)),
            of("b", "edit", "x", Done, (None, Some(4000))),
            of("c", "edit", "x", Done, (Some(5000), Some(6000))),
            of("d", "write", "y", Done, (Some(6000), Some(10_500))),
            of("e", "write", "z", Failed, (Some(10_600), Some(10_700))),
        ];
        assert_eq!(work(&rows(&items, Now::default()), 0).line(), "Ran 1 command, changed 2 files, 9 s, 1 failed");
        assert_eq!(work(&rows(&items, Now::default()), 0).failures().len(), 1);
        // While it runs, and without its last end, no time is told.
        assert_eq!(work(&rows(&items, RUNNING), 0).took(), None);
        assert_eq!(work(&rows(&items[..1], Now::default()), 0).took(), None);
    }

    #[test]
    fn subagents_at_work_stay_in_the_chat() {
        let sub = |key: &str, state: SubState| item(key, Block::Subagent(crate::rich_sub::Subagent { description: "x".into(), state, elapsed_ms: None, step: None, result: None, error: None }));
        let items = [sub("a", SubState::Done), sub("b", SubState::Running), sub("c", SubState::Queued)];
        let r = rows(&items, RUNNING);
        assert_eq!(work(&r, 0).says(), "Working with 2 subagents · step 3");
        assert_eq!(work(&r, 0).going().len(), 2);
        assert!(work(&rows(&items, Now::default()), 0).going().is_empty());
    }
}
