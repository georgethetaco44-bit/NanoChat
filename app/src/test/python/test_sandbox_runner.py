import ast
import json
import os
import sys
import unittest

sys.path.insert(0, os.path.abspath(os.path.join(os.path.dirname(__file__), "../../main/python")))
import sandbox_runner  # noqa: E402


class SandboxRunnerTest(unittest.TestCase):
    def _run(self, code: str, timeout_ms: int = 3000, max_output_chars: int = 4096, files=None) -> dict:
        payload = json.dumps({
            "code": code,
            "timeout_ms": timeout_ms,
            "max_output_chars": max_output_chars,
            "files": files or {},
        })
        return json.loads(sandbox_runner.run_code_json(payload))

    def test_basic_arithmetic_and_last_expr_capture(self):
        res = self._run("a = 6\nb = 7\na * b")
        self.assertTrue(res["ok"], res)
        self.assertEqual("42", res["result"])
        self.assertEqual("", res["stdout"])
        self.assertIsNone(res["error"])

    def test_print_stdout_does_not_duplicate_into_result(self):
        res = self._run("print('hello', 123)")
        self.assertTrue(res["ok"], res)
        self.assertEqual("hello 123\n", res["stdout"])
        self.assertIsNone(res["result"])

    def test_safe_stdlib_and_classes(self):
        code = """
import math, statistics, decimal, fractions, json, csv, io, re, datetime
from dataclasses import dataclass
from urllib.parse import urlparse

@dataclass
class Point:
    x: int
    y: int

p = Point(3, 4)
rows = list(csv.reader(io.StringIO("a,b\\n1,2")))
u = urlparse("https://example.com/path?q=1")
json.dumps({
    "hypot": math.hypot(p.x, p.y),
    "mean": statistics.mean([2, 4, 6]),
    "dec": str(decimal.Decimal("0.1") + decimal.Decimal("0.2")),
    "frac": str(fractions.Fraction(1, 3) + fractions.Fraction(1, 6)),
    "rows": rows[1],
    "host": u.netloc,
    "match": bool(re.match(r"^\\d{4}-\\d{2}-\\d{2}$", datetime.date(2026, 1, 2).isoformat())),
})
"""
        res = self._run(code)
        self.assertTrue(res["ok"], res)
        parsed = json.loads(ast.literal_eval(res["result"]))
        self.assertEqual(5.0, parsed["hypot"])
        self.assertEqual(4, parsed["mean"])
        self.assertEqual("0.3", parsed["dec"])
        self.assertEqual("1/2", parsed["frac"])
        self.assertEqual(["1", "2"], parsed["rows"])
        self.assertEqual("example.com", parsed["host"])
        self.assertTrue(parsed["match"])

    def test_files_and_read_file_helper(self):
        res = self._run(
            "len(FILES), read_file('data.txt').upper()",
            files={"data.txt": "nano"},
        )
        self.assertTrue(res["ok"], res)
        self.assertEqual("(1, 'NANO')", res["result"])

        missing = self._run("read_file('nope.txt')", files={"data.txt": "nano"})
        self.assertFalse(missing["ok"])
        self.assertIn("FileNotFoundError", missing["error"])

    def test_security_blocks(self):
        blocked_snippets = [
            "import os",
            "import sys",
            "import java",
            "import subprocess",
            "import urllib",
            "import urllib.request",
            "from urllib import request",
            "from . import something",
            "open('/etc/passwd')",
            "eval('1 + 1')",
            "exec('x = 1')",
            "().__class__.__mro__[1].__subclasses__()",
            "getattr(int, '__class__')",
            "__builtins__['open']('/etc/passwd')",
        ]
        for snippet in blocked_snippets:
            with self.subTest(snippet=snippet):
                res = self._run(snippet)
                self.assertFalse(res["ok"], f"Expected failure for {snippet}")
                self.assertIn("SecurityError", res["error"], res)

    def test_output_truncation(self):
        res = self._run("print('A' * 500)", max_output_chars=100)
        self.assertTrue(res["ok"], res)
        self.assertTrue(res["truncated"])
        self.assertEqual(100, len(res["stdout"]))

    def test_timeout_enforcement(self):
        res = self._run("while True:\n    pass", timeout_ms=150)
        self.assertFalse(res["ok"])
        self.assertTrue(res["timed_out"])
        self.assertIn("timed out", res["error"].lower())

    def test_clean_syntax_and_runtime_tracebacks(self):
        syn = self._run("def broken(:\n    pass")
        self.assertFalse(syn["ok"])
        self.assertIn("<sandbox>", syn["error"])
        self.assertIn("SyntaxError", syn["error"])

        rt = self._run("def boom():\n    return 1 / 0\nboom()")
        self.assertFalse(rt["ok"])
        self.assertIn("<sandbox>", rt["error"])
        self.assertIn("ZeroDivisionError", rt["error"])
        self.assertNotIn("sandbox_runner.py", rt["error"])

    def test_write_file_and_virtual_workspace_limits(self):
        res = self._run(
            "write_file('out.txt', 'hello')\nread_file('out.txt')",
        )
        self.assertTrue(res["ok"], res)
        self.assertEqual("'hello'", res["result"])
        self.assertEqual({"out.txt": "hello"}, res["written_files"])

        bad_path = self._run("write_file('../escape.txt', 'x')")
        self.assertFalse(bad_path["ok"])
        self.assertIn("ValueError", bad_path["error"])

        too_big = self._run("write_file('big.txt', 'x' * 70000)")
        self.assertFalse(too_big["ok"])
        self.assertIn("ValueError", too_big["error"])

    def test_workspace_module_import_and_security(self):
        res1 = self._run(
            "import math_helpers\nmath_helpers.sq(7)",
            files={"math_helpers.py": "def sq(x):\n    return x * x\n"},
        )
        self.assertTrue(res1["ok"], res1)
        self.assertEqual("49", res1["result"])

        res2 = self._run(
            "from math_helpers import sq\nsq(9)",
            files={"math_helpers.py": "def sq(x):\n    return x * x\n"},
        )
        self.assertTrue(res2["ok"], res2)
        self.assertEqual("81", res2["result"])

        unsafe = self._run(
            "import bad_mod",
            files={"bad_mod.py": "import os\nos.listdir('.')\n"},
        )
        self.assertFalse(unsafe["ok"])
        self.assertIn("SecurityError", unsafe["error"], unsafe)

    def test_subdirectory_files_and_subpackage_imports(self):
        res = self._run(
            "write_file('src/out.txt', 'ok')\nimport pkg.math_ops\nfrom pkg.math_ops import mul\n(pkg.math_ops.mul(6, 7), mul(3, 5), read_file('src/out.txt'))",
            files={"pkg/math_ops.py": "def mul(a, b):\n    return a * b\n"},
        )
        self.assertTrue(res["ok"], res)
        self.assertEqual("(42, 15, 'ok')", res["result"])
        self.assertEqual({"src/out.txt": "ok"}, res["written_files"])

        for bad in ("/abs.py", "a/../b.py", ".hidden.py", "src/.secret.py", "a//b.py", "dir/"):
            with self.subTest(bad=bad):
                r = self._run(f"write_file({bad!r}, 'x')")
                self.assertFalse(r["ok"], f"Expected rejection for {bad}")
                self.assertIn("ValueError", r["error"])


if __name__ == "__main__":
    unittest.main()
