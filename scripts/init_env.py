"""Create one private environment file for a fresh loopback Compose instance."""
from pathlib import Path
import secrets

root = Path(__file__).resolve().parents[1]
values = {
    "BASELINE_RUN_ID": "gyeotbomi-" + secrets.token_hex(4),
    "DEMO_HOST": "localhost",
    "POSTGRES_ADMIN_USER": "gyeotbomi_admin",
    "POSTGRES_MANAGER_USER": "gyeotbomi_manager",
    "POSTGRES_RUNTIME_USER": "gyeotbomi_runtime",
    "POSTGRES_ADMIN_PASSWORD": secrets.token_urlsafe(32),
    "POSTGRES_MANAGER_PASSWORD": secrets.token_urlsafe(32),
    "POSTGRES_RUNTIME_PASSWORD": secrets.token_urlsafe(32),
    "DJANGO_SECRET_KEY": secrets.token_urlsafe(60),
}
try:
    with (root / ".env").open("x", encoding="utf-8", newline="\n") as stream:
        stream.writelines(f"{name}={value}\n" for name, value in values.items())
except FileExistsError:
    raise SystemExit("A local .env already exists. Its settings were preserved.")
print("Created .env for the local demo.")
