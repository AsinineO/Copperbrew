"""Turns Copperbrew's correctness workloads (bench/java/cb/bench/*Rules.java) into conformance
cases for Ristretto's own suite (tests/conformance/<suite>/<case>/Test.java): the class moves to
the default package as `Test`, and `main` prints what `run()` returns. Ristretto's harness then
compares that output with OpenJDK's, in the interpreter and with the JIT.

    python make_tests.py <copperbrew repo> <output folder>
"""
import pathlib, re, sys

repo, out = pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2])
CASES = {
    # workload: (suite folder, case folder)
    "StrRules": ("jls/expressions_statements", "s15_18_string_concat_edges"),
    "RecordRules": ("jls/modern_features", "s8_10_record_method_edges"),
    "LambdaRules": ("jls/lambdas_methods", "s15_27_lambda_linkage_edges"),
    "ReflectRules": ("api/reflect/reflection", "native_accessor_arguments"),
    "SwitchRules": ("jls/modern_features", "s14_11_switch_label_kinds"),
}
# Output stays ASCII: what the JVM prints for other characters depends on the locale's encoding.
MAIN = """

    public static void main(String[] args) throws Exception {
        StringBuilder ascii = new StringBuilder();
        for (char c : run().toCharArray()) {
            if (c == '\\n' || (c >= 32 && c < 127)) ascii.append(c);
            else ascii.append(String.format("\\\\u%04x", (int) c));
        }
        System.out.print(ascii);
    }
}
"""
for workload, (suite, case) in CASES.items():
    source = (repo / "bench/java/cb/bench" / f"{workload}.java").read_text()
    source = source.replace("package cb.bench;\n\n", "", 1)
    source = re.sub(rf"\bpublic final class {workload}\b", "public class Test", source, count=1)
    source = re.sub(rf"\b{workload}\b", "Test", source)
    # main, before the class's closing brace.
    body, closing = source.rstrip().rsplit("}", 1)
    source = body.rstrip() + MAIN
    target = out / suite / case / "Test.java"
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(source)
    print(target)
