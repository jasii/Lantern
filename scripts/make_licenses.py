"""Writes the list behind the "Open source licenses" page, the same file for the website and the Android app.

Run from the repo root after adding, removing or updating a dependency (needs uv, frontend/node_modules and the Android build):

    python3 scripts/make_licenses.py

Names and license texts come from the packages themselves. What no package manager lists (the tools in the containers, the
fonts and the icons) is in OTHER below, with its texts in scripts/licenses/. Versions are left out, because the server's
images pick up newer ones by themselves. It stops when an Android library is new to it or its license is not the expected one.
"""
from __future__ import annotations

import json
import re
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
from email.parser import Parser
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
TEXTS = Path(__file__).resolve().parent / "licenses"
ASSETS = ROOT / "android/app/src/main/assets"
OUTPUTS = [ROOT / "frontend/src/settings/licenses.json", ASSETS / "licenses.json"]
GRADLE_CACHE = Path.home() / ".gradle/caches/modules-2/files-2.1"

# Android libraries by the start of their "group:name", the first match wins: (start, name on the page, project page).
ANDROID = [
    ("androidx.compose", "Jetpack Compose", "https://github.com/androidx/androidx"),
    ("androidx.glance:glance-appwidget-external-protobuf", "Protocol Buffers", "https://github.com/protocolbuffers/protobuf"),
    ("androidx.media3:", "AndroidX Media3", "https://github.com/androidx/media"),
    ("androidx.", "AndroidX libraries", "https://github.com/androidx/androidx"),
    ("com.google.accompanist:", "Accompanist", "https://github.com/google/accompanist"),
    ("com.google.android.datatransport:", "Firebase Data Transport", "https://github.com/firebase/firebase-android-sdk"),
    ("com.google.firebase:firebase-encoders", "Firebase Encoders", "https://github.com/firebase/firebase-android-sdk"),
    ("com.google.guava:", "Guava", "https://github.com/google/guava"),
    ("com.google.zxing:", "ZXing", "https://github.com/zxing/zxing"),
    ("com.squareup.okhttp3:", "OkHttp", "https://github.com/square/okhttp"),
    ("com.squareup.okio:", "Okio", "https://github.com/square/okio"),
    ("io.coil-kt:", "Coil", "https://github.com/coil-kt/coil"),
    ("javax.inject:", "javax.inject", "https://github.com/javax-inject/javax-inject"),
    ("org.jetbrains.kotlinx:kotlinx-coroutines", "Kotlin coroutines", "https://github.com/Kotlin/kotlinx.coroutines"),
    ("org.jetbrains.kotlinx:kotlinx-serialization", "Kotlin serialization", "https://github.com/Kotlin/kotlinx.serialization"),
    ("org.jetbrains.kotlin:", "Kotlin", "https://github.com/JetBrains/kotlin"),
    ("org.jetbrains:annotations", "JetBrains Java Annotations", "https://github.com/JetBrains/java-annotations"),
    ("org.jspecify:", "JSpecify", "https://github.com/jspecify/jspecify"),
]
# Google's own SDK, not open source.
ANDROID_CLOSED = ("com.google.android.gms:",)

APACHE = "Apache-2.0"
# (group on the page, name, license, project page, text files)
OTHER = [
    ("Tools", "yt-dlp", "Unlicense", "https://github.com/yt-dlp/yt-dlp", ["yt-dlp.txt"]),
    ("Tools", "Astring (inside yt-dlp)", "MIT", "https://github.com/davidbonnet/astring", ["astring.txt"]),
    ("Tools", "Meriyah (inside yt-dlp)", "ISC", "https://github.com/meriyah/meriyah", ["meriyah.txt"]),
    ("Tools", "FFmpeg", "GPL-2.0-or-later", "https://ffmpeg.org", ["ffmpeg.txt", "gpl-2.0.txt"]),
    ("Tools", "7-Zip", "LGPL-2.1-or-later AND BSD-3-Clause", "https://www.7-zip.org", ["7zip.txt", "lgpl-2.1.txt"]),
    ("Tools", "libarchive", "BSD-2-Clause", "https://github.com/libarchive/libarchive", ["libarchive.txt"]),
    ("Tools", "Python", "PSF-2.0", "https://www.python.org", ["python.txt"]),
    ("Tools", "Debian", "Various", "https://www.debian.org/legal/licenses/", []),
    ("Fonts and icons", "Baloo 2", "OFL-1.1", "https://github.com/EkType/Baloo2", [ASSETS / "OFL-Baloo2.txt"]),
    ("Fonts and icons", "Dongle", "OFL-1.1", "https://github.com/yangheeryu/Dongle", [ASSETS / "OFL-Dongle.txt"]),
    ("Fonts and icons", "Material Icons", APACHE, "https://github.com/google/material-design-icons", ["apache-2.0.txt"]),
]
# Where a package's own metadata is vague; checked against its license files.
PYTHON_LICENSE = {"uvloop": "MIT OR Apache-2.0", "webauthn": "BSD-3-Clause"}


def android() -> list[tuple[str, str, str, str]]:
    out = subprocess.run(
        ["./gradlew", "-q", ":app:dependencies", "--configuration", "releaseRuntimeClasspath"],
        cwd=ROOT / "android", check=True, capture_output=True, text=True,
    ).stdout
    found = {}
    for group, name, asked, used in re.findall(r"--- ([\w.-]+):([\w.-]+)(?::([\w.-]+))?(?: -> ([\w.-]+))?", out):
        version = used or asked
        if version:
            found[f"{group}:{name}"] = version
    items = {}
    for module, version in sorted(found.items()):
        if module.startswith(ANDROID_CLOSED) or module.endswith("-bom"):
            continue
        match = next(((name, url) for start, name, url in ANDROID if module.startswith(start)), None)
        if not match:
            sys.exit(f"{module} is new: add it to ANDROID in {__file__}")
        bsd = match[0] == "Protocol Buffers"
        license_name = pom_license(module, version)
        if ("BSD-3-Clause" if bsd else "Apache") not in license_name:
            sys.exit(f"{module} {version} says its license is {license_name or 'unknown'}: add it by hand")
        items[match[0]] = (match[0], "BSD-3-Clause" if bsd else APACHE, match[1], read("protobuf.txt" if bsd else "apache-2.0.txt"))
    return list(items.values())


def pom_license(module: str, version: str) -> str:
    group, name = module.split(":")
    for pom in (GRADLE_CACHE / group / name / version).glob("*/*.pom"):
        tree = ET.fromstring(re.sub(r'\sxmlns="[^"]+"', "", pom.read_text("utf8"), count=1))
        names = [n.text or "" for n in tree.findall("licenses/license/name")]
        parent = tree.find("parent")
        if not names and parent is not None:
            return pom_license(f"{parent.findtext('groupId')}:{parent.findtext('artifactId')}", parent.findtext("version") or "")
        return ", ".join(names)
    return ""


def website() -> list[tuple[str, str, str, str]]:
    items, seen = [], set()

    def add(folder: Path) -> None:
        meta = json.loads((folder / "package.json").read_text("utf8"))
        if meta["name"] in seen:
            return
        seen.add(meta["name"])
        texts = [p.read_text("utf8") for p in sorted(folder.glob("LICEN[SC]E*"))]
        if not texts:
            sys.exit(f"{meta['name']} has no license file")
        repo = meta.get("repository", "")
        repo = repo if isinstance(repo, str) else repo.get("url", "")
        items.append((meta["name"], meta["license"], re.sub(r"^git\+|\.git$", "", repo) or meta.get("homepage", ""), "\n\n".join(texts)))
        # pnpm keeps a package's own dependencies next to it.
        for dep in meta.get("dependencies", {}):
            add((folder.resolve().parent / dep))

    modules = ROOT / "frontend/node_modules"
    for name in json.loads((ROOT / "frontend/package.json").read_text("utf8")).get("dependencies", {}):
        add(modules / name)
    return items


def server() -> list[tuple[str, str, str, str]]:
    items = []
    with tempfile.TemporaryDirectory() as tmp:
        subprocess.run(
            ["uv", "pip", "install", "-q", "--python-platform", "x86_64-manylinux_2_28", "--python-version", "3.11",
             "--only-binary", ":all:", "--target", tmp, "-r", str(ROOT / "backend/requirements.txt")], check=True,
        )
        for info in Path(tmp).glob("*.dist-info"):
            meta = Parser().parsestr((info / "METADATA").read_text("utf8"), headersonly=True)
            name = meta["Name"]
            license_name = PYTHON_LICENSE.get(name.lower()) or meta["License-Expression"] or (meta["License"] or "").strip()
            files = sorted(p for p in info.rglob("*") if p.is_file() and re.match(r"(licen[sc]e|copying|notice)", p.name, re.I))
            if not files or not re.fullmatch(r"[\w.+-]+( (OR|AND) [\w.+-]+)*", license_name):
                sys.exit(f"{name}: license {license_name!r}, files {files}: add it to PYTHON_LICENSE")
            links = dict(reversed([re.split(r",\s*", u, maxsplit=1) for u in meta.get_all("Project-URL") or []]))
            links = {k.lower(): v for k, v in links.items()}
            url = next((links[k] for k in ("source", "repository", "source code", "github", "homepage", "documentation") if k in links), meta["Home-page"] or "")
            items.append((name, license_name, url, "\n\n".join(p.read_text("utf8") for p in files)))
    return items


def read(name: str | Path) -> str:
    return (TEXTS / name).read_text("utf8")


MARKER = re.compile(r"([-*•+]|\d{1,3}(\.\d+)*[.)]|[A-Za-z][.)]|[ivx]{2,4}[.)]|\([A-Za-z0-9]{1,4}\))\s")


def reflow(text: str) -> str:
    """The text with its 80 column wrapping undone, so it reads well at any width. Not a word is changed.

    A line stays its own when it starts a list item or a copyright line, is a ruled line, is a file path, is
    set in further than the line above, or follows a short one. Tables stay as they are.
    """
    paragraphs = []
    for block in re.split(r"\n\s*\n", text.replace("\r\n", "\n").replace("\f", "\n").expandtabs().strip("\n")):
        lines = [line.rstrip() for line in block.splitlines() if line.strip()]
        margin = min((len(line) - len(line.lstrip()) for line in lines), default=0)
        lines = [line.strip() if margin > 15 else line[margin:] for line in lines]  # Set far in: a centred title.
        if sum(bool(re.search(r"\S {3,}\S", line)) for line in lines) > 1:
            paragraphs.append("\n".join(lines))  # A table.
            continue
        out, above, item = [], "", False
        for line in lines:
            words = line.lstrip()
            deeper = len(line) - len(words) > len(above) - len(above.lstrip())
            starts = bool(MARKER.match(words)) and not (above and re.search(r"[a-z,]$", above) and re.match(r"[A-Za-z][.)]", words))
            ruled = not re.search(r"\w", line) or not re.search(r"\w", above)
            path = "/" in words and " " not in words
            if out and not (len(above) < 50 or path or starts or words.startswith("Copyright") or ruled or (deeper and not item)):
                out[-1] += " " + words
            else:
                out.append(line)
                item = starts
            above = line
        paragraphs.append("\n".join(out).lstrip())
    return "\n\n".join(p for p in paragraphs if p)


def main() -> None:
    groups = {"Android app": android(), "Website": website(), "Server": server()}
    for group, name, license_name, url, files in OTHER:
        groups.setdefault(group, []).append((name, license_name, url, "\n\n".join(read(f).strip("\n") for f in files)))
    texts: list[str] = []
    out = []
    for title, items in groups.items():
        rows = []
        for name, license_name, url, text in items if title in ("Tools", "Fonts and icons") else sorted(items, key=lambda i: i[0].lower()):
            text, original = reflow(text), text
            assert text.split() == original.split(), name
            if text and text not in texts:
                texts.append(text)
            if not url.startswith("https://"):
                sys.exit(f"{name} has no https project page: {url!r}")
            rows.append({"name": name, "license": license_name, "url": url, "text": texts.index(text) if text else None})
        out.append({"title": title, "items": rows})
    body = json.dumps({"groups": out, "texts": texts}, ensure_ascii=False, indent=1) + "\n"
    for path in OUTPUTS:
        path.write_text(body, "utf8")
    print(f"{sum(len(g['items']) for g in out)} projects, {len(texts)} texts, {len(body) // 1024} KB")


if __name__ == "__main__":
    main()
