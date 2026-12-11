"""Freeze the live addons site into another bucket before a breaking republish.

ADFA-174 renames the IDE's package, so every published .cgp stops loading on
the new IDE and is replaced in place (keys carry no version). This copies the
site as it stands, server-side, to `<dst>/<prefix>` and rewrites the catalogs'
absolute URLs to point there, so an old IDE's user can still download the
builds that work for them.
"""
import hashlib
import json
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

from addons import catalog

LIVE = catalog.BASE + "/"
CATALOGS = ("v1/catalog.json", "v2/catalog.json")
SHORT = "public, max-age=60"


def live_keys(client, bucket: str) -> list[str]:
    """Every key in the live bucket except staging runs (design section 12.3)."""
    keys = []
    for page in client.get_paginator("list_objects_v2").paginate(Bucket=bucket):
        keys += [o["Key"] for o in page.get("Contents", [])]
    return [k for k in keys if not k.startswith("staging/")]


def rebase(text: str, base: str) -> str:
    return text.replace(LIVE, base)


def freeze(client, src: str, dst: str, prefix: str, base: str,
           local: Path | None = None) -> dict:
    """Copy src to dst/prefix; catalogs last, rebased onto `base`.

    Returns the manifest, which is also written as `<prefix>FROZEN.json`.
    """
    if src == dst:
        raise SystemExit(f"source and archive are both {src}")
    if client.list_objects_v2(Bucket=dst, Prefix=prefix, MaxKeys=1).get("KeyCount"):
        raise SystemExit(f"{dst}/{prefix} is not empty: an archive is frozen, "
                         "never overwritten. Pick another --prefix or empty it.")
    keys = live_keys(client, src)
    missing = [c for c in CATALOGS if c not in keys]
    if missing:
        raise SystemExit(f"{src} has no {', '.join(missing)}: nothing to freeze")
    # Same ordering rule as publish (design section 10.6): everything a
    # catalog references lands before the catalog does.
    for key in keys:
        if key not in CATALOGS:
            # MetadataDirective defaults to COPY: Content-Type and
            # Content-Disposition come across unchanged.
            client.copy_object(Bucket=dst, Key=prefix + key,
                               CopySource={"Bucket": src, "Key": key})
            print(f"copied {key}")
    generated = {}
    for key in CATALOGS:
        text = client.get_object(Bucket=src, Key=key)["Body"].read().decode()
        generated[key] = json.loads(text)["generated"]
        if local:
            _save(local / key, text.encode())  # the original, un-rebased
        client.put_object(Bucket=dst, Key=prefix + key,
                          Body=rebase(text, base).encode(),
                          ContentType="application/json", CacheControl=SHORT)
        print(f"rebased {key}")
    manifest = {
        "frozenAt": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "sourceBucket": src,
        "source": LIVE,
        "archive": base,
        "catalogsGenerated": generated,
        "objects": len(keys),
    }
    body = (json.dumps(manifest, indent=2) + "\n").encode()
    client.put_object(Bucket=dst, Key=prefix + "FROZEN.json", Body=body,
                      ContentType="application/json", CacheControl=SHORT)
    if local:
        for key in keys:
            if key not in CATALOGS:
                (local / key).parent.mkdir(parents=True, exist_ok=True)
                client.download_file(src, key, str(local / key))
        _save(local / "FROZEN.json", body)
    return manifest


def _save(path: Path, data: bytes) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)


def _fetch(url: str) -> tuple[bytes, dict]:
    req = urllib.request.Request(url, headers={"User-Agent": "addons-archive-verify"})
    with urllib.request.urlopen(req, timeout=120) as resp:
        return resp.read(), {k.lower(): v for k, v in resp.headers.items()}


def verify(base: str, fetch=_fetch) -> list[str]:
    """Check the archive over its public URL, as an old IDE's user sees it.

    Every download in every catalog must live under `base` and match the
    catalog's sha256 and size. Returns the problems; empty means good.
    """
    problems = []
    for key in CATALOGS:
        text = fetch(base + key)[0].decode()
        if LIVE in text:
            problems.append(f"{key} still points at {LIVE}")
        for addon in json.loads(text)["addons"]:
            dl = addon["download"]
            if not dl["url"].startswith(base):
                problems.append(f"{key} {addon['slug']}: {dl['url']} is outside {base}")
                continue
            data, headers = fetch(dl["url"])
            if hashlib.sha256(data).hexdigest() != dl["sha256"] or len(data) != dl["size"]:
                problems.append(f"{key} {addon['slug']}: bytes do not match the catalog")
            elif not headers.get("content-disposition", "").startswith("attachment"):
                problems.append(f"{key} {addon['slug']}: lost Content-Disposition")
            else:
                print(f"ok {key} {addon['slug']}")
    return problems
