"""Fetch the exact upstream tree used by the Android JNI integration (Python 3.12+)."""
import shutil
from pathlib import Path
import tarfile
from pathlib import PurePosixPath
import tempfile
import urllib.request

REV = "b3dceabe756c8720ebaf771e2c4dc3d0f80fb71e"
ROOT = Path(__file__).resolve().parents[1]
DEST = ROOT / "BUILD" / "src"


def install():
    DEST.parent.mkdir(exist_ok=True)
    upgrading = DEST.exists()
    if (DEST / "common/jinja/parser.cpp").is_file():
        print("Native sources already present; leaving the existing dependency untouched.")
        return
    if upgrading and ((DEST / "common").exists() or not (DEST / "include/llama.h").is_file()):
        raise SystemExit(f"Unexpected existing sources at {DEST}; refusing to overwrite.")
    with tempfile.TemporaryDirectory(dir=DEST.parent) as work:
        archive = Path(work) / "source.tar.gz"
        with urllib.request.urlopen(f"https://codeload.github.com/ggml-org/llama.cpp/tar.gz/{REV}", timeout=120) as src, archive.open("wb") as dst:
            shutil.copyfileobj(src, dst)
        with tarfile.open(archive, "r:gz") as tar:
            if tar.pax_headers.get("comment") != REV:
                raise RuntimeError("Upstream archive commit did not match the pinned revision")
            # Exclude the upstream web UI (very long paths on Windows), tools,
            # fixtures and unrelated backends' sample apps. No links are needed.
            source = Path(work) / "src"
            include = {"common", "ggml", "include", "cmake", "src", "vendor", "licenses", "CMakeLists.txt", "LICENSE"}
            for entry in tar:
                parts = PurePosixPath(entry.name).parts
                if len(parts) < 2 or parts[0] != "llama.cpp-" + REV or parts[1] not in include:
                    continue
                if entry.isfile():
                    member = entry.replace(name=PurePosixPath(*parts[1:]).as_posix())
                    tar.extract(member, source, filter="data")
        if not (source / "include" / "llama.h").is_file():
            raise RuntimeError("Missing llama.h in upstream archive")
        if upgrading:
            if (DEST / "include/llama.h").read_bytes() != (source / "include/llama.h").read_bytes():
                raise RuntimeError("Existing backend does not match the pinned headers")
            (source / "common").rename(DEST / "common")
        else:
            source.rename(DEST)
    print(f"Installed llama.cpp {REV} into {DEST}")


if __name__ == "__main__":
    install()
