"""Adds a case to Ristretto's conformance suite: its program under tests/conformance/<suite>/
and its entry at the end of the suite's catalog, docs/conformance/<suite>.toml. The programs are
in stages/conformance/ (written by hand, or by conformance/make_tests.py from Copperbrew's
correctness workloads)."""
import pathlib

HERE = pathlib.Path(__file__).resolve().parent


def add_case(root, suite, folder, entry):
    source = HERE / "conformance" / suite / folder / "Test.java"
    target = pathlib.Path(root) / "tests/conformance" / suite / folder / "Test.java"
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(source.read_text())
    catalog = pathlib.Path(root) / "docs/conformance" / f"{suite}.toml"
    text = catalog.read_text()
    id_line = next(line for line in entry.splitlines() if line.startswith("id = "))
    assert id_line not in text, f"{suite}: {id_line} is already listed"
    catalog.write_text(text.rstrip("\n") + "\n\n" + entry.strip("\n") + "\n")
