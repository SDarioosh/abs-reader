#!/usr/bin/env python3
"""Audit an Audiobookshelf library for missing or messy metadata.

Read-only: only issues GET requests. Standard library only (Python 3.8+).

Usage:
  export ABS_URL=http://localhost:13378
  export ABS_TOKEN=<API token: ABS web UI > Settings > Users > your user>
  python3 audit_abs_library.py                    # all libraries
  python3 audit_abs_library.py --ebooks-only      # only items with an ebook
  python3 audit_abs_library.py --library "Books" --csv audit.csv
"""
import argparse
import csv
import json
import os
import re
import sys
import urllib.error
import urllib.parse
import urllib.request
from collections import Counter

# Junk commonly left in titles by downloads / rips.
MESSY = re.compile(
    r"(\[.*?\]|\((?:retail|epub|mobi|azw3?|pdf|unabridged|z-?lib\w*|"
    r"book\s*\d+|[^)]*#\s*\d+[^)]*)\)|_|\.epub$|\.mp3$|\bz-?library\b|\s{2,})",
    re.I,
)
ISBN_RE = re.compile(r"^(97[89])?\d{9}[\dXx]$")


def api(base, token, path, **params):
    url = f"{base.rstrip('/')}/api/{path}"
    if params:
        url += "?" + urllib.parse.urlencode(params)
    req = urllib.request.Request(url, headers={"Authorization": f"Bearer {token}"})
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            return json.load(r)
    except urllib.error.HTTPError as e:
        sys.exit(f"HTTP {e.code} for {url}: {e.reason} (check ABS_URL / ABS_TOKEN)")
    except urllib.error.URLError as e:
        sys.exit(f"Cannot reach {url}: {e.reason}")


def check(item):
    """Return a list of issue codes for one library item."""
    media = item.get("media") or {}
    md = media.get("metadata") or {}
    issues = []
    title = (md.get("title") or "").strip()
    if not title:
        issues.append("no_title")
    elif MESSY.search(title):
        issues.append("messy_title")
    if not (md.get("authorName") or "").strip():
        issues.append("no_author")
    if not (md.get("seriesName") or "").strip():
        issues.append("no_series")
    isbn = (md.get("isbn") or "").replace("-", "").strip()
    asin = (md.get("asin") or "").strip()
    if not isbn and not asin:
        issues.append("no_isbn_or_asin")
    elif isbn and not ISBN_RE.match(isbn):
        issues.append("bad_isbn")
    if not (md.get("description") or "").strip():
        issues.append("no_description")
    if not md.get("publishedYear"):
        issues.append("no_year")
    if not (md.get("genres") or []):
        issues.append("no_genres")
    if not media.get("coverPath"):
        issues.append("no_cover")
    return issues


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--url", default=os.environ.get("ABS_URL", "http://localhost:13378"))
    ap.add_argument("--token", default=os.environ.get("ABS_TOKEN"))
    ap.add_argument("--library", help="Only this library (name or id)")
    ap.add_argument("--ebooks-only", action="store_true", help="Only items that have an ebook file")
    ap.add_argument("--csv", help="Write per-book results to this CSV file")
    ap.add_argument("--ignore", default="", help="Comma-separated issue codes to ignore, e.g. no_series,no_genres")
    args = ap.parse_args()
    if not args.token:
        sys.exit("Set ABS_TOKEN or pass --token")
    ignore = {s.strip() for s in args.ignore.split(",") if s.strip()}

    libs = [l for l in api(args.url, args.token, "libraries")["libraries"] if l.get("mediaType") == "book"]
    if args.library:
        libs = [l for l in libs if args.library in (l["id"], l["name"])]
    if not libs:
        sys.exit("No matching book libraries found")

    rows, totals = [], Counter()
    n_items = 0
    for lib in libs:
        data = api(args.url, args.token, f"libraries/{lib['id']}/items", limit=0, minified=1)
        for item in data.get("results", []):
            media = item.get("media") or {}
            has_ebook = bool(media.get("ebookFormat") or media.get("ebookFile"))
            if args.ebooks_only and not has_ebook:
                continue
            n_items += 1
            issues = [i for i in check(item) if i not in ignore]
            totals.update(issues)
            md = media.get("metadata") or {}
            if issues:
                rows.append({
                    "library": lib["name"],
                    "title": md.get("title") or "",
                    "author": md.get("authorName") or "",
                    "ebook": "yes" if has_ebook else "no",
                    "path": item.get("relPath") or item.get("path") or "",
                    "issues": ";".join(issues),
                })

    print(f"Audited {n_items} items in {len(libs)} librar{'y' if len(libs)==1 else 'ies'}; "
          f"{len(rows)} have at least one issue.\n")
    print("Issue counts:")
    for code, n in totals.most_common():
        print(f"  {code:<18}{n:>6}  ({n * 100 // max(n_items, 1)}%)")

    worst = sorted(rows, key=lambda r: -len(r["issues"].split(";")))[:20]
    if worst:
        print("\nWorst 20:")
        for r in worst:
            print(f"  - {r['title'] or '(untitled)'} / {r['author'] or '?'}: {r['issues']}")
            print(f"      {r['path']}")

    if args.csv:
        with open(args.csv, "w", newline="", encoding="utf-8") as f:
            w = csv.DictWriter(f, fieldnames=["library", "title", "author", "ebook", "path", "issues"])
            w.writeheader()
            w.writerows(rows)
        print(f"\nWrote {len(rows)} rows to {args.csv}")


if __name__ == "__main__":
    main()
