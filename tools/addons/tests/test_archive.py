import hashlib
import io
import json

import pytest

from addons import archive

BASE = "https://archive.appdevforall.org/addons/"


class FakeS3:
    def __init__(self, objects):
        self.buckets = {"addons": dict(objects), "archive": {}}
        self.order = []

    def get_paginator(self, _):
        fake = self

        class P:
            def paginate(self, Bucket):
                yield {"Contents": [{"Key": k} for k in fake.buckets[Bucket]]}
        return P()

    def list_objects_v2(self, Bucket, Prefix, MaxKeys):
        return {"KeyCount": sum(k.startswith(Prefix) for k in self.buckets[Bucket])}

    def copy_object(self, Bucket, Key, CopySource):
        self.buckets[Bucket][Key] = self.buckets[CopySource["Bucket"]][CopySource["Key"]]
        self.order.append(Key)

    def get_object(self, Bucket, Key):
        return {"Body": io.BytesIO(self.buckets[Bucket][Key])}

    def put_object(self, Bucket, Key, Body, **_):
        self.buckets[Bucket][Key] = Body
        self.order.append(Key)

    def download_file(self, Bucket, Key, Filename):
        open(Filename, "wb").write(self.buckets[Bucket][Key])


CGP = b"old-id plugin"


def catalog(base):
    return json.dumps({"generated": "2026-12-10T23:02:56Z", "addons": [{
        "slug": "x", "download": {"url": f"{base}dl/x.cgp", "size": len(CGP),
                                  "sha256": hashlib.sha256(CGP).hexdigest()}}]}).encode()


def live():
    return FakeS3({"dl/x.cgp": CGP, "index.html": b"<html>",
                   "staging/123/dl/x.cgp": b"draft",
                   "v1/catalog.json": catalog(archive.LIVE),
                   "v2/catalog.json": catalog(archive.LIVE)})


def test_freeze_copies_rebases_and_puts_catalogs_last(tmp_path):
    s3 = live()
    archive.freeze(s3, "addons", "archive", "addons/", BASE, tmp_path)
    dst = s3.buckets["archive"]
    assert "addons/staging/123/dl/x.cgp" not in dst
    assert dst["addons/dl/x.cgp"] == CGP
    assert json.loads(dst["addons/v2/catalog.json"])["addons"][0]["download"]["url"] \
        == BASE + "dl/x.cgp"
    assert s3.order[-3:] == ["addons/v1/catalog.json", "addons/v2/catalog.json",
                             "addons/FROZEN.json"]
    # the local copy keeps the original, un-rebased catalog
    assert archive.LIVE.encode() in (tmp_path / "v2/catalog.json").read_bytes()
    assert (tmp_path / "dl/x.cgp").read_bytes() == CGP


def test_freeze_never_overwrites():
    s3 = live()
    s3.buckets["archive"]["addons/index.html"] = b"already frozen"
    with pytest.raises(SystemExit):
        archive.freeze(s3, "addons", "archive", "addons/", BASE)


def test_verify_passes_a_good_archive_and_catches_bad_bytes():
    site = {BASE + "v1/catalog.json": catalog(BASE),
            BASE + "v2/catalog.json": catalog(BASE),
            BASE + "dl/x.cgp": CGP}
    fetch = lambda url: (site[url], {"content-disposition": "attachment"})
    assert archive.verify(BASE, fetch) == []
    site[BASE + "dl/x.cgp"] = b"new-id plugin"
    assert len(archive.verify(BASE, fetch)) == 2


def test_verify_catches_a_catalog_still_pointing_at_the_live_site():
    site = {BASE + "v1/catalog.json": catalog(archive.LIVE),
            BASE + "v2/catalog.json": catalog(BASE),
            BASE + "dl/x.cgp": CGP}
    fetch = lambda url: (site[url], {"content-disposition": "attachment"})
    assert any("still points" in p for p in archive.verify(BASE, fetch))
