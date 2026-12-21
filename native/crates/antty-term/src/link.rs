//! 点到的链接：OSC 8 超链接由 libghostty 记在格子上（[`crate::Terminal::link_at`] 先查它），
//! 没有时在这一行（连同软换行接上的前后几行）的文字里找普通网址。
//!
//! 这里是找网址的纯函数，按字符（不是字节）下标算。网址只认 ASCII：中文紧贴着网址写（「见https://x.com。」）
//! 时不会把中文和全角标点吞进去。

/// 认的开头。`www.` 开头的补成 https。
const SCHEMES: [&str; 5] = ["https://", "http://", "ftp://", "file://", "mailto:"];

/// 能出现在网址里的字符：ASCII 可见字符，去掉引号、尖括号、反引号和几个 URL 里不该裸写的符号
fn url_char(c: char) -> bool {
    c.is_ascii_graphic() && !matches!(c, '<' | '>' | '"' | '\'' | '`' | '{' | '}' | '|' | '\\' | '^')
}

fn starts_with(chars: &[char], at: usize, s: &str) -> bool {
    let mut i = at;
    for p in s.chars() {
        match chars.get(i) {
            Some(&c) if c.eq_ignore_ascii_case(&p) => i += 1,
            _ => return false,
        }
    }
    true
}

/// `chars` 里第 `at` 个字符所在的网址（已补好 https://）；不在网址上返回 None。
#[cfg(test)]
pub fn find_url(chars: &[char], at: usize) -> Option<String> {
    find_url_span(chars, at).map(|(_, _, url)| url)
}

/// 同 [`find_url`]，另给出网址在 `chars` 里的范围 `[start, end)`（长按选中整条网址用）
pub fn find_url_span(chars: &[char], at: usize) -> Option<(usize, usize, String)> {
    if !chars.get(at).copied().is_some_and(url_char) {
        return None;
    }
    // 这个字符所在的一段连续的网址字符
    let mut s = at;
    while s > 0 && url_char(chars[s - 1]) {
        s -= 1;
    }
    let mut e = at + 1;
    while e < chars.len() && url_char(chars[e]) {
        e += 1;
    }
    // 在 [s, at] 里从右往左找开头：一段里有两个网址时取点到的那个
    let mut found: Option<(usize, usize)> = None; // (开头, 协议长度)
    for p in (s..=at).rev() {
        if let Some(scheme) = SCHEMES.iter().find(|sc| starts_with(chars, p, sc)) {
            found = Some((p, scheme.chars().count()));
            break;
        }
        // www. 前面不能是字母数字（「awww.x」不算）
        if starts_with(chars, p, "www.") && (p == s || !chars[p - 1].is_ascii_alphanumeric()) {
            found = Some((p, 4));
            break;
        }
    }
    let (start, prefix) = found?;
    // 网址往后延伸到下一个开头之前（「https://a.comhttps://b.com」这种少见，但别连成一个）
    let mut end = e;
    for p in (start + prefix)..e {
        if SCHEMES.iter().any(|sc| starts_with(chars, p, sc)) {
            end = p;
            break;
        }
    }
    // 去掉句末标点和没配对的右括号（「(见 https://x.com/a_(b))。」）
    while let Some(&last) = chars[start..end].last() {
        let count = |c: char| chars[start..end].iter().filter(|&&x| x == c).count();
        let trim = match last {
            '.' | ',' | ';' | ':' | '!' | '?' => true,
            ')' => count(')') > count('('),
            ']' => count(']') > count('['),
            _ => false,
        };
        if !trim {
            break;
        }
        end -= 1;
    }
    // 协议后面要有东西，点到的字符要在网址里
    if end <= start + prefix || at >= end {
        return None;
    }
    let url: String = chars[start..end].iter().collect();
    let url = if url.len() >= 4 && url[..4].eq_ignore_ascii_case("www.") {
        format!("https://{url}")
    } else {
        url
    };
    Some((start, end, url))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn at(text: &str, needle: &str) -> Option<String> {
        let chars: Vec<char> = text.chars().collect();
        // needle 在 text 里第一次出现的字符下标
        let byte = text.find(needle).expect("needle");
        let idx = text[..byte].chars().count();
        find_url(&chars, idx)
    }

    #[test]
    fn plain_urls() {
        assert_eq!(at("see https://example.com/a?b=1#c now", "example").as_deref(), Some("https://example.com/a?b=1#c"));
        assert_eq!(at("see https://example.com/a?b=1#c now", "https").as_deref(), Some("https://example.com/a?b=1#c"));
        assert_eq!(at("see https://example.com/a?b=1#c now", "#c").as_deref(), Some("https://example.com/a?b=1#c"));
        assert_eq!(at("see https://example.com now", "see"), None);
        assert_eq!(at("see https://example.com now", "now"), None);
        assert_eq!(at("HTTP://X.ORG/", "X.ORG").as_deref(), Some("HTTP://X.ORG/"));
        assert_eq!(at("mailto:a@b.c", "a@").as_deref(), Some("mailto:a@b.c"));
        assert_eq!(at("go to www.example.org.", "example").as_deref(), Some("https://www.example.org"));
        assert_eq!(at("awww.example.org", "example"), None);
        // 只有协议没有地址
        assert_eq!(at("https:// x", "https"), None);
    }

    #[test]
    fn punctuation_and_brackets() {
        assert_eq!(at("(see https://x.com/a)", "x.com").as_deref(), Some("https://x.com/a"));
        assert_eq!(at("https://en.wikipedia.org/wiki/A_(b))", "wiki/").as_deref(), Some("https://en.wikipedia.org/wiki/A_(b)"));
        assert_eq!(at("[https://x.com/a]", "x.com").as_deref(), Some("https://x.com/a"));
        assert_eq!(at("\"https://x.com/a\"", "x.com").as_deref(), Some("https://x.com/a"));
        assert_eq!(at("<https://x.com/a>", "x.com").as_deref(), Some("https://x.com/a"));
        assert_eq!(at("https://x.com/a, https://y.com/b.", "y.com").as_deref(), Some("https://y.com/b"));
        assert_eq!(at("https://x.com/a, https://y.com/b.", "x.com").as_deref(), Some("https://x.com/a"));
        // 句末的点点到也不算
        let chars: Vec<char> = "https://x.com.".chars().collect();
        assert_eq!(find_url(&chars, chars.len() - 1), None);
        assert_eq!(find_url(&chars, 9).as_deref(), Some("https://x.com"));
    }

    #[test]
    fn cjk_around_urls() {
        assert_eq!(at("见https://x.com/路径。", "x.com").as_deref(), Some("https://x.com/"));
        assert_eq!(at("打开（https://x.com）看", "x.com").as_deref(), Some("https://x.com"));
        assert_eq!(at("中文", "文"), None);
    }

    #[test]
    fn two_urls_glued_together() {
        assert_eq!(at("https://a.comhttps://b.com", "a.com").as_deref(), Some("https://a.com"));
        assert_eq!(at("https://a.comhttps://b.com", "b.com").as_deref(), Some("https://b.com"));
    }
}
