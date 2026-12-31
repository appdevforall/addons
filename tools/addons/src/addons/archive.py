"""Freeze the live addons site into another bucket before a breaking republish.

ADFA-174 renames the IDE's package, so every published .cgp stops loading on
the new IDE and is replaced in place (keys carry no version). This mirrors the
live site over HTTPS to a local directory, checks it against its own catalog,
then uploads it to `<dst>/<prefix>` with the catalogs' absolute URLs rewritten
to point there, so an old IDE's user can still download the builds that work
for them.

The source is read over HTTPS, not from the bucket, so the archive token needs
no access to the live bucket. The catalog defines the site: the object list
is derived from it, and an object nothing references is not archived.
"""
import hashlib
import json
import re
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

from boto3.s3.transfer import TransferConfig
from botocore.config import Config

from addons import catalog

LIVE = catalog.BASE + "/"
CATALOGS = ("v1/catalog.json", "v2/catalog.json")
SCHEMAS = ("v1/catalog.schema.json", "v2/catalog.schema.json")
FILES = ("download", "sourceTarball")  # {url, sha256, size} in an addon
ASSET = re.compile(r'(?:href|src)="(?:\.\./)?(assets/[^"]+)"')  # links, not prose
SHORT = "public, max-age=60"
# A home uplink times out on boto3's default of 10 parallel 8 MB parts.
PATIENT = Config(read_timeout=300, retries={"max_attempts": 10, "mode": "standard"})
FEW_PARTS = TransferConfig(max_concurrency=2)


def _fetch(url: str) -> tuple[bytes, dict]:
    req = urllib.request.Request(url, headers={"User-Agent": "addons-archive"})
    with urllib.request.urlopen(req, timeout=300) as resp:
        return resp.read(), {k.lower(): v for k, v in resp.headers.items()}


def site_keys(v2_catalog: bytes) -> set[str]:
    """Every key the catalog references, plus the fixed ones. Assets come later,
    from the HTML that names them."""
    keys = {*CATALOGS, *SCHEMAS, "index.html"}

    def walk(node):  # every live URL, whichever field holds it
        if isinstance(node, dict):
            node = node.values()
        if isinstance(node, (list, type({}.values()))):
            for child in node:
                walk(child)
        elif isinstance(node, str) and node.startswith(LIVE):
            keys.add(node[len(LIVE):])
    walk(json.loads(v2_catalog)["addons"])
    return keys


def mirror(local: Path, fetch=_fetch) -> dict[str, dict]:
    """Download the live site into `local`; return each key's served headers."""
    keys = site_keys(fetch(LIVE + "v2/catalog.json")[0])
    headers = {}
    pending = sorted(keys)
    while pending:
        key = pending.pop()
        data, served = fetch(LIVE + key)
        _save(local / key, data)
        headers[key] = served
        print(f"fetched {key}")
        if key.endswith(".html"):
            for asset in set(ASSET.findall(data.decode())) - keys:
                keys.add(asset)
                pending.append(asset)
    return headers


def freeze(client, dst: str, prefix: str, base: str, local: Path,
           fetch=_fetch) -> dict:
    """Mirror the live site, check it, then upload it to dst/prefix.

    Catalogs go last, rebased onto `base`. Returns the manifest, which is also
    written as `<prefix>FROZEN.json` and into `local`.
    """
    # FROZEN.json is written last, so it marks a finished freeze. Without it
    # the prefix holds an interrupted run, and running again completes it.
    if client.list_objects_v2(Bucket=dst, Prefix=prefix + "FROZEN.json",
                              MaxKeys=1).get("KeyCount"):
        raise SystemExit(f"{dst}/{prefix} is already frozen and is never "
                         "overwritten. Pick another --prefix or empty it.")
    headers = mirror(local, fetch)
    # A catalog fetched from a cache can disagree with a download fetched a
    # moment later; check before anything is uploaded.
    problems = verify(LIVE, lambda url: _local(local, headers, url))
    if problems:
        raise SystemExit("the mirror is inconsistent, nothing uploaded:\n"
                         + "\n".join(problems))
    # Same ordering rule as publish (design section 10.6): everything a
    # catalog references lands before the catalog does.
    for key in sorted(set(headers) - set(CATALOGS)):
        extra = {"ContentType": headers[key].get("content-type",
                                                 "application/octet-stream"),
                 "CacheControl": SHORT}
        if "content-disposition" in headers[key]:
            extra["ContentDisposition"] = headers[key]["content-disposition"]
        client.upload_file(str(local / key), dst, prefix + key, ExtraArgs=extra,
                           Config=FEW_PARTS)
        print(f"uploaded {key}")
    generated = {}
    for key in CATALOGS:
        text = (local / key).read_text()  # the original stays un-rebased locally
        generated[key] = json.loads(text)["generated"]
        client.put_object(Bucket=dst, Key=prefix + key,
                          Body=text.replace(LIVE, base).encode(),
                          ContentType="application/json", CacheControl=SHORT)
        print(f"uploaded {key}, rebased onto {base}")
    manifest = {
        "frozenAt": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "source": LIVE,
        "archive": base,
        "catalogsGenerated": generated,
        "objects": len(headers),
    }
    body = (json.dumps(manifest, indent=2) + "\n").encode()
    client.put_object(Bucket=dst, Key=prefix + "FROZEN.json", Body=body,
                      ContentType="application/json", CacheControl=SHORT)
    _save(local / "FROZEN.json", body)
    return manifest


def _save(path: Path, data: bytes) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)


def _local(local: Path, headers: dict, url: str) -> tuple[bytes, dict]:
    key = url[len(LIVE):]
    return (local / key).read_bytes(), headers[key]


def verify(base: str, fetch=_fetch) -> list[str]:
    """Check a site as an IDE's user sees it.

    Every download and source tarball in every catalog must live under `base`
    and match the catalog's sha256 and size. Returns the problems; empty means
    good.
    """
    problems = []
    for key in CATALOGS:
        text = fetch(base + key)[0].decode()
        if base != LIVE and LIVE in text:
            problems.append(f"{key} still points at {LIVE}")
        for addon in json.loads(text)["addons"]:
            for field in FILES:
                if field not in addon:
                    continue
                f = addon[field]
                what = f"{key} {addon['slug']} {field}"
                if not f["url"].startswith(base):
                    problems.append(f"{what}: {f['url']} is outside {base}")
                    continue
                data, headers = fetch(f["url"])
                if hashlib.sha256(data).hexdigest() != f["sha256"] or len(data) != f["size"]:
                    problems.append(f"{what}: bytes do not match the catalog")
                elif not headers.get("content-disposition", "").startswith("attachment"):
                    problems.append(f"{what}: lost Content-Disposition")
                else:
                    print(f"ok {base}{key} {addon['slug']} {field}")
    return problems
