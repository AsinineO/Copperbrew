"""Stage 14 (patch 0014): a VarHandle call that differs from the access mode type only by passing
`null` takes the direct path.

javac types a `null` argument to a signature-polymorphic method as `java.lang.Void`, so
`NEXT.compareAndSet(node, null, newNode)` reaches the VarHandle with call site type
`(Node, Void, Node)` against the access mode type `(Node, Node, Node)`. Ristretto treated every such
difference as needing adaptation: each call ran `MethodType.isConvertibleTo` in Java and then the
JDK's own access method (`VarHandleReferences$FieldInstanceReadWrite.compareAndSet`, with its
`Class.cast` checks) instead of the direct access in Rust. The JDK's concurrent collections pass
`null` this way on nearly every update (`ConcurrentLinkedQueue.offer`, which Guava's caches call on
every read). A null is a valid value for any reference parameter, and any reference for an `Object`
parameter (generic collections' element fields), so no conversion and no check can fail: the call
is handled as if the types matched. Exact VarHandles still reject the difference."""
import sys, pathlib
root = pathlib.Path(sys.argv[1])

p = root / "ristretto_intrinsics/src/java/lang/invoke/varhandle.rs"
s = p.read_text()

a = """    {
        return Err(
            WrongMethodTypeException("Expected exact VarHandle access mode type".into()).into(),
        );
    }
    let direct_member = mode
"""
assert s.count(a) == 1
s = s.replace(a, """    {
        return Err(
            WrongMethodTypeException("Expected exact VarHandle access mode type".into()).into(),
        );
    }
    // javac types a `null` argument as `Void`; a null needs no conversion for any reference
    // parameter, nor does any reference for an `Object` parameter, so such a call site takes the
    // direct path, as an exact match does.
    let mismatch = match mismatch {
        Some(site) if differs_only_by_null(&site, &target_type)? => None,
        other => other,
    };
    let direct_member = mode
""")

a = """fn same_parameter_erasure(sources: &[Value], targets: &[Value]) -> Result<bool> {"""
assert s.count(a) == 1
s = s.replace(a, """/// Whether `site` matches `target` except for parameters that need no conversion: `Void` (a `null`
/// argument) where `target` has a reference type, and any reference type where `target` has
/// `Object`. The return types must match.
fn differs_only_by_null(site: &Value, target: &Value) -> Result<bool> {
    let (sources, site_return) = signature(site)?;
    let (targets, target_return) = signature(target)?;
    if sources.len() != targets.len() || !values_equal(&site_return, &target_return) {
        return Ok(false);
    }
    for (source, target) in sources.iter().zip(&targets) {
        if values_equal(source, target) {
            continue;
        }
        let source_name = get_class_name(&*source.as_object_ref()?)?;
        let target_name = get_class_name(&*target.as_object_ref()?)?;
        let source_is_reference = source_name != "void" && wrapper(&source_name).is_none();
        let target_is_reference = target_name != "void" && wrapper(&target_name).is_none();
        // `Void` (a null) fits any reference type; any reference fits `Object`.
        let fits = target_is_reference
            && (source_name == "java/lang/Void"
                || (source_is_reference && target_name == "java/lang/Object"));
        if !fits {
            return Ok(false);
        }
    }
    Ok(true)
}

fn same_parameter_erasure(sources: &[Value], targets: &[Value]) -> Result<bool> {""")
p.write_text(s)
print("stage 14 applied")

# A conformance case for Ristretto's own suite, checked against OpenJDK by its harness.
from conformance_cases import add_case
add_case(root, "api/invoke/varhandle", "null_arguments", """
[[case]]
id = "VH.NULL.ARGUMENTS"
spec = ["vh", "poly"]
evidence = ["Test.java#main"]
java = "$jdk21_plus"
expect = "Field, static and array updates passing a null literal (typed Void at the call site), or a String for an Object field, give the results of the declared types. A null receiver or array, a bad index, a null into a primitive, a value of the wrong type and an exact handle still fail as before"
""")
