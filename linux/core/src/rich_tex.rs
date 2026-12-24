//! Formulas (`$$ … $$` and `$…$`), the same small part of TeX as the phone's `Tex.kt`. `None`
//! means "not a formula we understand": the source is shown as code.

#[derive(Clone, Debug, PartialEq)]
pub enum Tex {
    /// Letters and symbols; `upright` for numbers, operators and function names.
    Atom {
        text: String,
        upright: bool,
    },
    Frac(Vec<Tex>, Vec<Tex>),
    Root(Vec<Tex>, Option<Vec<Tex>>),
    Script {
        base: Vec<Tex>,
        sup: Option<Vec<Tex>>,
        sub: Option<Vec<Tex>>,
    },
    /// A gap, in ems.
    Space(f64),
}

const SYMBOLS: &[(&str, &str)] = &[
    ("alpha", "α"),
    ("beta", "β"),
    ("gamma", "γ"),
    ("delta", "δ"),
    ("epsilon", "ε"),
    ("varepsilon", "ε"),
    ("zeta", "ζ"),
    ("eta", "η"),
    ("theta", "θ"),
    ("iota", "ι"),
    ("kappa", "κ"),
    ("lambda", "λ"),
    ("mu", "μ"),
    ("nu", "ν"),
    ("xi", "ξ"),
    ("pi", "π"),
    ("rho", "ρ"),
    ("sigma", "σ"),
    ("tau", "τ"),
    ("phi", "φ"),
    ("varphi", "φ"),
    ("chi", "χ"),
    ("psi", "ψ"),
    ("omega", "ω"),
    ("Gamma", "Γ"),
    ("Delta", "Δ"),
    ("Theta", "Θ"),
    ("Lambda", "Λ"),
    ("Xi", "Ξ"),
    ("Pi", "Π"),
    ("Sigma", "Σ"),
    ("Phi", "Φ"),
    ("Psi", "Ψ"),
    ("Omega", "Ω"),
    ("cdot", "·"),
    ("times", "×"),
    ("div", "÷"),
    ("pm", "±"),
    ("mp", "∓"),
    ("leq", "≤"),
    ("le", "≤"),
    ("geq", "≥"),
    ("ge", "≥"),
    ("neq", "≠"),
    ("ne", "≠"),
    ("approx", "≈"),
    ("equiv", "≡"),
    ("infty", "∞"),
    ("sum", "∑"),
    ("prod", "∏"),
    ("int", "∫"),
    ("partial", "∂"),
    ("nabla", "∇"),
    ("to", "→"),
    ("rightarrow", "→"),
    ("leftarrow", "←"),
    ("Rightarrow", "⇒"),
    ("Leftrightarrow", "⇔"),
    ("in", "∈"),
    ("notin", "∉"),
    ("subset", "⊂"),
    ("cup", "∪"),
    ("cap", "∩"),
    ("forall", "∀"),
    ("exists", "∃"),
    ("ldots", "…"),
    ("cdots", "⋯"),
    ("degree", "°"),
    ("circ", "∘"),
    ("propto", "∝"),
    ("sim", "∼"),
    ("lt", "<"),
    ("gt", ">"),
    ("ll", "≪"),
    ("gg", "≫"),
    ("angle", "∠"),
    ("perp", "⊥"),
    ("emptyset", "∅"),
    ("neg", "¬"),
    ("land", "∧"),
    ("lor", "∨"),
];
const SLANTED: &[&str] = &["partial", "nabla", "alpha", "beta", "gamma", "delta", "epsilon", "theta", "lambda", "mu", "pi", "rho", "sigma", "tau", "phi", "omega"];
const UPRIGHT: &[&str] = &["sin", "cos", "tan", "cot", "sec", "csc", "log", "ln", "exp", "min", "max", "lim", "det", "gcd", "arcsin", "arccos", "arctan", "sinh", "cosh", "tanh", "mod", "sup", "inf"];
const IGNORED: &[&str] = &["left", "right", "big", "Big", "bigg", "displaystyle", "textstyle", "limits", "nolimits"];

pub fn parse(src: &str) -> Option<Vec<Tex>> {
    let s: Vec<char> = src.trim().chars().collect();
    if s.is_empty() || src.chars().count() > 2_000 {
        return None;
    }
    let mut p = P { s, i: 0, depth: 0 };
    let n = p.seq(None)?;
    (p.i == p.s.len()).then_some(n)
}

/// A one-line reading that flows with the text: x², a₁, (a)/(b), √(…).
pub fn line(nodes: &[Tex]) -> String {
    nodes
        .iter()
        .map(|n| match n {
            Tex::Atom { text, .. } => text.clone(),
            Tex::Frac(a, b) => format!("({})/({})", line(a), line(b)),
            Tex::Root(b, _) => format!("√({})", line(b)),
            Tex::Space(_) => " ".to_owned(),
            Tex::Script { base, sup, sub } => {
                let part = |p: &Option<Vec<Tex>>, from: &str, to: &str, mark: char| match p {
                    None => String::new(),
                    Some(p) => {
                        let t = line(p);
                        small(&t, from, to).unwrap_or_else(|| format!("{mark}({t})"))
                    }
                };
                line(base) + &part(sup, "0123456789+-=()ni", "⁰¹²³⁴⁵⁶⁷⁸⁹⁺⁻⁼⁽⁾ⁿⁱ", '^') + &part(sub, "0123456789+-=()aexij", "₀₁₂₃₄₅₆₇₈₉₊₋₌₍₎ₐₑₓᵢⱼ", '_')
            }
        })
        .collect()
}

fn small(t: &str, from: &str, to: &str) -> Option<String> {
    if t.is_empty() {
        return None;
    }
    t.chars().map(|c| from.chars().position(|f| f == if c == '−' { '-' } else { c }).and_then(|i| to.chars().nth(i))).collect()
}

/// Text with every `$formula$` in it replaced by its one-line reading. Money and code stay.
pub fn in_text(s: &str) -> String {
    if !s.contains('$') {
        return s.to_owned();
    }
    let c: Vec<char> = s.chars().collect();
    let (mut out, mut i) = (String::new(), 0);
    while i < c.len() {
        if c[i] == '`' {
            if let Some(e) = (i + 1..c.len()).find(|&e| c[e] == '`') {
                out.extend(&c[i..=e]);
                i = e + 1;
                continue;
            }
        }
        if c[i] == '$' {
            if let Some(e) = math_end(&c, i) {
                if let Some(n) = parse(&c[i + 1..e].iter().collect::<String>()) {
                    out.push_str(&line(&n));
                    i = e + 1;
                    continue;
                }
            }
        }
        out.push(c[i]);
        i += 1;
    }
    out
}

/// Where the formula opened at `i` ends. "$5 and $10" is not a formula.
fn math_end(c: &[char], i: usize) -> Option<usize> {
    let next = *c.get(i + 1)?;
    if next.is_whitespace() || next == '$' {
        return None;
    }
    let mut e = i + 1;
    while e < c.len() && c[e] != '$' {
        e += if c[e] == '\\' { 2 } else { 1 };
    }
    (e < c.len() && !c[e - 1].is_whitespace() && !c.get(e + 1).is_some_and(char::is_ascii_digit)).then_some(e)
}

struct P {
    s: Vec<char>,
    i: usize,
    depth: usize,
}

fn atom(text: impl Into<String>, upright: bool) -> Option<Option<Tex>> {
    Some(Some(Tex::Atom { text: text.into(), upright }))
}

impl P {
    /// Nodes up to `end` or the end of the text.
    fn seq(&mut self, end: Option<char>) -> Option<Vec<Tex>> {
        self.depth += 1;
        if self.depth > 40 {
            return None;
        }
        let mut out = Vec::new();
        while let Some(&c) = self.s.get(self.i) {
            if Some(c) == end {
                self.depth -= 1;
                return Some(out);
            }
            if c == '}' {
                return None;
            }
            if let Some(base) = self.unit()? {
                out.push(self.script(base)?);
            }
        }
        self.depth -= 1;
        end.is_none().then_some(out)
    }
    fn script(&mut self, base: Tex) -> Option<Tex> {
        let (mut sup, mut sub) = (None, None);
        while let Some(&c @ ('^' | '_')) = self.s.get(self.i) {
            self.i += 1;
            let arg = self.arg()?;
            let place = if c == '^' { &mut sup } else { &mut sub };
            if place.replace(arg).is_some() {
                return None;
            }
        }
        Some(if sup.is_none() && sub.is_none() { base } else { Tex::Script { base: vec![base], sup, sub } })
    }
    fn group(&mut self) -> Option<Vec<Tex>> {
        self.i += 1;
        let n = self.seq(Some('}'))?;
        self.i += 1;
        Some(n)
    }
    /// One group in braces, or one character or command.
    fn arg(&mut self) -> Option<Vec<Tex>> {
        if *self.s.get(self.i)? == '{' {
            return self.group();
        }
        self.depth += 1;
        if self.depth > 40 {
            return None;
        }
        let n = self.unit()?.map(|n| vec![n]);
        self.depth -= 1;
        n
    }
    /// The outer `None` is a mistake, the inner one something that draws nothing.
    fn unit(&mut self) -> Option<Option<Tex>> {
        let c = self.s[self.i];
        if c.is_whitespace() {
            self.i += 1;
            return Some(None);
        }
        if c == '{' {
            let mut n = self.group()?;
            return Some(Some(if n.len() == 1 { n.remove(0) } else { Tex::Script { base: n, sup: None, sub: None } }));
        }
        if c == '\\' {
            return self.command();
        }
        if c.is_ascii_digit() || c == '.' {
            let from = self.i;
            while self.s.get(self.i).is_some_and(|c| c.is_ascii_digit() || *c == '.') {
                self.i += 1;
            }
            return atom(self.s[from..self.i].iter().collect::<String>(), true);
        }
        self.i += 1;
        match c {
            c if c.is_alphabetic() => atom(c, false),
            '-' => atom("−", true),
            '*' => atom("∗", true),
            c if "+=<>()[]|!,;:/'".contains(c) => atom(c, true),
            _ => None,
        }
    }
    fn command(&mut self) -> Option<Option<Tex>> {
        self.i += 1;
        let c = *self.s.get(self.i)?;
        if !c.is_alphabetic() {
            self.i += 1;
            return match c {
                ',' | ';' | ':' | ' ' => Some(Some(Tex::Space(0.25))),
                '!' => Some(None),
                '{' | '}' | '%' | '$' | '&' | '#' | '_' => atom(c, true),
                '\\' => Some(Some(Tex::Space(0.5))),
                _ => None,
            };
        }
        let from = self.i;
        while self.s.get(self.i).is_some_and(|c| c.is_alphabetic()) {
            self.i += 1;
        }
        let name: String = self.s[from..self.i].iter().collect();
        let upto = |p: &P, close: char| (p.i..p.s.len()).find(|&e| p.s[e] == close);
        match name.as_str() {
            "frac" | "dfrac" | "tfrac" => {
                let a = self.arg()?;
                Some(Some(Tex::Frac(a, self.arg()?)))
            }
            "sqrt" => {
                let mut index = None;
                if self.s.get(self.i) == Some(&'[') {
                    self.i += 1;
                    let e = upto(self, ']')?;
                    index = Some(P { s: self.s[self.i..e].to_vec(), i: 0, depth: self.depth }.seq(None)?);
                    self.i = e + 1;
                }
                Some(Some(Tex::Root(self.arg()?, index)))
            }
            "text" | "mathrm" | "operatorname" | "mathbf" | "mathit" | "mathcal" | "mathbb" => {
                if self.s.get(self.i) != Some(&'{') {
                    return None;
                }
                let e = upto(self, '}')?;
                let t: String = self.s[self.i + 1..e].iter().collect();
                self.i = e + 1;
                atom(t, name != "mathit")
            }
            n if IGNORED.contains(&n) => Some(None),
            n if UPRIGHT.contains(&n) => atom(n, true),
            n => atom(SYMBOLS.iter().find(|s| s.0 == n)?.1, !SLANTED.contains(&n)),
        }
    }
}
