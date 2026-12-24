//! Assistant text (markdown) cut into blocks the screen can draw natively.
//!
//! No HTML is ever rendered: text becomes Pango markup made here from escaped text, code and
//! tables become their own blocks. Only `http`, `https` and `mailto` links and those to a chat (`links`) become links.
//! The parser is forgiving on purpose: it runs on half-finished text many times a second
//! while an answer streams, so an unclosed `**` or code fence must still read well.

/// One block of an answer.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum MdBlock {
    /// A paragraph, as Pango markup.
    Para(String),
    /// A heading (level 1 to 6), as Pango markup.
    Heading(u8, String),
    /// A code block with its language word (may be empty). An unclosed fence runs to the end.
    Code { lang: String, text: String },
    /// A list; every item is Pango markup, after a tab for each list it lies in. `start` is the
    /// first number of a numbered list.
    List { start: Option<u64>, items: Vec<String> },
    /// A table; every cell is Pango markup.
    Table { head: Vec<String>, rows: Vec<Vec<String>> },
    /// A quoted paragraph, as Pango markup.
    Quote(String),
    /// A horizontal rule.
    Rule,
}

/// Escapes text for Pango markup.
pub fn escape(s: &str) -> String {
    let mut out = String::with_capacity(s.len() + 8);
    for c in s.chars() {
        match c {
            '&' => out.push_str("&amp;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            '"' => out.push_str("&quot;"),
            '\'' => out.push_str("&#39;"),
            c => out.push(c),
        }
    }
    out
}

fn safe_link(url: &str) -> bool {
    if crate::links::chat_link(url).is_some() {
        return true;
    }
    let u = url.trim().to_ascii_lowercase();
    (u.starts_with("https://") || u.starts_with("http://") || u.starts_with("mailto:")) && !u.chars().any(|c| c.is_whitespace() || c.is_control())
}

/// One line of text with `**bold**`, `*italic*`, `` `code` ``, `~~struck~~` and `[links](https://…)` as Pango markup.
pub fn inline(text: &str) -> String {
    let chars: Vec<char> = text.chars().collect();
    // Where each mark was last looked for and what was found. A search that starts later and
    // not past that find has the same answer, so every mark walks the text once in all, and a
    // line of a thousand lone brackets costs a thousand steps, not a million.
    let mut found: Vec<(Vec<char>, usize, Option<usize>)> = Vec::new();
    let mut find = |from: usize, pat: &[char]| -> Option<usize> {
        if let Some((_, since, hit)) = found.iter().find(|(p, _, _)| p.as_slice() == pat) {
            if from >= *since && hit.map(|h| h >= from).unwrap_or(true) {
                return *hit;
            }
        }
        let hit = (from..chars.len().saturating_sub(pat.len() - 1)).find(|&i| chars[i..i + pat.len()] == *pat);
        match found.iter_mut().find(|(p, _, _)| p.as_slice() == pat) {
            Some(entry) => *entry = (pat.to_vec(), from, hit),
            None => found.push((pat.to_vec(), from, hit)),
        }
        hit
    };
    let mut out = String::new();
    let mut plain = String::new();
    let mut i = 0;
    // Open marks, innermost last: (the mark, the tag).
    let mut open: Vec<(&'static str, &'static str)> = Vec::new();
    let flush = |plain: &mut String, out: &mut String| {
        out.push_str(&escape(plain));
        plain.clear();
    };
    while i < chars.len() {
        let c = chars[i];
        let next = chars.get(i + 1).copied();
        if c == '\\' && next.map(|n| n.is_ascii_punctuation()).unwrap_or(false) {
            plain.push(next.unwrap());
            i += 2;
            continue;
        }
        if c == '`' {
            if let Some(end) = find(i + 1, &['`']) {
                flush(&mut plain, &mut out);
                let code: String = chars[i + 1..end].iter().collect();
                out.push_str(&format!("<tt>{}</tt>", escape(&code)));
                i = end + 1;
                continue;
            }
        }
        if c == '[' {
            // The label ends at the first `]`, and only a `(` right after it makes a link.
            if let Some(close) = find(i + 1, &[']']).filter(|c| chars.get(c + 1) == Some(&'(')) {
                if let Some(end) = find(close + 2, &[')']) {
                    let label: String = chars[i + 1..close].iter().collect();
                    let url: String = chars[close + 2..end].iter().collect();
                    if safe_link(&url) && !label.contains('\n') {
                        flush(&mut plain, &mut out);
                        out.push_str(&format!("<a href=\"{}\">{}</a>", escape(url.trim()), inline(&label)));
                        i = end + 1;
                        continue;
                    }
                }
            }
        }
        let mark: Option<(&'static str, &'static str, usize)> = if c == '*' && next == Some('*') {
            Some(("**", "b", 2))
        } else if c == '~' && next == Some('~') {
            Some(("~~", "s", 2))
        } else if c == '*' {
            Some(("*", "i", 1))
        } else if c == '_' {
            // An underscore inside a word (snake_case) is just an underscore.
            let before = i.checked_sub(1).map(|p| chars[p].is_alphanumeric()).unwrap_or(false);
            let after = next.map(|n| n.is_alphanumeric()).unwrap_or(false);
            if before && after {
                None
            } else {
                Some(("_", "i", 1))
            }
        } else {
            None
        };
        if let Some((m, tag, len)) = mark {
            if open.last().map(|(om, _)| *om == m).unwrap_or(false) {
                flush(&mut plain, &mut out);
                out.push_str(&format!("</{tag}>"));
                open.pop();
                i += len;
                continue;
            }
            // Open only when it closes later and is followed by something to mark.
            let pat: Vec<char> = m.chars().collect();
            let starts_text = chars.get(i + len).map(|n| !n.is_whitespace()).unwrap_or(false);
            if starts_text && !open.iter().any(|(om, _)| *om == m) && find(i + len + 1, &pat).is_some() {
                flush(&mut plain, &mut out);
                out.push_str(&format!("<{tag}>"));
                open.push((m, tag));
                i += len;
                continue;
            }
        }
        plain.push(c);
        i += 1;
    }
    flush(&mut plain, &mut out);
    while let Some((_, tag)) = open.pop() {
        out.push_str(&format!("</{tag}>"));
    }
    out
}

fn table_cells(line: &str) -> Vec<String> {
    let t = line.trim();
    let t = t.strip_prefix('|').unwrap_or(t);
    let t = t.strip_suffix('|').unwrap_or(t);
    t.split('|').map(|c| c.trim().to_owned()).collect()
}

fn is_table_rule(line: &str) -> bool {
    let t = line.trim();
    t.contains('-') && t.contains('|') && t.chars().all(|c| matches!(c, '|' | '-' | ':' | ' '))
}

fn list_item(line: &str) -> Option<(Option<u64>, &str)> {
    let t = line.trim_start();
    for bullet in ["- ", "* ", "+ "] {
        if let Some(rest) = t.strip_prefix(bullet) {
            return Some((None, rest));
        }
    }
    let digits = t.chars().take_while(|c| c.is_ascii_digit()).count();
    if digits > 0 && digits <= 9 {
        let rest = &t[digits..];
        if let Some(rest) = rest.strip_prefix(". ").or_else(|| rest.strip_prefix(") ")) {
            return Some((t[..digits].parse().ok(), rest));
        }
    }
    None
}

fn item_markup(text: &str) -> String {
    if let Some(rest) = text.strip_prefix("[ ] ") {
        format!("☐ {}", inline(rest))
    } else if let Some(rest) = text.strip_prefix("[x] ").or_else(|| text.strip_prefix("[X] ")) {
        format!("☑ {}", inline(rest))
    } else {
        inline(text)
    }
}

/// How deep an item lies in other lists, by the indents of the ones it is in.
fn depth(line: &str, indents: &mut Vec<usize>) -> usize {
    let indent = line.chars().take_while(|c| c.is_whitespace()).map(|c| if c == '\t' { 4 } else { 1 }).sum();
    while indents.last().is_some_and(|i| *i > indent) {
        indents.pop();
    }
    if indents.last().is_none_or(|i| *i < indent) {
        indents.push(indent);
    }
    indents.len() - 1
}

/// Cuts an answer into blocks.
pub fn parse(text: &str) -> Vec<MdBlock> {
    let lines: Vec<&str> = text.lines().collect();
    let mut indents = Vec::new();
    let mut out = Vec::new();
    let mut para: Vec<&str> = Vec::new();
    let flush = |para: &mut Vec<&str>, out: &mut Vec<MdBlock>| {
        if !para.is_empty() {
            out.push(MdBlock::Para(para.iter().map(|l| inline(l.trim())).collect::<Vec<_>>().join("\n")));
            para.clear();
        }
    };
    let mut i = 0;
    while i < lines.len() {
        let line = lines[i];
        let t = line.trim();
        if let Some(fence) = ["```", "~~~"].into_iter().find(|f| t.starts_with(f)) {
            flush(&mut para, &mut out);
            let lang = t[3..].trim().to_owned();
            let mut body = Vec::new();
            i += 1;
            while i < lines.len() && !lines[i].trim_start().starts_with(fence) {
                body.push(lines[i]);
                i += 1;
            }
            i += 1; // the closing fence, when there is one
            out.push(MdBlock::Code { lang, text: body.join("\n") });
            continue;
        }
        if t.is_empty() {
            flush(&mut para, &mut out);
            i += 1;
            continue;
        }
        if list_item(line).is_none() {
            indents.clear();
        }
        let hashes = t.chars().take_while(|c| *c == '#').count();
        if (1..=6).contains(&hashes) && t[hashes..].starts_with(' ') {
            flush(&mut para, &mut out);
            out.push(MdBlock::Heading(hashes as u8, inline(t[hashes..].trim().trim_end_matches('#').trim())));
            i += 1;
            continue;
        }
        if t.len() >= 3 && (t.chars().all(|c| c == '-') || t.chars().all(|c| c == '*') || t.chars().all(|c| c == '_')) {
            flush(&mut para, &mut out);
            out.push(MdBlock::Rule);
            i += 1;
            continue;
        }
        if t.starts_with('|') && lines.get(i + 1).map(|l| is_table_rule(l)).unwrap_or(false) {
            flush(&mut para, &mut out);
            let head: Vec<String> = table_cells(t).iter().map(|c| inline(c)).collect();
            let mut rows = Vec::new();
            i += 2;
            while i < lines.len() && lines[i].trim().starts_with('|') {
                let mut cells: Vec<String> = table_cells(lines[i]).iter().map(|c| inline(c)).collect();
                cells.resize(head.len(), String::new());
                rows.push(cells);
                i += 1;
            }
            out.push(MdBlock::Table { head, rows });
            continue;
        }
        if let Some(rest) = t.strip_prefix('>') {
            flush(&mut para, &mut out);
            let mut quoted = vec![rest.trim()];
            i += 1;
            while i < lines.len() && lines[i].trim().starts_with('>') {
                quoted.push(lines[i].trim()[1..].trim());
                i += 1;
            }
            out.push(MdBlock::Quote(quoted.iter().map(|l| inline(l)).collect::<Vec<_>>().join("\n")));
            continue;
        }
        if let Some((number, first)) = list_item(line) {
            flush(&mut para, &mut out);
            let mut items = vec![(depth(line, &mut indents), first.to_owned())];
            i += 1;
            while i < lines.len() {
                let l = lines[i];
                if let Some((n, rest)) = list_item(l) {
                    if n.is_some() != number.is_some() {
                        break;
                    }
                    items.push((depth(l, &mut indents), rest.to_owned()));
                } else if !l.trim().is_empty() && l.starts_with(' ') {
                    // A continuation line of the item above.
                    let last = &mut items.last_mut().unwrap().1;
                    last.push(' ');
                    last.push_str(l.trim());
                } else {
                    break;
                }
                i += 1;
            }
            out.push(MdBlock::List { start: number, items: items.iter().map(|(deep, t)| "\t".repeat(*deep) + &item_markup(t)).collect() });
            continue;
        }
        para.push(line);
        i += 1;
    }
    flush(&mut para, &mut out);
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use pretty_assertions::assert_eq;

    #[test]
    fn only_an_address_of_a_chat_is_a_link_of_the_app() {
        assert!(safe_link("hearth://chat/c1/m1"));
        assert!(!safe_link("hearth://app/x") && !safe_link("hearth://chat/") && !safe_link("hearth:settings"));
    }

    #[test]
    fn text_is_escaped_so_markup_from_the_server_is_never_live() {
        assert_eq!(inline("a < b & <b>c</b>"), "a &lt; b &amp; &lt;b&gt;c&lt;/b&gt;");
        assert_eq!(inline("`<script>`"), "<tt>&lt;script&gt;</tt>");
    }

    #[test]
    fn emphasis_code_and_strike() {
        assert_eq!(inline("take the **14mm** lens"), "take the <b>14mm</b> lens");
        assert_eq!(inline("*really* and _truly_"), "<i>really</i> and <i>truly</i>");
        assert_eq!(inline("**bold with *nested* italics**"), "<b>bold with <i>nested</i> italics</b>");
        assert_eq!(inline("~~old~~ new"), "<s>old</s> new");
        assert_eq!(inline("run `ls -la` now"), "run <tt>ls -la</tt> now");
    }

    #[test]
    fn half_finished_marks_read_as_plain_text() {
        // What a streaming answer looks like a moment before the closing mark arrives.
        assert_eq!(inline("take the **14m"), "take the **14m");
        assert_eq!(inline("run `ls"), "run `ls");
        assert_eq!(inline("a [link](https://exa"), "a [link](https://exa");
        assert_eq!(inline("2 * 3 = 6"), "2 * 3 = 6");
    }

    #[test]
    fn underscores_inside_words_stay() {
        assert_eq!(inline("call read_file_now here"), "call read_file_now here");
        assert_eq!(inline("\\*not italic\\*"), "*not italic*");
    }

    #[test]
    fn only_web_and_mail_links_become_links() {
        assert_eq!(inline("[docs](https://example.com/a?b=1&c=2)"), "<a href=\"https://example.com/a?b=1&amp;c=2\">docs</a>");
        assert_eq!(inline("[x](javascript:alert(1))"), "[x](javascript:alert(1))");
        assert_eq!(inline("[x](file:///etc/passwd)"), "[x](file:///etc/passwd)");
        assert_eq!(inline("[**bold** link](mailto:someone@example.com)"), "<a href=\"mailto:someone@example.com\"><b>bold</b> link</a>");
    }

    #[test]
    fn markup_always_closes_what_it_opens() {
        for s in ["**a *b** c*", "*a **b* c**", "_a ~~b_ c~~", "**a", "*a* **b** `c` ~~d~~ [e](https://example.com)"] {
            let m = inline(s);
            for tag in ["b", "i", "s", "tt", "a"] {
                let opens = m.matches(&format!("<{tag}>")).count() + m.matches(&format!("<{tag} ")).count();
                assert_eq!(opens, m.matches(&format!("</{tag}>")).count(), "{s} -> {m}");
            }
        }
    }

    #[test]
    fn paragraphs_headings_rules_and_quotes() {
        let blocks = parse("# Title\n\nFirst line\nsecond line\n\n---\n\n> quoted **text**\n> more");
        assert_eq!(blocks, vec![MdBlock::Heading(1, "Title".into()), MdBlock::Para("First line\nsecond line".into()), MdBlock::Rule, MdBlock::Quote("quoted <b>text</b>\nmore".into()),]);
    }

    #[test]
    fn code_blocks_keep_their_text_exactly() {
        let blocks = parse("Before\n\n```kotlin\nfun a() =\n    b < c && **d**\n```\nAfter");
        assert_eq!(blocks, vec![MdBlock::Para("Before".into()), MdBlock::Code { lang: "kotlin".into(), text: "fun a() =\n    b < c && **d**".into() }, MdBlock::Para("After".into()),]);
    }

    #[test]
    fn an_unclosed_code_block_runs_to_the_end() {
        assert_eq!(parse("```sh\necho hi\n# not a head"), vec![MdBlock::Code { lang: "sh".into(), text: "echo hi\n# not a head".into() }]);
        assert_eq!(parse("```"), vec![MdBlock::Code { lang: "".into(), text: "".into() }]);
    }

    #[test]
    fn lists_numbered_and_not_with_checkboxes() {
        let blocks = parse("1. Clean the chain\n2. Check the pads\n   on both wheels\n\n- [ ] flour\n- [x] butter\n- plain");
        assert_eq!(
            blocks,
            vec![MdBlock::List { start: Some(1), items: vec!["Clean the chain".into(), "Check the pads on both wheels".into()] }, MdBlock::List { start: None, items: vec!["☐ flour".into(), "☑ butter".into(), "plain".into()] },]
        );
    }

    #[test]
    fn tables_become_tables_and_short_rows_are_padded() {
        let blocks = parse("| Lens | View |\n|---|---|\n| 14mm | **114°** |\n| 24mm |\nAfter");
        assert_eq!(blocks, vec![MdBlock::Table { head: vec!["Lens".into(), "View".into()], rows: vec![vec!["14mm".into(), "<b>114°</b>".into()], vec!["24mm".into(), "".into()]] }, MdBlock::Para("After".into()),]);
        // A pipe line with no rule under it is just text (the table is still arriving).
        assert_eq!(parse("| Lens | View |"), vec![MdBlock::Para("| Lens | View |".into())]);
    }

    #[test]
    fn nothing_and_blank_lines_make_no_blocks() {
        assert!(parse("").is_empty());
        assert!(parse("\n\n  \n").is_empty());
    }

    // Review finding 15: marks that never close must not make the work grow with the square
    // of the length.
    #[test]
    fn many_unclosed_marks_stay_fast_and_read_the_same() {
        assert_eq!(inline("a [ b [ c ` d * e ** f"), "a [ b [ c ` d * e ** f");
        assert_eq!(inline("[x] then `z` and [y](https://example.com) [w]"), "[x] then <tt>z</tt> and <a href=\"https://example.com\">y</a> [w]");
        assert_eq!(inline("*a* [ *b* [ `c` ["), "<i>a</i> [ <i>b</i> [ <tt>c</tt> [");
        let brackets = "[a ".repeat(100_000);
        let mixed = "[ ` * ** ~~ _ ".repeat(40_000);
        let began = std::time::Instant::now();
        assert_eq!(inline(&brackets), brackets);
        assert!(!inline(&mixed).is_empty());
        assert!(began.elapsed() < std::time::Duration::from_secs(5), "took {:?}", began.elapsed());
    }
}
