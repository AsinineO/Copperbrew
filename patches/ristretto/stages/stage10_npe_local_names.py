"""Stage 10 (patch 0010): helpful NullPointerException messages name locals as the JVM does.

Ristretto's helpful messages (JEP 358) called every local variable `<localN>` and every parameter
`<parameterN>`, even when the class file has a `LocalVariableTable`. HotSpot uses the table when
it is there: the JDK's own classes and most mods are compiled with it, so the JVM says
`because "obj" is null` where Ristretto said `because "<parameter1>" is null`. This looks the slot
up in the table, at the bytecode offset of the instruction that loaded it (as HotSpot does), and
keeps the old names as the fallback.
"""
import sys, pathlib
root = pathlib.Path(sys.argv[1])

p = root / "ristretto_intrinsics/src/java/lang/nullpointerexception.rs"
s = p.read_text()


def rep(old, new, count=1):
    global s
    assert s.count(old) == count, (old, s.count(old))
    s = s.replace(old, new)


rep("use ristretto_classfile::attributes::Instruction;\n",
    "use ristretto_classfile::attributes::{Attribute, Instruction};\n")
rep("""    /// Local variable index
    Local(usize),""",
    """    /// Local variable slot, and the bytecode offset of the instruction that loaded it
    Local(usize, usize),""")
for n in range(4):
    rep(f"stack.push(Source::Local({n})),", f"stack.push(Source::Local({n}, pc)),")
rep("""                    stack.push(Source::Local(usize::from(*idx)));""",
    """                    stack.push(Source::Local(usize::from(*idx), pc));""", 2)
rep("""            Source::Local(idx) => Some(
                self.get_local_name(*idx)""",
    """            Source::Local(idx, pc) => Some(
                self.get_local_name(*idx, *pc)""")
rep("""    /// Get the local variable name for a given index.
    ///
    /// According to the JVM specification, when a local variable is a method parameter
    /// and no debug information is available, it should be named `<parameterN>` where N
    /// is the 1-based parameter index.
    fn get_local_name(&self, index: usize) -> Option<String> {
""", """    /// Get the name of the local variable in slot `index`, loaded at bytecode offset `pc`.
    ///
    /// The name comes from the method's `LocalVariableTable` when the class file has one, as in
    /// `HotSpot`. Otherwise, according to the JVM specification, a method parameter is named
    /// `<parameterN>` where N is the 1-based parameter index.
    fn get_local_name(&self, index: usize, pc: usize) -> Option<String> {
        if let Some(name) = self.local_variable_table_name(index, pc) {
            return Some(name);
        }
""")
rep("""    fn resolve_field(&self, index: u16) -> (String, String, String) {""",
    """    /// The name the method's `LocalVariableTable` gives slot `index` at bytecode offset `pc`.
    fn local_variable_table_name(&self, index: usize, pc: usize) -> Option<String> {
        let code_attributes =
            self.method
                .attributes()
                .iter()
                .find_map(|attribute| match attribute {
                    Attribute::Code { attributes, .. } => Some(attributes),
                    _ => None,
                })?;
        let variable = code_attributes
            .iter()
            .filter_map(|attribute| match attribute {
                Attribute::LocalVariableTable { variables, .. } => Some(variables),
                _ => None,
            })
            .flatten()
            .find(|variable| {
                let start = usize::from(variable.start_pc);
                usize::from(variable.index) == index
                    && (start..start + usize::from(variable.length)).contains(&pc)
            })?;
        self.class
            .constant_pool()
            .try_get_utf8(variable.name_index)
            .ok()
            .map(JavaStr::to_rust_string)
    }

    fn resolve_field(&self, index: u16) -> (String, String, String) {""")

# Tests: locals now carry the offset of their load.
rep("let source = Source::Local(5);", "let source = Source::Local(5, 0);", 2)
rep("assert!(matches!(cloned, Source::Local(5)));", "assert!(matches!(cloned, Source::Local(5, 0)));")
rep("Some(Box::new(Source::Local(2)))", "Some(Box::new(Source::Local(2, 0)))")
rep("Box::new((Source::Local(1), Source::Integer(2)))", "Box::new((Source::Local(1, 0), Source::Integer(2)))")
rep("let source = Source::Local(3);", "let source = Source::Local(3, 0);")
for n in ("0", "1", "100"):
    rep(f"assert!(analyzer.get_local_name({n}).is_none());",
        f"assert!(analyzer.get_local_name({n}, 0).is_none());")
rep("""    #[tokio::test]
    async fn test_describe_source_this() {""",
    """    #[tokio::test]
    async fn test_get_local_name_from_local_variable_table() {
        let (_vm, thread) = crate::test::thread().await.expect("thread");
        let class = thread.class("java/lang/Integer").await.expect("class");
        let method = class
            .method("parseInt", "(Ljava/lang/String;I)I")
            .expect("method");
        let analyzer = NpeAnalyzer::new(thread, class, method);

        assert_eq!(analyzer.get_local_name(0, 0).as_deref(), Some("s"));
        assert_eq!(analyzer.get_local_name(1, 0).as_deref(), Some("radix"));
        let source = Source::Field("value".to_string(), Some(Box::new(Source::Local(0, 0))));
        assert_eq!(analyzer.describe_source(&source), "\\"s.value\\"");
    }

    #[tokio::test]
    async fn test_describe_source_this() {""")
p.write_text(s)
print("stage 10 applied")

# A conformance case for Ristretto's own suite, checked against OpenJDK by its harness.
from conformance_cases import add_case
add_case(root, "api/lang/runtime", "helpful_npe_local_names", """
[[case]]
id = "API.LANG.HELPFUL_NPE_LOCAL_NAMES"
spec = ["lang"]
java = "$jdk21_plus"
javac_args = ["-g"]
evidence = ["Test.java#main"]
expect = "Helpful NullPointerException messages name parameters, locals and loop variables from the LocalVariableTable, including in JDK code, as HotSpot does."
""")
