//! Minimal JSON reader for the configuration the Kotlin side sends (objects, arrays, strings, numbers, booleans, null).

use std::collections::HashMap;

#[derive(Clone, Debug, PartialEq)]
pub enum Json {
    Null,
    Bool(bool),
    Num(f64),
    Str(String),
    Arr(Vec<Json>),
    Obj(HashMap<String, Json>),
}

impl Json {
    pub fn get(&self, k: &str) -> &Json {
        static NULL: Json = Json::Null;
        match self {
            Json::Obj(m) => m.get(k).unwrap_or(&NULL),
            _ => &NULL,
        }
    }
    pub fn str_or(&self, k: &str, def: &str) -> String {
        match self.get(k) {
            Json::Str(s) => s.clone(),
            Json::Num(n) => format!("{}", n),
            _ => def.to_string(),
        }
    }
    pub fn int_or(&self, k: &str, def: i64) -> i64 {
        match self.get(k) {
            Json::Num(n) => *n as i64,
            Json::Str(s) => s.trim().parse().unwrap_or(def),
            Json::Bool(b) => *b as i64,
            _ => def,
        }
    }
    pub fn bool_or(&self, k: &str, def: bool) -> bool {
        match self.get(k) {
            Json::Bool(b) => *b,
            Json::Num(n) => *n != 0.0,
            Json::Str(s) => s == "true" || s == "1",
            _ => def,
        }
    }
    pub fn str_list(&self, k: &str) -> Vec<String> {
        match self.get(k) {
            Json::Arr(a) => a
                .iter()
                .filter_map(|x| match x {
                    Json::Str(s) => Some(s.clone()),
                    _ => None,
                })
                .collect(),
            _ => Vec::new(),
        }
    }
}

pub fn parse(s: &str) -> Option<Json> {
    let b = s.as_bytes();
    let mut p = 0;
    let v = value(b, &mut p, 0)?;
    ws(b, &mut p);
    if p == b.len() {
        Some(v)
    } else {
        None
    }
}

fn ws(b: &[u8], p: &mut usize) {
    while *p < b.len() && matches!(b[*p], b' ' | b'\t' | b'\n' | b'\r') {
        *p += 1;
    }
}

fn value(b: &[u8], p: &mut usize, depth: usize) -> Option<Json> {
    if depth > 64 {
        return None;
    }
    ws(b, p);
    match *b.get(*p)? {
        b'{' => {
            *p += 1;
            let mut m = HashMap::new();
            ws(b, p);
            if b.get(*p) == Some(&b'}') {
                *p += 1;
                return Some(Json::Obj(m));
            }
            loop {
                ws(b, p);
                let k = string(b, p)?;
                ws(b, p);
                if b.get(*p) != Some(&b':') {
                    return None;
                }
                *p += 1;
                let v = value(b, p, depth + 1)?;
                m.insert(k, v);
                ws(b, p);
                match b.get(*p)? {
                    b',' => *p += 1,
                    b'}' => {
                        *p += 1;
                        return Some(Json::Obj(m));
                    }
                    _ => return None,
                }
            }
        }
        b'[' => {
            *p += 1;
            let mut a = Vec::new();
            ws(b, p);
            if b.get(*p) == Some(&b']') {
                *p += 1;
                return Some(Json::Arr(a));
            }
            loop {
                a.push(value(b, p, depth + 1)?);
                ws(b, p);
                match b.get(*p)? {
                    b',' => *p += 1,
                    b']' => {
                        *p += 1;
                        return Some(Json::Arr(a));
                    }
                    _ => return None,
                }
            }
        }
        b'"' => string(b, p).map(Json::Str),
        b't' if b[*p..].starts_with(b"true") => {
            *p += 4;
            Some(Json::Bool(true))
        }
        b'f' if b[*p..].starts_with(b"false") => {
            *p += 5;
            Some(Json::Bool(false))
        }
        b'n' if b[*p..].starts_with(b"null") => {
            *p += 4;
            Some(Json::Null)
        }
        _ => {
            let start = *p;
            while *p < b.len() && matches!(b[*p], b'-' | b'+' | b'.' | b'e' | b'E' | b'0'..=b'9') {
                *p += 1;
            }
            std::str::from_utf8(&b[start..*p]).ok()?.parse().ok().map(Json::Num)
        }
    }
}

fn hex4(b: &[u8], p: &mut usize) -> Option<u32> {
    let s = std::str::from_utf8(b.get(*p..*p + 4)?).ok()?;
    *p += 4;
    u32::from_str_radix(s, 16).ok()
}

fn string(b: &[u8], p: &mut usize) -> Option<String> {
    if b.get(*p) != Some(&b'"') {
        return None;
    }
    *p += 1;
    let mut out: Vec<u8> = Vec::new();
    loop {
        let c = *b.get(*p)?;
        *p += 1;
        match c {
            b'"' => return String::from_utf8(out).ok(),
            b'\\' => {
                let e = *b.get(*p)?;
                *p += 1;
                let ch = match e {
                    b'"' => '"',
                    b'\\' => '\\',
                    b'/' => '/',
                    b'b' => '\u{8}',
                    b'f' => '\u{c}',
                    b'n' => '\n',
                    b'r' => '\r',
                    b't' => '\t',
                    b'u' => {
                        let mut u = hex4(b, p)?;
                        if (0xD800..0xDC00).contains(&u) && b.get(*p) == Some(&b'\\') && b.get(*p + 1) == Some(&b'u') {
                            *p += 2;
                            let lo = hex4(b, p)?;
                            u = 0x10000 + ((u - 0xD800) << 10) + (lo.wrapping_sub(0xDC00) & 0x3ff);
                        }
                        char::from_u32(u).unwrap_or('\u{FFFD}')
                    }
                    _ => return None,
                };
                let mut tmp = [0u8; 4];
                out.extend_from_slice(ch.encode_utf8(&mut tmp).as_bytes());
            }
            _ => out.push(c),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn parses() {
        let j = parse(r#" {"a":1,"b":"xé\n😀","c":[true,false,null,"s"],"d":{"e":-2.5e1}} "#).unwrap();
        assert_eq!(j.int_or("a", 0), 1);
        assert_eq!(j.str_or("b", ""), "xé\n😀");
        assert_eq!(j.str_list("c"), vec!["s".to_string()]);
        assert_eq!(j.get("d").get("e"), &Json::Num(-25.0));
        assert!(parse("{\"a\":}").is_none());
        assert!(parse("[1,2").is_none());
    }
}
