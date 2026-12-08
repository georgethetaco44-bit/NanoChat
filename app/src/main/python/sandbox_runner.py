import ast
import builtins as _builtins
import importlib
import json
import sys
import time
import traceback
import types

ALLOWED_MODULES = frozenset({
    "math",
    "cmath",
    "decimal",
    "fractions",
    "statistics",
    "random",
    "itertools",
    "functools",
    "operator",
    "collections",
    "heapq",
    "bisect",
    "array",
    "re",
    "json",
    "csv",
    "io",
    "string",
    "textwrap",
    "difflib",
    "datetime",
    "calendar",
    "hashlib",
    "hmac",
    "base64",
    "binascii",
    "struct",
    "unicodedata",
    "uuid",
    "copy",
    "pprint",
    "dataclasses",
    "enum",
    "typing",
    "abc",
    "numbers",
    "zlib",
    "gzip",
    "html",
    "graphlib",
    "zoneinfo",
    "urllib.parse",
})

BLOCKED_ATTRS = frozenset({
    "__subclasses__",
    "__globals__",
    "__builtins__",
    "__code__",
    "__closure__",
    "__func__",
    "__self__",
    "__dict__",
    "__class__",
    "__bases__",
    "__mro__",
    "__import__",
    "__loader__",
    "__spec__",
    "__getattribute__",
    "__setattr__",
    "__delattr__",
    "__reduce__",
    "__reduce_ex__",
    "gi_frame",
    "cr_frame",
    "ag_frame",
    "f_globals",
    "f_locals",
    "f_builtins",
    "f_back",
    "tb_frame",
})

BLOCKED_NAMES = frozenset({
    "java",
    "android",
    "chaquopy",
    "__builtins__",
    "__import__",
    "open",
    "eval",
    "exec",
    "compile",
    "input",
    "breakpoint",
    "globals",
    "locals",
    "vars",
    "getattr",
    "setattr",
    "delattr",
    "memoryview",
    "help",
    "exit",
    "quit",
})

_SAFE_BUILTIN_NAMES = (
    "abs",
    "all",
    "any",
    "ascii",
    "bin",
    "bool",
    "bytearray",
    "bytes",
    "callable",
    "chr",
    "complex",
    "dict",
    "dir",
    "divmod",
    "enumerate",
    "filter",
    "float",
    "format",
    "frozenset",
    "hash",
    "hex",
    "id",
    "int",
    "isinstance",
    "issubclass",
    "iter",
    "len",
    "list",
    "map",
    "max",
    "min",
    "next",
    "object",
    "oct",
    "ord",
    "pow",
    "print",
    "range",
    "repr",
    "reversed",
    "round",
    "set",
    "slice",
    "sorted",
    "str",
    "sum",
    "super",
    "tuple",
    "type",
    "zip",
    "True",
    "False",
    "None",
    "__build_class__",
    # Standard exception classes
    "BaseException",
    "Exception",
    "ArithmeticError",
    "AssertionError",
    "AttributeError",
    "EOFError",
    "FileNotFoundError",
    "FloatingPointError",
    "GeneratorExit",
    "ImportError",
    "IndexError",
    "KeyError",
    "LookupError",
    "MemoryError",
    "ModuleNotFoundError",
    "NameError",
    "NotImplementedError",
    "OSError",
    "OverflowError",
    "RecursionError",
    "RuntimeError",
    "StopIteration",
    "SyntaxError",
    "TypeError",
    "ValueError",
    "ZeroDivisionError",
    "Warning",
    "UserWarning",
    "DeprecationWarning",
)

_DEFAULT_TIMEOUT_MS = 8000
_DEFAULT_MAX_OUTPUT_CHARS = 65536
_SANDBOX_RECURSION_LIMIT = 300
_SANDBOX_FILENAME = "<sandbox>"
_WORKSPACE_PREFIX = "<workspace:"
_MAX_WORKSPACE_FILES = 64
_MAX_WORKSPACE_FILE_CHARS = 65536
_MAX_FILENAME_CHARS = 128


class _SandboxSecurityError(Exception):
    pass


class _SandboxTimeoutError(BaseException):
    pass


class _BoundedWriter:
    def __init__(self, max_chars: int):
        self._max_chars = max(0, max_chars)
        self._parts: list[str] = []
        self._len = 0
        self.truncated = False

    def write(self, s: str) -> int:
        if not isinstance(s, str):
            s = str(s)
        if not s:
            return 0
        remaining = self._max_chars - self._len
        if remaining <= 0:
            self.truncated = True
            return len(s)
        if len(s) > remaining:
            self._parts.append(s[:remaining])
            self._len += remaining
            self.truncated = True
        else:
            self._parts.append(s)
            self._len += len(s)
        return len(s)

    def flush(self) -> None:
        pass

    def getvalue(self) -> str:
        return "".join(self._parts)


def _is_module_allowed(module_name: str) -> bool:
    if not module_name:
        return False
    if module_name == "urllib" or module_name.startswith("urllib."):
        return module_name == "urllib.parse" or module_name.startswith("urllib.parse.")
    top = module_name.split(".", 1)[0]
    return top in ALLOWED_MODULES


def _validate_virtual_filename(name: str) -> str:
    if not isinstance(name, str) or not name or len(name) > _MAX_FILENAME_CHARS:
        raise ValueError(f"Filename must be 1..{_MAX_FILENAME_CHARS} characters.")
    if name.startswith("/") or name.endswith("/") or "//" in name or "\\" in name or "\0" in name or ".." in name:
        raise ValueError(f"Invalid virtual filename: {name}")
    segments = name.split("/")
    for seg in segments:
        if not seg or seg == "." or seg == ".." or seg.startswith("."):
            raise ValueError(f"Invalid virtual filename: {name}")
    return name


def _workspace_module_map(files_map: dict[str, str]) -> tuple[dict[str, str], set[str]]:
    """
    Returns (module_to_filename, package_names) for valid Python files in [files_map],
    supporting both top-level modules ('helper.py' -> 'helper') and subpackage paths
    ('pkg/sub.py' -> 'pkg.sub', with package 'pkg').
    """
    mod_files: dict[str, str] = {}
    packages: set[str] = set()
    for k in files_map:
        if not isinstance(k, str) or not k.endswith(".py"):
            continue
        try:
            _validate_virtual_filename(k)
        except ValueError:
            continue
        no_ext = k[:-3]
        parts = no_ext.split("/")
        if parts[-1] == "__init__" and len(parts) > 1:
            mod_parts = parts[:-1]
        else:
            mod_parts = parts
        if not mod_parts or any(
            not p.isidentifier() or p.startswith("_") or p in BLOCKED_NAMES or p in ALLOWED_MODULES
            for p in mod_parts
        ):
            continue
        dotted = ".".join(mod_parts)
        mod_files[dotted] = k
        for i in range(1, len(mod_parts)):
            packages.add(".".join(mod_parts[:i]))
    return mod_files, packages


def _workspace_modules(files_map: dict[str, str]) -> frozenset[str]:
    mod_files, packages = _workspace_module_map(files_map)
    return frozenset(mod_files.keys()) | frozenset(packages)


def _is_workspace_import_allowed(mod_name: str, workspace_mods: frozenset[str]) -> bool:
    if mod_name in workspace_mods:
        return True
    parts = mod_name.split(".")
    return any(".".join(parts[:i]) in workspace_mods for i in range(len(parts), 0, -1))


def _validate_ast(tree: ast.AST, workspace_mods: frozenset[str] = frozenset()) -> None:
    for node in ast.walk(tree):
        if isinstance(node, ast.Import):
            for alias in node.names:
                if not _is_module_allowed(alias.name) and not _is_workspace_import_allowed(alias.name, workspace_mods):
                    raise _SandboxSecurityError(f"Import of '{alias.name}' is not allowed in the sandbox.")
        elif isinstance(node, ast.ImportFrom):
            if node.level and node.level > 0:
                raise _SandboxSecurityError("Relative imports are not allowed in the sandbox.")
            mod = node.module or ""
            if mod == "urllib":
                for alias in node.names:
                    if alias.name != "parse":
                        raise _SandboxSecurityError(
                            f"Import of 'urllib.{alias.name}' is not allowed in the sandbox."
                        )
            elif not _is_module_allowed(mod) and not _is_workspace_import_allowed(mod, workspace_mods):
                raise _SandboxSecurityError(f"Import of '{mod}' is not allowed in the sandbox.")
        elif isinstance(node, ast.Attribute):
            if node.attr in BLOCKED_ATTRS:
                raise _SandboxSecurityError(f"Access to attribute '{node.attr}' is not allowed in the sandbox.")
        elif isinstance(node, ast.Name):
            if node.id in BLOCKED_NAMES:
                raise _SandboxSecurityError(f"Use of '{node.id}' is not allowed in the sandbox.")


def _make_safe_import(files_copy: dict[str, str], safe_builtins: dict, read_file_fn, write_file_fn):
    loaded_workspace_modules: dict[str, types.ModuleType] = {}

    def _load_ws_module(dotted: str, mod_files: dict[str, str], packages: set[str], ws_mods: frozenset[str]) -> types.ModuleType:
        cached = loaded_workspace_modules.get(dotted)
        if cached is not None:
            return cached
        is_pkg = dotted in packages or (dotted in mod_files and mod_files[dotted].endswith("/__init__.py"))
        filename = mod_files.get(dotted)
        mod = types.ModuleType(dotted)
        if is_pkg:
            mod.__path__ = [dotted]
            mod.__package__ = dotted
        elif "." in dotted:
            mod.__package__ = dotted.rpartition(".")[0]
        else:
            mod.__package__ = ""
        loaded_workspace_modules[dotted] = mod
        if filename is not None:
            source = files_copy[filename]
            ws_tag = f"{_WORKSPACE_PREFIX}{filename}>"
            mod_tree = ast.parse(source, filename=ws_tag, mode="exec")
            _validate_ast(mod_tree, ws_mods)
            mod.__dict__.update({
                "__name__": dotted,
                "__package__": mod.__package__,
                "__builtins__": safe_builtins,
                "FILES": dict(files_copy),
                "read_file": read_file_fn,
                "write_file": write_file_fn,
            })
            if is_pkg:
                mod.__dict__["__path__"] = [dotted]
            exec(compile(mod_tree, ws_tag, "exec"), mod.__dict__, mod.__dict__)
        return mod

    def _safe_import(name, globals=None, locals=None, fromlist=(), level=0):
        if level and level > 0:
            raise ImportError("Relative imports are not allowed in the sandbox.")
        if name == "urllib":
            if not fromlist or any(item != "parse" for item in fromlist):
                raise ImportError("Only 'urllib.parse' is allowed from 'urllib' in the sandbox.")
            return importlib.import_module("urllib")
        if _is_module_allowed(name):
            return _builtins.__import__(name, globals, locals, fromlist, level)

        mod_files, packages = _workspace_module_map(files_copy)
        ws_mods = frozenset(mod_files.keys()) | frozenset(packages)
        if name in ws_mods:
            parts = name.split(".")
            top_mod = None
            parent_mod = None
            target_mod = None
            for i in range(1, len(parts) + 1):
                prefix = ".".join(parts[:i])
                if prefix not in ws_mods:
                    raise ImportError(f"Module '{name}' is not allowed in the sandbox.")
                m = _load_ws_module(prefix, mod_files, packages, ws_mods)
                if i == 1:
                    top_mod = m
                if parent_mod is not None:
                    setattr(parent_mod, parts[i - 1], m)
                parent_mod = m
                target_mod = m
            if fromlist:
                for item in fromlist:
                    if item == "*":
                        continue
                    sub_name = f"{name}.{item}"
                    if sub_name in ws_mods and not hasattr(target_mod, item):
                        sub_mod = _load_ws_module(sub_name, mod_files, packages, ws_mods)
                        setattr(target_mod, item, sub_mod)
                return target_mod
            return top_mod

        raise ImportError(f"Module '{name}' is not allowed in the sandbox.")

    return _safe_import


def _build_safe_builtins(safe_import_fn) -> dict:
    safe = {name: getattr(_builtins, name) for name in _SAFE_BUILTIN_NAMES}
    safe["__import__"] = safe_import_fn
    return safe


def _is_direct_print_expr(stmt: ast.stmt) -> bool:
    return (
        isinstance(stmt, ast.Expr)
        and isinstance(stmt.value, ast.Call)
        and isinstance(stmt.value.func, ast.Name)
        and stmt.value.func.id == "print"
    )


def _clamp_text(text: str, max_chars: int) -> tuple[str, bool]:
    if max_chars <= 0:
        return ("", len(text) > 0)
    if len(text) <= max_chars:
        return (text, False)
    return (text[:max_chars], True)


def _format_sandbox_traceback(exc: BaseException) -> str:
    tb = exc.__traceback__
    frames = traceback.extract_tb(tb)
    sandbox_frames = [
        f for f in frames
        if f.filename == _SANDBOX_FILENAME or f.filename.startswith(_WORKSPACE_PREFIX)
    ]
    lines = []
    if sandbox_frames:
        lines.append("Traceback (most recent call last):")
        lines.extend(traceback.format_list(sandbox_frames))
    lines.extend(traceback.format_exception_only(type(exc), exc))
    return "".join(lines).rstrip()


def run_code(
    code: str,
    timeout_ms: int = _DEFAULT_TIMEOUT_MS,
    max_output_chars: int = _DEFAULT_MAX_OUTPUT_CHARS,
    files: dict | None = None,
) -> dict:
    started = time.monotonic()
    timeout_sec = max(0.05, (timeout_ms or _DEFAULT_TIMEOUT_MS) / 1000.0)
    max_chars = max(64, max_output_chars or _DEFAULT_MAX_OUTPUT_CHARS)
    files_copy = {str(k): str(v) for k, v in (files or {}).items()}

    if not isinstance(code, str) or not code.strip():
        return {
            "ok": False,
            "stdout": "",
            "stderr": "",
            "result": None,
            "error": "Code cannot be empty.",
            "timed_out": False,
            "truncated": False,
            "duration_ms": 0,
            "written_files": {},
        }

    workspace_mods = _workspace_modules(files_copy)
    try:
        tree = ast.parse(code, filename=_SANDBOX_FILENAME, mode="exec")
        _validate_ast(tree, workspace_mods)
    except SyntaxError as e:
        duration_ms = int((time.monotonic() - started) * 1000)
        return {
            "ok": False,
            "stdout": "",
            "stderr": "",
            "result": None,
            "error": _format_sandbox_traceback(e),
            "timed_out": False,
            "truncated": False,
            "duration_ms": duration_ms,
            "written_files": {},
        }
    except _SandboxSecurityError as e:
        duration_ms = int((time.monotonic() - started) * 1000)
        return {
            "ok": False,
            "stdout": "",
            "stderr": "",
            "result": None,
            "error": f"SecurityError: {e}",
            "timed_out": False,
            "truncated": False,
            "duration_ms": duration_ms,
            "written_files": {},
        }

    last_expr_code = None
    if tree.body and isinstance(tree.body[-1], ast.Expr) and not _is_direct_print_expr(tree.body[-1]):
        last_expr = ast.Expression(body=tree.body[-1].value)
        ast.fix_missing_locations(last_expr)
        exec_module = ast.Module(body=tree.body[:-1], type_ignores=tree.type_ignores)
        ast.fix_missing_locations(exec_module)
        exec_code = compile(exec_module, _SANDBOX_FILENAME, "exec")
        last_expr_code = compile(last_expr, _SANDBOX_FILENAME, "eval")
    else:
        exec_code = compile(tree, _SANDBOX_FILENAME, "exec")

    written_files: dict[str, str] = {}
    env_files = dict(files_copy)

    def _read_file(name: str) -> str:
        if name not in files_copy:
            raise FileNotFoundError(f"No such attached file: {name}")
        return files_copy[name]

    def _write_file(name: str, content: str) -> str:
        clean_name = _validate_virtual_filename(name)
        if not isinstance(content, str):
            raise ValueError("File content must be a string.")
        if len(content) > _MAX_WORKSPACE_FILE_CHARS:
            raise ValueError(f"File '{clean_name}' exceeds {_MAX_WORKSPACE_FILE_CHARS} characters.")
        if clean_name not in files_copy and len(files_copy) >= _MAX_WORKSPACE_FILES:
            raise ValueError(f"Workspace limit of {_MAX_WORKSPACE_FILES} files reached.")
        files_copy[clean_name] = content
        written_files[clean_name] = content
        env_files[clean_name] = content
        return clean_name

    safe_builtins: dict = {}
    safe_import_fn = _make_safe_import(files_copy, safe_builtins, _read_file, _write_file)
    safe_builtins.update(_build_safe_builtins(safe_import_fn))

    env = {
        "__name__": "__main__",
        "__builtins__": safe_builtins,
        "FILES": env_files,
        "read_file": _read_file,
        "write_file": _write_file,
    }

    stdout_buf = _BoundedWriter(max_chars)
    stderr_buf = _BoundedWriter(max_chars)
    old_stdout, old_stderr = sys.stdout, sys.stderr
    old_recursion = sys.getrecursionlimit()
    old_trace = sys.gettrace()
    deadline = time.monotonic() + timeout_sec

    def _trace(frame, event, arg):
        if time.monotonic() > deadline:
            raise _SandboxTimeoutError(f"Execution timed out after {timeout_ms} ms.")
        return _trace

    result_repr = None
    error_text = None
    timed_out = False
    ok = True
    truncated = False

    try:
        sys.stdout = stdout_buf
        sys.stderr = stderr_buf
        sys.setrecursionlimit(_SANDBOX_RECURSION_LIMIT)
        sys.settrace(_trace)

        exec(exec_code, env, env)
        if last_expr_code is not None:
            val = eval(last_expr_code, env, env)
            if val is not None:
                result_repr, result_cut = _clamp_text(repr(val), max_chars)
                truncated = truncated or result_cut
    except _SandboxTimeoutError as e:
        ok = False
        timed_out = True
        error_text = str(e)
    except _SandboxSecurityError as e:
        ok = False
        error_text = f"SecurityError: {e}"
    except BaseException as e:
        ok = False
        error_text = _format_sandbox_traceback(e)
    finally:
        sys.settrace(old_trace)
        sys.setrecursionlimit(old_recursion)
        sys.stdout = old_stdout
        sys.stderr = old_stderr

    duration_ms = int((time.monotonic() - started) * 1000)
    truncated = truncated or stdout_buf.truncated or stderr_buf.truncated
    return {
        "ok": ok,
        "stdout": stdout_buf.getvalue(),
        "stderr": stderr_buf.getvalue(),
        "result": result_repr,
        "error": error_text,
        "timed_out": timed_out,
        "truncated": truncated,
        "duration_ms": duration_ms,
        "written_files": written_files,
    }


def run_code_json(request_json: str) -> str:
    try:
        req = json.loads(request_json) if request_json else {}
        if not isinstance(req, dict):
            raise ValueError("Request JSON must be an object.")
        response = run_code(
            code=req.get("code", ""),
            timeout_ms=int(req.get("timeout_ms", _DEFAULT_TIMEOUT_MS)),
            max_output_chars=int(req.get("max_output_chars", _DEFAULT_MAX_OUTPUT_CHARS)),
            files=req.get("files") or {},
        )
    except Exception as e:
        response = {
            "ok": False,
            "stdout": "",
            "stderr": "",
            "result": None,
            "error": f"Invalid sandbox request: {e}",
            "timed_out": False,
            "truncated": False,
            "duration_ms": 0,
            "written_files": {},
        }
    return json.dumps(response)
