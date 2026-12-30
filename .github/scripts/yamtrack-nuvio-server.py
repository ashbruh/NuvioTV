"""Turn a Nuvio server's /.well-known/nuvio document into local.properties lines.

Usage: yamtrack-nuvio-server.py <server address> <document.json>
"""
import base64
import json
import re
import sys


def main(server, path):
    with open(path, encoding="utf-8") as file:
        document = json.load(file)
    if document.get("version") != 1 or document.get("service") != "nuvio":
        sys.exit("Not a Nuvio discovery document this build understands.")

    url = str(document.get("backend_url", "")).strip().rstrip("/")
    key = str(document.get("publishable_key", "")).strip()
    if url != server.rstrip("/"):
        sys.exit(f"Expected the server at {server}, but it reports {url!r}.")
    if not re.fullmatch(r"[A-Za-z0-9._-]+", key):
        sys.exit("The server didn't publish a usable client key.")

    # Only ever embed the public client key, never a privileged one.
    if key.startswith("sb_"):
        public = key.startswith("sb_publishable_")
    else:
        try:
            payload = key.split(".")[1]
            claims = json.loads(base64.urlsafe_b64decode(payload + "=" * (-len(payload) % 4)))
            public = claims.get("role") == "anon"
        except (IndexError, ValueError, AttributeError):
            public = False
    if not public:
        sys.exit("The published key isn't a public client key.")

    print(f"\nNUVIO_SUPABASE_URL={url}\nNUVIO_SUPABASE_ANON_KEY={key}")


if __name__ == "__main__":
    main(*sys.argv[1:])
