"""Compile the release-pinned VGuard routing engine with Messenger's host changes."""
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile


def main():
    source, output = map(Path, sys.argv[1:])
    patch = Path(__file__).resolve().with_name("messenger-guard.patch")
    # Ignore the surrounding repository when Git applies this source-only overlay.
    with tempfile.TemporaryDirectory() as directory:
        scratch = Path(directory)
        for name in ("GuardService.java", "RuleStore.java"):
            shutil.copyfile(source / name, scratch / name)
        subprocess.run(["git", "apply", "--no-index", str(patch)], cwd=scratch, check=True,
                       env={**os.environ, "GIT_CEILING_DIRECTORIES": str(scratch.parent)})
        package = output / "app/vguard/firewall"
        package.mkdir(parents=True, exist_ok=True)
        for name in ("GuardService.java", "RuleStore.java"):
            shutil.copyfile(scratch / name, package / name)


if __name__ == "__main__":
    main()
