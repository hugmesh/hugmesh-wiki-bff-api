#!/usr/bin/env python3
"""Build one brand's offline wiki snapshot (a ZIM file) from a published-pages export.

Tier 2 of the wiki (wiki-bff #39). Input is the JSON Lines that export.sql prints for
one brand: "page" rows (the published copy of each published page) and "attachment"
rows. Output, under --snapshots-dir/<domain>/:

    <domain>_wiki_<stamp>.zim       the new snapshot
    <domain>_wiki_<stamp>.json      its manifest (pages, sha256, sizes, times)
    current.zim, current.json       links to the newest snapshot that passed zimcheck

A run writes into a temporary name, checks the ZIM with zimcheck, and only then renames
it into place and moves the links, so a failed run leaves the last good snapshot served.
Older snapshots beyond --keep are removed. With --max-bytes, a new snapshot that would take
the whole snapshots volume past that size is refused before it replaces anything. Nothing here
talks to the wiki BFF or writes to its database, so a failed or slow run never stands in the
way of an edit.

Only the Python standard library plus the zim-tools binaries (zimwriterfs, zimcheck).
"""

from __future__ import annotations

import argparse
import base64
import datetime as dt
import hashlib
import html
import html.parser
import json
import os
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import zlib
from pathlib import Path

SLUG_RE = re.compile(r"^[a-z0-9]+(?:-[a-z0-9]+)*$")       # WikiDto.SLUG_PATTERN
DOMAIN_RE = re.compile(r"^[a-z0-9](?:[a-z0-9.-]{0,62}[a-z0-9])?$")
STAMP_RE = re.compile(r"^[0-9]{8}T[0-9]{6}Z$")
SNAPSHOT_RE = re.compile(r"^(?P<domain>.+)_wiki_(?P<stamp>[0-9]{8}T[0-9]{6}Z)\.zim$")

# The tags and attributes the wiki's CommonMark+GFM renderer emits. Anything else in the
# stored HTML is dropped: the renderer already escapes raw HTML and filters URL schemes,
# and this is the second fence its own Javadoc asks consumers to keep.
ALLOWED_TAGS = {
    "a", "blockquote", "br", "code", "del", "em", "h1", "h2", "h3", "h4", "h5", "h6",
    "hr", "img", "li", "ol", "p", "pre", "strong", "table", "tbody", "td", "th", "thead",
    "tr", "ul",
}
VOID_TAGS = {"br", "hr", "img"}
ALLOWED_ATTRS = {
    "a": {"href", "title"},
    "img": {"src", "alt", "title"},
    "ol": {"start"},
    "td": {"align"},
    "th": {"align"},
    "code": {"class"},
}
URL_ATTRS = {"href", "src"}
SAFE_SCHEMES = {"http", "https", "mailto"}
ATTACHMENT_LINK = re.compile(r"^/bff/wiki/pages/(?P<slug>[a-z0-9-]+)/attachments/(?P<name>[^/?#]+)$")
PAGE_LINK = re.compile(r"^/bff/wiki/pages/(?P<slug>[a-z0-9-]+)/?$")


class ExportError(ValueError):
    """The export is not something this job will pack."""


def safe_filename(name: str) -> str:
    """A file name that is one plain path segment, whatever an author uploaded."""
    base = name.replace("\\", "/").rsplit("/", 1)[-1]
    base = re.sub(r"[^A-Za-z0-9._-]", "_", base).lstrip(".")
    return base[:200] or "file"


def attachment_path(slug: str, filename: str) -> str:
    return f"attachments/{slug}/{safe_filename(filename)}"


class _Sanitizer(html.parser.HTMLParser):
    """Re-emits only allow-listed tags and attributes, and points wiki links offline."""

    def __init__(self, pages: set[str], attachments: set[tuple[str, str]]):
        super().__init__(convert_charrefs=True)
        self.pages = pages
        self.attachments = attachments
        self.out: list[str] = []
        self.skip_depth = 0   # inside a dropped <script>/<style> element

    def _url(self, value: str) -> str | None:
        value = value.strip()
        m = ATTACHMENT_LINK.match(value)
        if m:
            key = (m["slug"], safe_filename(m["name"]))
            return "../" + attachment_path(*key) if key in self.attachments else None
        m = PAGE_LINK.match(value)
        if m:
            return f"{m['slug']}.html" if m["slug"] in self.pages else None
        scheme = re.match(r"^([A-Za-z][A-Za-z0-9+.-]*):", value)
        if scheme:
            return value if scheme.group(1).lower() in SAFE_SCHEMES else None
        if value.startswith("//"):
            return None
        return value   # relative or fragment

    def handle_starttag(self, tag, attrs):
        if tag in ("script", "style"):
            self.skip_depth += 1
            return
        if self.skip_depth or tag not in ALLOWED_TAGS:
            return
        kept = []
        for name, value in attrs:
            if name not in ALLOWED_ATTRS.get(tag, set()) or value is None:
                continue
            if name in URL_ATTRS:
                value = self._url(value)
                if value is None:
                    continue
            if name == "class" and not re.fullmatch(r"language-[A-Za-z0-9_+-]{1,40}", value):
                continue
            kept.append(f' {name}="{html.escape(value, quote=True)}"')
        self.out.append(f"<{tag}{''.join(kept)}>")

    def handle_startendtag(self, tag, attrs):
        self.handle_starttag(tag, attrs)

    def handle_endtag(self, tag):
        if tag in ("script", "style"):
            self.skip_depth = max(0, self.skip_depth - 1)
            return
        if self.skip_depth or tag not in ALLOWED_TAGS or tag in VOID_TAGS:
            return
        self.out.append(f"</{tag}>")

    def handle_data(self, data):
        if not self.skip_depth:
            self.out.append(html.escape(data, quote=False))


def sanitize(fragment: str, pages: set[str], attachments: set[tuple[str, str]]) -> str:
    s = _Sanitizer(pages, attachments)
    s.feed(fragment)
    s.close()
    return "".join(s.out)


def read_export(lines, domain: str):
    """Parse and check an export. Every row must belong to `domain`."""
    pages, attachments = {}, {}
    for n, raw in enumerate(lines, 1):
        raw = raw.strip()
        if not raw:
            continue
        try:
            row = json.loads(raw)
        except json.JSONDecodeError as exc:
            raise ExportError(f"line {n}: not JSON ({exc.msg})") from None
        if row.get("domain") != domain:
            raise ExportError(f"line {n}: row for domain {row.get('domain')!r}, expected {domain!r}")
        slug = row.get("slug") or ""
        if not SLUG_RE.match(slug):
            raise ExportError(f"line {n}: slug {slug!r} is not a wiki slug")
        kind = row.get("kind")
        if kind == "page":
            if slug in pages:
                raise ExportError(f"line {n}: page {slug!r} appears twice")
            if not isinstance(row.get("title"), str) or not isinstance(row.get("html"), str):
                raise ExportError(f"line {n}: page {slug!r} has no title or html")
            pages[slug] = row
        elif kind == "attachment":
            try:
                data = base64.b64decode(row.get("data_b64") or "", validate=True)
            except ValueError:
                raise ExportError(f"line {n}: attachment on {slug!r} is not base64") from None
            key = (slug, safe_filename(row.get("filename") or ""))
            attachments[key] = data
        else:
            raise ExportError(f"line {n}: unknown kind {kind!r}")
    orphans = sorted({s for s, _ in attachments} - set(pages))
    if orphans:
        raise ExportError(f"attachments for pages that are not in the export: {', '.join(orphans)}")
    return pages, attachments


def _png_48(rgb=(0x2f, 0x6f, 0xb5)) -> bytes:
    """A plain 48x48 PNG: zimwriterfs requires an illustration of exactly that size."""
    row = b"\x00" + bytes(rgb) * 48
    raw = row * 48

    def chunk(kind: bytes, body: bytes) -> bytes:
        return struct.pack(">I", len(body)) + kind + body + struct.pack(">I", zlib.crc32(kind + body) & 0xFFFFFFFF)

    ihdr = struct.pack(">IIBBBBB", 48, 48, 8, 2, 0, 0, 0)
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr) + chunk(b"IDAT", zlib.compress(raw, 9)) + chunk(b"IEND", b"")


def _doc(title: str, body: str, lang: str, back: str | None) -> str:
    nav = f'<nav><a href="{back}">Contents</a></nav>\n' if back else ""
    return (
        f'<!DOCTYPE html>\n<html lang="{html.escape(lang)}">\n<head>\n<meta charset="utf-8">\n'
        f"<title>{html.escape(title)}</title>\n</head>\n<body>\n{nav}"
        f"<h1>{html.escape(title)}</h1>\n{body}\n</body>\n</html>\n"
    )


def render_site(site: Path, pages: dict, attachments: dict, title: str, lang: str) -> None:
    (site / "pages").mkdir(parents=True)
    slugs = set(pages)
    keys = set(attachments)
    for slug, row in sorted(pages.items()):
        body = sanitize(row["html"], slugs, keys)
        (site / "pages" / f"{slug}.html").write_text(_doc(row["title"], body, lang, "../index.html"), encoding="utf-8")
    for (slug, name), data in attachments.items():
        path = site / attachment_path(slug, name)
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(data)
    items = "\n".join(
        f'<li><a href="pages/{slug}.html">{html.escape(row["title"])}</a></li>'
        for slug, row in sorted(pages.items(), key=lambda kv: (kv[1]["title"].lower(), kv[0]))
    )
    body = f"<ul>\n{items}\n</ul>" if items else "<p>No pages are published yet.</p>"
    (site / "index.html").write_text(_doc(title, body, lang, None), encoding="utf-8")
    (site / "illustration.png").write_bytes(_png_48())


def _sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            h.update(block)
    return h.hexdigest()


def _relink(target_name: str, link: Path) -> None:
    tmp = link.with_name(f".{link.name}.new")
    if tmp.is_symlink() or tmp.exists():
        tmp.unlink()
    os.symlink(target_name, tmp)
    os.replace(tmp, link)


def prune(brand_dir: Path, keep: int) -> list[str]:
    snaps = sorted((p for p in brand_dir.iterdir() if SNAPSHOT_RE.match(p.name)), key=lambda p: p.name)
    current = os.readlink(brand_dir / "current.zim") if (brand_dir / "current.zim").is_symlink() else None
    removed = []
    for old in snaps[:-keep] if keep > 0 else []:
        if old.name == current:
            continue
        old.unlink()
        old.with_suffix(".json").unlink(missing_ok=True)
        removed.append(old.name)
    return removed


def volume_bytes(snapshots_dir: Path) -> int:
    """Bytes the snapshots volume holds: every regular file of every brand (links are not
    counted, a file is counted once)."""
    total = 0
    for root, _dirs, files in os.walk(snapshots_dir):
        for name in files:
            path = Path(root) / name
            try:
                if not path.is_symlink():
                    total += path.stat().st_size
            except OSError:
                continue
    return total


def _would_prune(brand_dir: Path, new_name: str, keep: int) -> list[Path]:
    """The snapshots prune() will remove once ``new_name`` is in place and current."""
    snaps = sorted([p.name for p in brand_dir.iterdir() if SNAPSHOT_RE.match(p.name)] + [new_name])
    return [brand_dir / n for n in (snaps[:-keep] if keep > 0 else []) if n != new_name]


def fit_check(brand_dir: Path, partial: Path, new_name: str, keep: int, max_bytes: int) -> None:
    """Refuse a new snapshot that would take the snapshots volume past ``max_bytes``
    (hugmesh-generator#1607: the mesh's size cap, set in the Studio). The volume is shared by
    every brand, so the cap is on all of it. The space the new snapshot frees by pushing older
    ones out of the kept set is counted; the partial file is already on the volume. 0 = no cap.
    On a refusal the partial file is removed and the last good snapshot stays served."""
    if not max_bytes or max_bytes <= 0:
        return
    used = volume_bytes(brand_dir.parent)
    freed = 0
    for old in _would_prune(brand_dir, new_name, keep):
        for path in (old, old.with_suffix(".json")):
            try:
                freed += path.stat().st_size
            except OSError:
                pass
    after = used - freed + 4096          # room for the new manifest
    if after > max_bytes:
        size = partial.stat().st_size
        partial.unlink(missing_ok=True)
        raise ExportError(
            f"the new snapshot ({_mib(size)}) would fill the snapshots volume to {_mib(after)}, past its "
            f"{_mib(max_bytes)} cap; the last good snapshot is still served. Keep fewer snapshots, "
            f"or raise the cap in the Studio")


def _mib(n: int) -> str:
    return f"{n / (1024 * 1024):.1f} MiB"


def build(args) -> dict:
    if not DOMAIN_RE.match(args.domain):
        raise ExportError(f"domain {args.domain!r} is not a brand domain")
    stamp = args.stamp or dt.datetime.now(dt.timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    if not STAMP_RE.match(stamp):
        raise ExportError(f"stamp {stamp!r} is not YYYYMMDDTHHMMSSZ")
    with (open(args.input, encoding="utf-8") if args.input != "-" else sys.stdin) as f:
        pages, attachments = read_export(f, args.domain)
    if not pages and not args.allow_empty:
        raise ExportError("the export has no published pages; refusing to replace the snapshot with an empty one")

    brand_dir = Path(args.snapshots_dir) / args.domain
    brand_dir.mkdir(parents=True, exist_ok=True)
    name = f"{args.domain}_wiki_{stamp}"
    final = brand_dir / f"{name}.zim"
    if final.exists():
        raise ExportError(f"{final.name} already exists")
    title = args.title or f"{args.domain} wiki"

    with tempfile.TemporaryDirectory(prefix="wiki-zim-", dir=args.work_dir) as work:
        site = Path(work) / "site"
        render_site(site, pages, attachments, title, args.language)
        partial = brand_dir / f".{name}.zim.partial"
        partial.unlink(missing_ok=True)
        cmd = [
            args.zimwriterfs, "--welcome=index.html", "--illustration=illustration.png",
            f"--language={args.language}", f"--title={title[:30]}",
            f"--description=Published pages of the {args.domain} wiki"[:80],
            f"--longDescription=Offline copy of every published page of the {args.domain} wiki, built {stamp}.",
            f"--creator={args.domain}", f"--publisher={args.publisher}",
            f"--name={args.domain}_wiki", "--flavour=published", "--scraper=hugmesh-wiki-zim",
            str(site), str(partial),
        ]
        try:
            subprocess.run(cmd, check=True, stdout=subprocess.DEVNULL, timeout=args.timeout)
            subprocess.run([args.zimcheck, "-A", str(partial)], check=True, stdout=subprocess.DEVNULL, timeout=args.timeout)
        except BaseException:
            partial.unlink(missing_ok=True)
            raise

    fit_check(brand_dir, partial, final.name, args.keep, int(getattr(args, "max_bytes", 0) or 0))
    published = sorted((r.get("published_at") or "" for r in pages.values()), reverse=True)
    manifest = {
        "schema": 1,
        "domain": args.domain,
        "file": final.name,
        "built_at": stamp,
        "pages": len(pages),
        "attachments": len(attachments),
        "latest_published_at": published[0] if published and published[0] else None,
        "size_bytes": partial.stat().st_size,
        "sha256": _sha256(partial),
        "zimcheck": "passed",
        "export_sha256": getattr(args, "export_sha256", None),
    }
    os.replace(partial, final)
    final.with_suffix(".json").write_text(json.dumps(manifest, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    _relink(final.name, brand_dir / "current.zim")
    _relink(final.with_suffix(".json").name, brand_dir / "current.json")
    manifest["pruned"] = prune(brand_dir, args.keep)
    return manifest


def main(argv=None) -> int:
    p = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    p.add_argument("--domain", required=True, help="the brand domain the export was taken for")
    p.add_argument("--input", default="-", help="export JSON Lines (default: stdin)")
    p.add_argument("--snapshots-dir", required=True)
    p.add_argument("--work-dir", default=None, help="where the HTML tree is rendered (default: the system temp dir)")
    p.add_argument("--title", default=None)
    p.add_argument("--language", default="eng", help="ISO 639-3 code (default: eng)")
    p.add_argument("--publisher", default="HugMesh")
    p.add_argument("--keep", type=int, default=3, help="snapshots to keep per brand (default: 3)")
    p.add_argument("--stamp", default=None, help=argparse.SUPPRESS)
    p.add_argument("--allow-empty", action="store_true", help="pack a brand with no published pages")
    p.add_argument("--timeout", type=int, default=1800)
    p.add_argument("--max-bytes", type=int, default=0,
                   help="refuse a snapshot that would take the snapshots dir past this many bytes (0 = no cap)")
    p.add_argument("--zimwriterfs", default="zimwriterfs")
    p.add_argument("--zimcheck", default="zimcheck")
    p.add_argument("--export-sha256", default=None, help=argparse.SUPPRESS)
    args = p.parse_args(argv)
    try:
        manifest = build(args)
    except ExportError as exc:
        print(f"wiki-zim: {exc}", file=sys.stderr)
        return 2
    except subprocess.CalledProcessError as exc:
        print(f"wiki-zim: {Path(exc.cmd[0]).name} failed with status {exc.returncode}", file=sys.stderr)
        return 3
    print(json.dumps(manifest, sort_keys=True))
    return 0


if __name__ == "__main__":
    sys.exit(main())
