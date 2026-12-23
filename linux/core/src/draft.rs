//! What happens to the message box when a message comes back.
//!
//! A message the server refused (or never answered) goes back into the box so it is not lost.
//! By then the person may have typed something else. The returned words go ABOVE whatever was
//! typed since, and nothing typed is ever dropped. If the message turns out to have arrived
//! after all, the returned words are taken out again so it is not sent twice.

/// The box after `returned` comes back, given what is in it now.
pub fn merge_returned(current: &str, returned: &str) -> String {
    let returned = returned.trim_end_matches('\n');
    if returned.trim().is_empty() {
        return current.to_owned();
    }
    if current.trim().is_empty() {
        return returned.to_owned();
    }
    // Already there (it came back twice, or the person never cleared it): leave the box alone.
    if current == returned || current.starts_with(&format!("{returned}\n")) {
        return current.to_owned();
    }
    format!("{returned}\n{current}")
}

/// The box after a returned message arrived after all: its words are removed if they are still
/// at the top untouched; anything else in the box stays.
pub fn retract_returned(current: &str, returned: &str) -> String {
    let returned = returned.trim_end_matches('\n');
    if returned.is_empty() {
        return current.to_owned();
    }
    if current == returned {
        return String::new();
    }
    match current.strip_prefix(&format!("{returned}\n")) {
        Some(rest) => rest.to_owned(),
        None => current.to_owned(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_returned_message_fills_an_empty_box() {
        assert_eq!(merge_returned("", "water the plants"), "water the plants");
        assert_eq!(merge_returned("  \n", "water the plants"), "water the plants");
    }

    #[test]
    fn it_goes_above_what_was_typed_since() {
        assert_eq!(merge_returned("and feed the cat", "water the plants"), "water the plants\nand feed the cat");
    }

    #[test]
    fn typing_that_happens_to_start_like_it_is_not_taken_for_an_echo() {
        // The phone once treated the returning words as an echo of typing and lost one of the two.
        assert_eq!(merge_returned("water", "water the plants"), "water the plants\nwater");
        assert_eq!(merge_returned("water the plants too", "water the plants"), "water the plants\nwater the plants too");
    }

    #[test]
    fn coming_back_twice_does_not_double_it() {
        let once = merge_returned("next thing", "water the plants");
        assert_eq!(merge_returned(&once, "water the plants"), once);
        assert_eq!(merge_returned("water the plants", "water the plants"), "water the plants");
    }

    #[test]
    fn nothing_returned_changes_nothing() {
        assert_eq!(merge_returned("typing", ""), "typing");
        assert_eq!(merge_returned("typing", " \n"), "typing");
    }

    #[test]
    fn a_message_that_arrived_after_all_is_taken_out_again() {
        assert_eq!(retract_returned("water the plants", "water the plants"), "");
        assert_eq!(retract_returned("water the plants\nnext thing", "water the plants"), "next thing");
    }

    #[test]
    fn retracting_never_removes_edited_text() {
        assert_eq!(retract_returned("water the plants today", "water the plants"), "water the plants today");
        assert_eq!(retract_returned("something else", "water the plants"), "something else");
        assert_eq!(retract_returned("", "water the plants"), "");
    }

    #[test]
    fn multi_line_messages_come_back_whole() {
        let msg = "line one\nline two";
        let merged = merge_returned("typed", msg);
        assert_eq!(merged, "line one\nline two\ntyped");
        assert_eq!(retract_returned(&merged, msg), "typed");
    }
}
