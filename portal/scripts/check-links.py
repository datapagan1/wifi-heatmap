"""Validate generated internal HTML links, assets and anchors without network requests."""

import argparse
from html.parser import HTMLParser
from pathlib import Path
from urllib.parse import unquote, urljoin, urlsplit


class Page(HTMLParser):
    def __init__(self):
        super().__init__(convert_charrefs=True)
        self.ids = set()
        self.links = []
        self.external_assets = []

    def handle_starttag(self, tag, attrs):
        values = dict(attrs)
        if values.get("id"):
            self.ids.add(values["id"])
        if tag == "a" and values.get("name"):
            self.ids.add(values["name"])
        for attr in ("href", "src"):
            if values.get(attr):
                link = values[attr]
                self.links.append(link)
                remote = urlsplit(link)
                if (
                    remote.netloc
                    and remote.scheme in ("http", "https", "")
                    and (
                        attr == "src"
                        or tag == "link"
                        and values.get("rel", "")
                        in {
                            "stylesheet",
                            "preconnect",
                            "dns-prefetch",
                            "preload",
                            "modulepreload",
                            "icon",
                        }
                    )
                ):
                    self.external_assets.append(link)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--base", default="/")
    parser.add_argument(
        "--allow-missing-reference", action="store_true", help="Local site-only trial, never CI."
    )
    args = parser.parse_args()
    root = args.directory.resolve()
    prefix = args.base.rstrip("/") + "/"
    pages = {}
    for file in root.rglob("*.html"):
        page = Page()
        page.feed(file.read_text(encoding="utf-8"))
        pages[file.resolve()] = page
    assert (root / "index.html") in pages, "No landing page"
    if not args.allow_missing_reference:
        assert (root / "reference/index.html") in pages, "No generated Kotlin reference"
    failures = []
    checked = 0
    for file, page in pages.items():
        relative = file.relative_to(root).as_posix()
        url = prefix + (
            relative.removesuffix("index.html") if file.name == "index.html" else relative
        )
        failures.extend((relative, link, "third-party asset") for link in page.external_assets)
        for link in page.links:
            target = urlsplit(urljoin("https://docs.invalid" + url, link))
            if target.scheme != "https" or target.netloc != "docs.invalid":
                continue
            if not target.path.startswith(prefix):
                failures.append((relative, link, "escapes configured base"))
                continue
            name = unquote(target.path[len(prefix) :])
            dest = (root / name).resolve()
            if dest.is_dir():
                dest /= "index.html"
            if args.allow_missing_reference and name.startswith("reference/") and not dest.exists():
                continue
            checked += 1
            if not dest.is_relative_to(root) or not dest.is_file():
                failures.append((relative, link, "missing target"))
            elif (
                target.fragment
                and dest in pages
                and unquote(target.fragment) not in pages[dest].ids
            ):
                failures.append((relative, link, "missing fragment"))
    for source, link, reason in failures:
        print(f"{source}: {link}: {reason}")
    print(
        f"Checked {checked} internal links/assets across {len(pages)} pages; {len(failures)} failures"
    )
    if failures:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
