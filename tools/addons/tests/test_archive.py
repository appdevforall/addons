import hashlib
import json

import pytest

from addons import archive

LIVE = archive.LIVE
BASE = "https://archive.appdevforall.org/addons/"
CGP = b"old-id plugin"
TGZ = b"source"
ATTACH = {"content-type": "application/octet-stream",
          "content-disposition": 'attachment; filename="x.cgp"'}


class FakeS3:
    def __init__(self):
        self.store = {}
        self.order = []

    def list_objects_v2(self, Bucket, Prefix, MaxKeys):
        return {"KeyCount": sum(k.startswith(Prefix) for k in self.store)}

    def upload_file(self, Filename, Bucket, Key, ExtraArgs=None, Config=None):
        self.store[Key] = (open(Filename, "rb").read(), ExtraArgs)
        self.order.append(Key)

    def put_object(self, Bucket, Key, Body, **extra):
        self.store[Key] = (Body, extra)
        self.order.append(Key)


def catalog(base, data=CGP):
    return json.dumps({"generated": "2026-12-10T23:02:56Z", "addons": [{
        "slug": "x", "pageUrl": f"{base}p/x.html", "iconUrl": f"{base}p/x.png",
        "sourceUrl": "https://github.com/appdevforall/addons",
        "download": {"url": f"{base}dl/x.cgp", "size": len(data),
                     "sha256": hashlib.sha256(data).hexdigest()},
        "sourceTarball": {"url": f"{base}src/x-src.tar.gz", "size": len(TGZ),
                          "sha256": hashlib.sha256(TGZ).hexdigest()}}]}).encode()


def site(base=LIVE):
    html = {"content-type": "text/html"}
    pages = {
        "v1/catalog.json": catalog(base), "v2/catalog.json": catalog(base),
        "v1/catalog.schema.json": b"{}", "v2/catalog.schema.json": b"{}",
        "index.html": b'<link href="assets/styles.1234abcd.css">',
        "p/x.html": b'<img src="../assets/adfa-logo.5678abcd.svg">'
                    b'<code>src/main/assets/docs</code>',  # prose, not a link
        "p/x.png": b"png", "assets/styles.1234abcd.css": b"css",
        "assets/adfa-logo.5678abcd.svg": b"svg", "dl/x.cgp": CGP,
        "src/x-src.tar.gz": TGZ}
    return {base + k: (v, ATTACH if k.startswith(("dl/", "src/")) else html)
            for k, v in pages.items()}


def test_freeze_mirrors_the_catalog_and_rebases_it(tmp_path):
    s3 = FakeS3()
    live = site()
    archive.freeze(s3, "archive", "addons/", BASE, tmp_path, live.__getitem__)
    keys = {k.removeprefix("addons/") for k in s3.store}
    # everything the catalog and its HTML reference; no github sourceUrl
    assert keys == {k.removeprefix(LIVE) for k in live} | {"FROZEN.json"}
    data, extra = s3.store["addons/dl/x.cgp"]
    assert data == CGP and extra["ContentDisposition"].startswith("attachment")
    v2 = json.loads(s3.store["addons/v2/catalog.json"][0])["addons"][0]
    assert v2["download"]["url"] == BASE + "dl/x.cgp"
    assert v2["pageUrl"] == BASE + "p/x.html"
    assert s3.order[-3:] == ["addons/v1/catalog.json", "addons/v2/catalog.json",
                             "addons/FROZEN.json"]
    # the local mirror keeps the original catalog
    assert LIVE.encode() in (tmp_path / "v2/catalog.json").read_bytes()


def test_freeze_uploads_nothing_when_the_mirror_disagrees(tmp_path):
    s3 = FakeS3()
    live = site()
    live[LIVE + "dl/x.cgp"] = (b"new-id plugin", ATTACH)  # a stale cache, say
    with pytest.raises(SystemExit, match="inconsistent"):
        archive.freeze(s3, "archive", "addons/", BASE, tmp_path, live.__getitem__)
    assert s3.store == {}


def test_freeze_never_overwrites_a_finished_freeze(tmp_path):
    s3 = FakeS3()
    s3.store["addons/FROZEN.json"] = (b"{}", {})
    with pytest.raises(SystemExit, match="already frozen"):
        archive.freeze(s3, "archive", "addons/", BASE, tmp_path, site().__getitem__)


def test_freeze_completes_an_interrupted_run(tmp_path):
    s3 = FakeS3()
    s3.store["addons/dl/x.cgp"] = (b"half an upload", {})
    archive.freeze(s3, "archive", "addons/", BASE, tmp_path, site().__getitem__)
    assert s3.store["addons/dl/x.cgp"][0] == CGP and "addons/FROZEN.json" in s3.store


def test_verify_passes_a_good_archive_and_catches_bad_bytes():
    archived = site(BASE)
    assert archive.verify(BASE, archived.__getitem__) == []
    archived[BASE + "dl/x.cgp"] = (b"new-id plugin", ATTACH)
    assert len(archive.verify(BASE, archived.__getitem__)) == 2


def test_verify_catches_a_catalog_still_pointing_at_the_live_site():
    archived = site(BASE)
    archived[BASE + "v1/catalog.json"] = (catalog(LIVE), {})
    assert any("still points" in p for p in archive.verify(BASE, archived.__getitem__))
