//! A small reader for Java class files: names, members and annotations. Enough to read what a mod
//! declares (its mixins and their targets) without loading or running it.

use std::fmt;

#[derive(Debug)]
pub struct ParseError(pub String);

impl fmt::Display for ParseError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.0)
    }
}

type Result<T> = std::result::Result<T, ParseError>;

fn err<T>(msg: impl Into<String>) -> Result<T> {
    Err(ParseError(msg.into()))
}

/// An annotation element value (JVMS 4.7.16.1).
#[derive(Debug, Clone, PartialEq)]
pub enum Value {
    Int(i64),
    Float(f64),
    Bool(bool),
    Char(char),
    Str(String),
    Enum { type_desc: String, name: String },
    Class(String),
    Annotation(Annotation),
    Array(Vec<Value>),
}

impl Value {
    pub fn as_str(&self) -> Option<&str> {
        match self {
            Value::Str(s) => Some(s),
            Value::Enum { name, .. } => Some(name),
            _ => None,
        }
    }

    /// The value as a list: an array's items, or the value alone.
    pub fn items(&self) -> Vec<&Value> {
        match self {
            Value::Array(v) => v.iter().collect(),
            v => vec![v],
        }
    }

    pub fn strings(&self) -> Vec<String> {
        self.items().into_iter().filter_map(|v| v.as_str().map(str::to_string)).collect()
    }
}

#[derive(Debug, Clone, PartialEq)]
pub struct Annotation {
    /// Field descriptor of the annotation type, such as `Lorg/spongepowered/asm/mixin/Mixin;`.
    pub type_desc: String,
    pub elements: Vec<(String, Value)>,
}

impl Annotation {
    pub fn get(&self, name: &str) -> Option<&Value> {
        self.elements.iter().find(|(n, _)| n == name).map(|(_, v)| v)
    }

    /// The annotation's simple name: `Inject` for `Lorg/spongepowered/asm/mixin/injection/Inject;`.
    pub fn simple_name(&self) -> &str {
        let t = self.type_desc.trim_start_matches('L').trim_end_matches(';');
        t.rsplit(['/', '$']).next().unwrap_or(t)
    }

    pub fn type_name(&self) -> &str {
        self.type_desc.trim_start_matches('L').trim_end_matches(';')
    }
}

#[derive(Debug, Clone)]
pub struct Member {
    pub access: u16,
    pub name: String,
    pub descriptor: String,
    /// Visible and invisible annotations together.
    pub annotations: Vec<Annotation>,
}

#[derive(Debug, Clone)]
pub struct ClassFile {
    pub major: u16,
    pub access: u16,
    pub name: String,
    pub super_name: Option<String>,
    pub interfaces: Vec<String>,
    pub fields: Vec<Member>,
    pub methods: Vec<Member>,
    pub annotations: Vec<Annotation>,
    /// Fields and methods this class refers to, from its constant pool.
    pub member_uses: Vec<MemberUse>,
    /// The strings its code and constants name.
    pub strings: Vec<String>,
}

pub const ACC_NATIVE: u16 = 0x0100;

#[derive(Debug, Clone)]
enum Const {
    Utf8(String),
    Int(i32),
    Float(f32),
    Long(i64),
    Double(f64),
    Class(u16),
    /// Fieldref (9), Methodref (10), InterfaceMethodref (11): class index, name-and-type index.
    Ref(u8, u16, u16),
    NameAndType(u16, u16),
    Other,
    Str(u16),
}

/// A field or method another class is referenced by, from the constant pool.
#[derive(Debug, Clone, PartialEq, Eq, Hash, PartialOrd, Ord, serde::Serialize)]
pub struct MemberUse {
    pub kind: RefKind,
    pub owner: String,
    pub name: String,
    pub descriptor: String,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, PartialOrd, Ord, serde::Serialize)]
#[serde(rename_all = "kebab-case")]
pub enum RefKind {
    Field,
    Method,
    InterfaceMethod,
}

struct Reader<'a> {
    b: &'a [u8],
    pos: usize,
}

impl<'a> Reader<'a> {
    fn take(&mut self, n: usize) -> Result<&'a [u8]> {
        if self.pos + n > self.b.len() {
            return err("class file ends early");
        }
        let s = &self.b[self.pos..self.pos + n];
        self.pos += n;
        Ok(s)
    }
    fn u1(&mut self) -> Result<u8> {
        Ok(self.take(1)?[0])
    }
    fn u2(&mut self) -> Result<u16> {
        let s = self.take(2)?;
        Ok(u16::from_be_bytes([s[0], s[1]]))
    }
    fn u4(&mut self) -> Result<u32> {
        let s = self.take(4)?;
        Ok(u32::from_be_bytes([s[0], s[1], s[2], s[3]]))
    }
}

/// Java's "modified UTF-8": like UTF-8, but NUL is two bytes and supplementary characters are
/// surrogate pairs of three bytes each.
fn decode_mutf8(b: &[u8]) -> String {
    if let Ok(s) = std::str::from_utf8(b) {
        if !b.contains(&0xED) && !b.windows(2).any(|w| w == [0xC0, 0x80]) {
            return s.to_string();
        }
    }
    let mut units: Vec<u16> = Vec::with_capacity(b.len());
    let mut i = 0;
    while i < b.len() {
        let c = b[i];
        if c & 0x80 == 0 {
            units.push(c as u16);
            i += 1;
        } else if c & 0xE0 == 0xC0 && i + 1 < b.len() {
            units.push((((c & 0x1F) as u16) << 6) | (b[i + 1] & 0x3F) as u16);
            i += 2;
        } else if c & 0xF0 == 0xE0 && i + 2 < b.len() {
            units.push((((c & 0x0F) as u16) << 12) | (((b[i + 1] & 0x3F) as u16) << 6) | (b[i + 2] & 0x3F) as u16);
            i += 3;
        } else {
            units.push(0xFFFD);
            i += 1;
        }
    }
    String::from_utf16_lossy(&units)
}

struct Pool(Vec<Const>);

impl Pool {
    fn utf8(&self, i: u16) -> Result<String> {
        match self.0.get(i as usize) {
            Some(Const::Utf8(s)) => Ok(s.clone()),
            _ => err(format!("constant {i} is not text")),
        }
    }
    fn class(&self, i: u16) -> Result<String> {
        match self.0.get(i as usize) {
            Some(Const::Class(n)) => self.utf8(*n),
            _ => err(format!("constant {i} is not a class")),
        }
    }
}

fn read_value(r: &mut Reader, pool: &Pool) -> Result<Value> {
    let tag = r.u1()?;
    Ok(match tag {
        b'B' | b'I' | b'S' | b'J' | b'C' | b'Z' | b'D' | b'F' => {
            let i = r.u2()?;
            let c = pool.0.get(i as usize).cloned().unwrap_or(Const::Other);
            match (tag, c) {
                (b'Z', Const::Int(v)) => Value::Bool(v != 0),
                (b'C', Const::Int(v)) => Value::Char(char::from_u32(v as u32).unwrap_or('?')),
                (_, Const::Int(v)) => Value::Int(v as i64),
                (_, Const::Long(v)) => Value::Int(v),
                (_, Const::Float(v)) => Value::Float(v as f64),
                (_, Const::Double(v)) => Value::Float(v),
                _ => return err("annotation constant has the wrong type"),
            }
        }
        b's' => Value::Str(pool.utf8(r.u2()?)?),
        b'e' => Value::Enum { type_desc: pool.utf8(r.u2()?)?, name: pool.utf8(r.u2()?)? },
        b'c' => Value::Class(pool.utf8(r.u2()?)?),
        b'@' => Value::Annotation(read_annotation(r, pool)?),
        b'[' => {
            let n = r.u2()?;
            let mut v = Vec::with_capacity(n as usize);
            for _ in 0..n {
                v.push(read_value(r, pool)?);
            }
            Value::Array(v)
        }
        t => return err(format!("unknown annotation value tag {t}")),
    })
}

fn read_annotation(r: &mut Reader, pool: &Pool) -> Result<Annotation> {
    let type_desc = pool.utf8(r.u2()?)?;
    let n = r.u2()?;
    let mut elements = Vec::with_capacity(n as usize);
    for _ in 0..n {
        let name = pool.utf8(r.u2()?)?;
        elements.push((name, read_value(r, pool)?));
    }
    Ok(Annotation { type_desc, elements })
}

/// Reads attributes, keeping annotations and skipping everything else.
fn read_attributes(r: &mut Reader, pool: &Pool) -> Result<Vec<Annotation>> {
    let n = r.u2()?;
    let mut out = vec![];
    for _ in 0..n {
        let name = pool.utf8(r.u2()?)?;
        let len = r.u4()? as usize;
        let body = r.take(len)?;
        if name == "RuntimeVisibleAnnotations" || name == "RuntimeInvisibleAnnotations" {
            let mut br = Reader { b: body, pos: 0 };
            let count = br.u2()?;
            for _ in 0..count {
                out.push(read_annotation(&mut br, pool)?);
            }
        }
    }
    Ok(out)
}

pub fn parse(bytes: &[u8]) -> Result<ClassFile> {
    let mut r = Reader { b: bytes, pos: 0 };
    if r.u4()? != 0xCAFE_BABE {
        return err("not a class file");
    }
    let _minor = r.u2()?;
    let major = r.u2()?;
    let count = r.u2()?;
    let mut pool = vec![Const::Other];
    let mut i = 1;
    while i < count {
        let tag = r.u1()?;
        let c = match tag {
            1 => {
                let len = r.u2()? as usize;
                Const::Utf8(decode_mutf8(r.take(len)?))
            }
            3 => Const::Int(r.u4()? as i32),
            4 => Const::Float(f32::from_bits(r.u4()?)),
            5 => {
                let hi = r.u4()? as u64;
                let lo = r.u4()? as u64;
                Const::Long(((hi << 32) | lo) as i64)
            }
            6 => {
                let hi = r.u4()? as u64;
                let lo = r.u4()? as u64;
                Const::Double(f64::from_bits((hi << 32) | lo))
            }
            7 => Const::Class(r.u2()?),
            8 => Const::Str(r.u2()?),
            9 | 10 | 11 => Const::Ref(tag, r.u2()?, r.u2()?),
            12 => Const::NameAndType(r.u2()?, r.u2()?),
            17 | 18 => {
                r.take(4)?;
                Const::Other
            }
            15 => {
                r.take(3)?;
                Const::Other
            }
            16 | 19 | 20 => {
                r.take(2)?;
                Const::Other
            }
            t => return err(format!("unknown constant pool tag {t}")),
        };
        let wide = matches!(c, Const::Long(_) | Const::Double(_));
        pool.push(c);
        i += 1;
        if wide {
            pool.push(Const::Other);
            i += 1;
        }
    }
    let pool = Pool(pool);
    let strings = pool.0.iter().filter_map(|c| if let Const::Str(i) = c { pool.utf8(*i).ok() } else { None }).collect();
    let mut member_uses = vec![];
    for c in &pool.0 {
        if let Const::Ref(tag, class_index, nat_index) = c {
            let Ok(owner) = pool.class(*class_index) else { continue };
            let Some(Const::NameAndType(name_index, desc_index)) = pool.0.get(*nat_index as usize) else { continue };
            let (Ok(name), Ok(descriptor)) = (pool.utf8(*name_index), pool.utf8(*desc_index)) else { continue };
            let kind = match tag {
                9 => RefKind::Field,
                10 => RefKind::Method,
                _ => RefKind::InterfaceMethod,
            };
            member_uses.push(MemberUse { kind, owner, name, descriptor });
        }
    }
    let access = r.u2()?;
    let name = pool.class(r.u2()?)?;
    let super_idx = r.u2()?;
    let super_name = if super_idx == 0 { None } else { Some(pool.class(super_idx)?) };
    let n_if = r.u2()?;
    let mut interfaces = vec![];
    for _ in 0..n_if {
        interfaces.push(pool.class(r.u2()?)?);
    }
    let members = |r: &mut Reader| -> Result<Vec<Member>> {
        let n = r.u2()?;
        let mut v = Vec::with_capacity(n as usize);
        for _ in 0..n {
            let access = r.u2()?;
            let name = pool.utf8(r.u2()?)?;
            let descriptor = pool.utf8(r.u2()?)?;
            let annotations = read_attributes(r, &pool)?;
            v.push(Member { access, name, descriptor, annotations });
        }
        Ok(v)
    };
    let fields = members(&mut r)?;
    let methods = members(&mut r)?;
    let annotations = read_attributes(&mut r, &pool)?;
    Ok(ClassFile { major, access, name, super_name, interfaces, fields, methods, annotations, member_uses, strings })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn modified_utf8() {
        assert_eq!(decode_mutf8(b"abc"), "abc");
        assert_eq!(decode_mutf8(&[0xC0, 0x80]), "\0");
        // U+1F600 as a surrogate pair in modified UTF-8.
        assert_eq!(decode_mutf8(&[0xED, 0xA0, 0xBD, 0xED, 0xB8, 0x80]), "\u{1F600}");
    }
}
