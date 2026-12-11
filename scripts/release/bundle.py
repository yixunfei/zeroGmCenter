"""Export the local release image, its build inventories, and upstream notices."""

import argparse
import hashlib
import io
import json
from pathlib import Path, PurePosixPath
import re
import subprocess
from tempfile import TemporaryDirectory
from zipfile import ZIP_DEFLATED, ZipFile


NOTICE_NAME = re.compile(
    r"^(?:licen[cs]e|copying|notice|copyright|third[-_ ]party)(?:[._-]|$)", re.I
)


def docker(*arguments, capture=False):
    return subprocess.run(
        ["docker", *map(str, arguments)], check=True, text=True, capture_output=capture
    ).stdout


def collect_notices(app_jar, frontend_notices, archive_path):
    with ZipFile(archive_path, "w", compression=ZIP_DEFLATED) as archive:
        for file in sorted(frontend_notices.rglob("*")):
            if file.is_file():
                archive.write(file, "frontend/" + file.relative_to(frontend_notices).as_posix())

        with ZipFile(app_jar) as application:
            for name in application.namelist():
                library = PurePosixPath(name)
                if library.parent.as_posix() != "BOOT-INF/lib" or library.suffix != ".jar":
                    continue
                with ZipFile(io.BytesIO(application.read(name))) as dependency:
                    for entry in dependency.infolist():
                        path = PurePosixPath(entry.filename)
                        if entry.is_dir() or len(path.parts) > 3 or ".." in path.parts:
                            continue
                        if path.is_absolute() or not NOTICE_NAME.match(path.name):
                            continue
                        archive.writestr(f"backend/{library.name}/{path}", dependency.read(entry))


def read_bom(path):
    bom = json.loads(path.read_text(encoding="utf-8"))
    if bom.get("bomFormat") != "CycloneDX" or not bom.get("components"):
        raise ValueError(f"Missing CycloneDX component inventory in {path.name}")
    return len(bom["components"])


def bundle(reference, output):
    inspection = json.loads(docker("image", "inspect", reference, capture=True))[0]
    output.mkdir(parents=True, exist_ok=False)

    with TemporaryDirectory(dir=output) as work:
        workspace = Path(work)
        container = docker("create", inspection["Id"], capture=True).strip()
        try:
            docker("cp", f"{container}:/app/release/frontend.cdx.json", output)
            docker("cp", f"{container}:/app/release/backend.cdx.json", output)
            docker("cp", f"{container}:/app/release/NOTICE.md", output)
            docker("cp", f"{container}:/app/release/frontend-notices", workspace / "frontend")
            docker("cp", f"{container}:/app/app.jar", workspace)
        finally:
            docker("rm", container, capture=True)

        inventories = {
            name: read_bom(output / f"{name}.cdx.json") for name in ("frontend", "backend")
        }
        collect_notices(
            workspace / "app.jar", workspace / "frontend", output / "third-party-licenses.zip"
        )

    docker("save", "--output", output / "gmweb-image.tar", inspection["Id"])
    manifest = {
        "reference": reference,
        "imageId": inspection["Id"],
        "repoDigests": inspection.get("RepoDigests") or [],
        "platform": f'{inspection["Os"]}/{inspection["Architecture"]}',
        "sourceRevision": (inspection["Config"].get("Labels") or {}).get(
            "org.opencontainers.image.revision"
        ),
        "components": inventories,
    }
    (output / "manifest.json").write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )
    with (output / "SHA256SUMS").open("w", encoding="utf-8", newline="\n") as checksums:
        for file in sorted(output.iterdir()):
            if file.name == "SHA256SUMS":
                continue
            with file.open("rb") as contents:
                digest = hashlib.file_digest(contents, "sha256").hexdigest()
            checksums.write(f"{digest}  {file.name}\n")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("image", help="Local release image tag")
    parser.add_argument("directory", type=Path, help="New directory for the bundle")
    args = parser.parse_args()
    bundle(args.image, args.directory.resolve())
