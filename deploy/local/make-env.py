"""Generate a private Compose environment file without overwriting an existing one."""
import base64
import os
from pathlib import Path
import secrets
import sys

path = Path(sys.argv[1] if len(sys.argv) > 1 else ".env.local")
values = {name: secrets.token_hex(32) for name in (
    "GM_ADMIN_PASSWORD", "GM_JWT_SECRET", "GM_REMOTE_SECRET",
    "GM_DB_PASSWORD", "GM_DB_ADMIN_PASSWORD",
)}
values["GM_DATA_KEY"] = base64.b64encode(secrets.token_bytes(32)).decode("ascii")
with os.fdopen(os.open(path, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600), "w", newline="\n") as out:
    for name, value in values.items():
        print(f"{name}={value}", file=out)
print(f"Created {path}. Use admin and GM_ADMIN_PASSWORD for the first login.")
