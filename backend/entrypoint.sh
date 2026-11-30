#!/bin/sh
set -e

echo "Waiting for PostgreSQL..."
python <<'PY'
import os, time
import psycopg

host = os.environ.get("POSTGRES_HOST", "db")
port = int(os.environ.get("POSTGRES_PORT", "5432"))
user = os.environ.get("POSTGRES_USER", "vkysno")
password = os.environ.get("POSTGRES_PASSWORD", "vkysno")
dbname = os.environ.get("POSTGRES_DB", "vkysno")

for attempt in range(60):
    try:
        with psycopg.connect(
            host=host, port=port, user=user, password=password, dbname=dbname, connect_timeout=3
        ):
            print("PostgreSQL is ready.")
            break
    except Exception as exc:
        print(f"PostgreSQL not ready ({attempt + 1}/60): {exc}")
        time.sleep(1)
else:
    raise SystemExit("PostgreSQL did not become ready in time")
PY

echo "Applying migrations..."
python manage.py migrate --noinput

echo "Starting application: $*"
exec "$@"
