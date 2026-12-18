"""Missing dispatch or test observations must prevent a clean audit."""
import contextlib
import io
from pathlib import Path
import sys
import tempfile
from checklist import generate


def verify(reference):
    with tempfile.TemporaryDirectory() as work:
        temp=Path(work)
        for name in ["loki","go.sql","go.evidence"]:
            (temp/name).symlink_to(reference/name)
        removed={"rust.sql":"POST /api/report","rust.evidence":"GET /health"}
        for name,route in removed.items():
            lines=(reference/name).read_text().splitlines(keepends=True)
            (temp/name).write_text("".join(line for line in lines if not line.startswith(route+" ")))
        output=temp/"report.md"
        try:
            with contextlib.redirect_stdout(io.StringIO()):
                generate(temp,output)
        except SystemExit as error:
            assert sorted(str(error).splitlines()[1:])==sorted(removed.values())
        else:
            raise AssertionError("Missing evidence produced a clean report")
        assert output.read_text().count("- [ ]")==len(removed)


if __name__=="__main__":
    verify(Path(sys.argv[1]).resolve())
