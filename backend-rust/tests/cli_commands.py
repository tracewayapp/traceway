"""The commands a CLI lists in its help."""
import os
import re
import subprocess


def commands(binary, home, path=()):
    output = subprocess.check_output([binary, *path, "--help"], cwd=home, text=True,
                                     env={"HOME": home, "PATH": os.environ["PATH"]})
    section = re.search(r"(?m)^(?:Available )?Commands:\n((?: +[^\n]+\n)+)", output)
    children = set()
    if section:
        children = set(re.findall(r"(?m)^  ([\w-]+)(?=\s|$)", section.group(1)))
        children -= {"help", "completion"}
    if not children:
        return {" ".join(path)}
    return set().union(*(commands(binary, home, (*path, child)) for child in children))
