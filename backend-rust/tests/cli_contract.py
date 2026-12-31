"""What a script may rely on in the answers of the CLIs, and so what must be the same in both of them: exit codes,
the values in JSON and YAML, tables to the letter, and the kinds of errors. The words of an error are free."""
import json
import re
import yaml


class Yaml(yaml.SafeLoader):
    """Reads 5e+07 as the number it is in YAML 1.2."""


Yaml.add_implicit_resolver("tag:yaml.org,2002:float", re.compile(r"[-+]?\d+(\.\d*)?[eE][-+]?\d+$"), list("-+0123456789"))


def differences(go, rust, at="answer"):
    """Everything the Go CLI printed that the other one did not. More fields than those are fine."""
    if isinstance(go, dict) and isinstance(rust, dict):
        missing = [f"{at}.{key} is missing, it was {go[key]!r}" for key in go if key not in rust]
        return missing + [d for key in go if key in rust for d in differences(go[key], rust[key], f"{at}.{key}")]
    if isinstance(go, list) and isinstance(rust, list) and len(go) == len(rust):
        return [d for i, pair in enumerate(zip(go, rust)) for d in differences(*pair, f"{at}[{i}]")]
    same = go == rust and isinstance(go, bool) == isinstance(rust, bool)
    return [] if same else [f"{at} is {rust!r}, it was {go!r}"]


def parsed(text):
    try:
        return json.loads(text)
    except ValueError:
        return None


def error(stderr):
    """The kind of error and the lines around it."""
    kind, notes = None, []
    for line in stderr.splitlines():
        report = parsed(line)
        if isinstance(report, dict) and "exit_code" in report:
            assert set(report) <= {"error", "message", "hint", "exit_code"} and report["message"], line
            kind = report["error"], report["exit_code"]
        elif line.startswith("Error: "):
            kind = "Error"
        elif re.match(r"traceway(-write)? mcp: (?!ignoring)", line):
            kind = "mcp"
        elif not line.startswith("  Hint: "):
            notes.append(line)
    return kind, notes


def output(go, rust, as_yaml=False):
    """What is different on stdout."""
    if as_yaml:
        return differences(yaml.load(go, Yaml), yaml.load(rust, Yaml))
    answers = parsed(go), parsed(rust)
    if None in answers:
        # A prompt shows the JSON that is about to be sent on a line of its own.
        lines = [[parsed(line) if line.startswith("{") else line for line in text.split("\n")] for text in (go, rust)]
        return [] if go == rust or None not in lines[0] and lines[0] == lines[1] else [f"printed {rust!r}, it was {go!r}"]
    return differences(*answers)


def run(go, rust, args=()):
    """What is different between two runs, each an exit code, stdout and stderr."""
    found = [] if go[0] == rust[0] else [f"exit code {rust[0]}, it was {go[0]}: {go[2]} {rust[2]}"]
    found += output(go[1], rust[1], as_yaml="yaml" in args)
    errors = error(go[2]), error(rust[2])
    # Go says nothing about a command line it cannot read. An explanation is no difference.
    if go[0] == 2 and not go[2] and errors[1] in [(("usage_error", 2), []), ("Error", [])]:
        return found
    return found + ([] if errors[0] == errors[1] else [f"stderr {rust[2]!r}, it was {go[2]!r}"])


def tool(go, rust):
    """What is different between two results of an MCP tool."""
    texts = [result["content"][0]["text"] for result in (go, rust)]
    if not go.get("isError") or not rust.get("isError"):
        return ([] if bool(go.get("isError")) == bool(rust.get("isError")) else [f"{texts[1]}, it was {texts[0]}"]
                ) + differences(go.get("structuredContent"), rust.get("structuredContent")) + output(*texts)
    kind = re.match(r"error=(\w+)", texts[0])
    kind = kind[1] if kind else "invalid_argument"
    return [] if texts[1].startswith(f"error={kind}: ") else [f"{texts[1]}, it was {texts[0]}"]
