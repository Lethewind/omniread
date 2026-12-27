#!/usr/bin/env python3
"""Mechanical boundary checks for the OmniRead repository.

Scans git-tracked source, docs and sample metadata for:
  * personal / machine-local filesystem paths
  * corporate email addresses
  * non-public (RFC1918 / loopback / link-local) IPv4 addresses
  * obvious credentials (private keys, AKIDs, URL userinfo, secret assignments)
  * hard cross-flavor references (main <-> compat3d <-> spatial)

APK inspection reads only the standard string pools -- DEX string_ids and
the binary AXML string pool (UTF-8 and UTF-16) -- never arbitrary printable
bytes in code sections. Two modes are available:
  * --compat-apk PATH: privacy checks plus a zero hard-reference gate for
    spatial SDK references (compat3d build must not link the spatial flavor)
  * --spatial-apk PATH: privacy checks only

Output contains relative file names and redacted counts only -- never the
matched text. Exit status is non-zero when any checked finding is reported.

Usage:
  check-boundaries.py [--hashes] [--compat-apk PATH | --spatial-apk PATH]
"""

from __future__ import annotations

import argparse
import hashlib
import os
import re
import struct
import subprocess
import sys
import zipfile

TEXT_SUFFIXES = {
    ".kt", ".java", ".kts", ".xml", ".gradle", ".properties", ".json",
    ".md", ".txt", ".pro", ".cfg", ".conf", ".yaml", ".yml", ".toml",
    ".gitignore", ".html", ".htm", ".csv", ".sh", ".bash", ".py",
}
TEXT_NAMES = {"gradlew", "README", "README.md", ".gitignore"}

# --- patterns (never printed; only match counts are reported) ---------------

HOME_PATH = re.compile(
    r"(?:"
    r"/(?:home|data00/home|Users|root|var/home|mnt/home)/[A-Za-z0-9._\-]+"
    r"|[A-Za-z]:\\\\Users\\\\[A-Za-z0-9._\-]+"
    r")"
)

EMAIL = re.compile(r"[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}")
# Public documentation / placeholder domains are not corporate mailboxes.
EMAIL_ALLOWED_DOMAINS = {
    "example.com", "example.org", "example.net", "test.com", "tests.com",
    "localhost", "domain.com", "email.com", "example.io", "sample.com",
}

IPV4 = re.compile(r"(?<![\d.])(?:\d{1,3}\.){3}\d{1,3}(?![\d.])")

PEM_KEY = re.compile(r"-----BEGIN (?:RSA |EC |OPENSSH |DSA |PGP )?PRIVATE KEY-----")
AWS_AKID = re.compile(r"\bAKIA[0-9A-Z]{16}\b")
URL_USERINFO = re.compile(r"[a-zA-Z][a-zA-Z0-9+.-]*://[^/\s:@\"']+:[^/\s:@\"']+@")
SECRET_ASSIGN = re.compile(
    r"(?i)\b(?:password|passwd|pwd|secret|token|api[_-]?key|access[_-]?key|"
    r"auth(?:orization)?)\b\s*[:=]\s*"
    r"['\"]([^'\"\n]{4,})['\"]"
)
PLACEHOLDER_VALUES = re.compile(
    r"^(?:<[^>]+>|\$\{[^}]+\}|\{\{[^}]+\}\}|\*+|x+|your[-_a-z]*|"
    r"changeme|null|none|example|placeholder|redacted|test[-_a-z0-9]*)$",
    re.IGNORECASE,
)

# Flavor boundary rules, applied only to Kotlin/XML source sets.
SPATIAL_SDK = re.compile(r"com[./]pico[./]spatial", re.IGNORECASE)
SPATIAL_META = re.compile(r"pico[._]spatial", re.IGNORECASE)
COMPAT3D = re.compile(r"\bcompat3d\b", re.IGNORECASE)

SOURCE_SET_PREFIXES = ("app/src/main/", "app/src/spatial/", "app/src/compat3d/")

# Kotlin qualified labels such as ``this@ReadingDesk`` /
# ``return@showForm`` are language syntax, not mailboxes. The keyword before
# '@' is a Kotlin label receiver/jump target, so only that labeled token is
# masked; ordinary addresses (including string literals) stay matched.
KOTLIN_LABEL_REF = re.compile(
    r"\b(?:this|super|return|break|continue)@[A-Za-z_][A-Za-z0-9_]*"
)

CATEGORIES = ("paths", "emails", "private_ips", "secrets", "flavor_refs")

# --- binary pool parsing ----------------------------------------------------

DEX_MAGIC = b"dex\n"
RES_XML_TYPE = 0x0003
RES_STRING_POOL_TYPE = 0x0001
STRING_POOL_UTF8_FLAG = 0x100
DEX_HEADER_SIZE = 0x70


class ApkFormatError(ValueError):
    """Raised when an APK entry has a malformed string pool."""


def _uleb128(data: bytes, pos: int) -> tuple[int, int]:
    value = 0
    shift = 0
    while True:
        if pos >= len(data):
            raise ApkFormatError("truncated uleb128")
        byte = data[pos]
        pos += 1
        value |= (byte & 0x7F) << shift
        if not byte & 0x80:
            return value, pos
        shift += 7
        if shift > 28:
            raise ApkFormatError("invalid uleb128")


def _utf8_length(data: bytes, pos: int) -> tuple[int, int]:
    """Decode a UTF-8/UTF-16 length prefix used by AXML string pools."""
    if pos >= len(data):
        raise ApkFormatError("truncated string length")
    first = data[pos]
    if first & 0x80:
        if pos + 1 >= len(data):
            raise ApkFormatError("truncated string length")
        return ((first & 0x7F) << 8) | data[pos + 1], pos + 2
    return first, pos + 1


def parse_dex_strings(blob: bytes) -> list[str]:
    """Read strings only through the DEX header's string_ids table."""
    if len(blob) < DEX_HEADER_SIZE or blob[:4] != DEX_MAGIC:
        raise ApkFormatError("not a DEX file")
    count = struct.unpack_from("<I", blob, 56)[0]
    ids_off = struct.unpack_from("<I", blob, 60)[0]
    ids_end = ids_off + 4 * count
    if ids_off > len(blob) or ids_end > len(blob):
        raise ApkFormatError("DEX string_ids out of bounds")

    strings: list[str] = []
    for index in range(count):
        data_off = struct.unpack_from("<I", blob, ids_off + 4 * index)[0]
        if data_off >= len(blob):
            raise ApkFormatError("DEX string data offset out of bounds")
        _, pos = _uleb128(blob, data_off)  # UTF-16 code-unit length
        end = blob.find(b"\x00", pos)
        if end < 0:
            raise ApkFormatError("unterminated DEX string")
        strings.append(blob[pos:end].decode("utf-8", errors="replace"))
    return strings


def parse_axml_strings(blob: bytes) -> list[str]:
    """Read the first string pool chunk of a binary Android XML document."""
    if len(blob) < 8 or struct.unpack_from("<H", blob, 0)[0] != RES_XML_TYPE:
        raise ApkFormatError("not a binary XML file")

    pos = 8
    while pos + 8 <= len(blob):
        chunk_type, header_size, chunk_size = struct.unpack_from("<HHI", blob, pos)
        if chunk_size < 8 or pos + chunk_size > len(blob):
            raise ApkFormatError("XML chunk out of bounds")
        if chunk_type == RES_STRING_POOL_TYPE:
            if header_size < 28 or chunk_size < header_size:
                raise ApkFormatError("invalid string pool header")
            count, _, flags, strings_start, _ = struct.unpack_from(
                "<IIIII", blob, pos + 8
            )
            if strings_start < header_size or strings_start > chunk_size:
                raise ApkFormatError("invalid string pool offset")

            offsets_base = pos + header_size
            offsets_end = offsets_base + 4 * count
            data_base = pos + strings_start
            chunk_end = pos + chunk_size
            if offsets_end > data_base or offsets_end > chunk_end:
                raise ApkFormatError("string offset table out of bounds")
            utf8 = bool(flags & STRING_POOL_UTF8_FLAG)
            strings: list[str] = []
            for index in range(count):
                offset = struct.unpack_from("<I", blob, offsets_base + 4 * index)[0]
                cursor = data_base + offset
                if cursor >= chunk_end:
                    raise ApkFormatError("string offset out of bounds")
                if utf8:
                    _, cursor = _utf8_length(blob, cursor)  # UTF-16 length
                    byte_len, cursor = _utf8_length(blob, cursor)
                    end = cursor + byte_len
                    if end > chunk_end:
                        raise ApkFormatError("string length out of bounds")
                    strings.append(blob[cursor:end].decode("utf-8", errors="replace"))
                else:
                    if cursor + 2 > chunk_end:
                        raise ApkFormatError("truncated UTF-16 string length")
                    char_len = struct.unpack_from("<H", blob, cursor)[0]
                    cursor += 2
                    if char_len & 0x8000:
                        if cursor + 2 > chunk_end:
                            raise ApkFormatError("truncated UTF-16 string length")
                        char_len = (
                            ((char_len & 0x7FFF) << 16)
                            | struct.unpack_from("<H", blob, cursor)[0]
                        )
                        cursor += 2
                    end = cursor + char_len * 2
                    if end > chunk_end:
                        raise ApkFormatError("string length out of bounds")
                    strings.append(
                        blob[cursor:end].decode("utf-16-le", errors="replace")
                    )
            return strings
        pos += chunk_size

    raise ApkFormatError("binary XML has no string pool")


def is_text_file(rel_path: str) -> bool:
    name = os.path.basename(rel_path)
    if name in TEXT_NAMES:
        return True
    _, ext = os.path.splitext(name)
    return ext.lower() in TEXT_SUFFIXES


def valid_ipv4(text: str) -> str | None:
    parts = text.split(".")
    if len(parts) != 4 or any(not p.isdigit() for p in parts):
        return None
    values = [int(p) for p in parts]
    if any(v > 255 for v in values):
        return None
    return ".".join(str(v) for v in values)


def is_non_public_ip(ip: str) -> bool:
    a, b, c, d = (int(p) for p in ip.split("."))
    if a == 0 and b == 0 and c == 0 and d == 0:
        return False  # unspecified bind address, not a reachable host
    if a == 0 or a == 127:
        return True
    if a == 10:
        return True
    if a == 169 and b == 254:
        return True
    if a == 172 and 16 <= b <= 31:
        return True
    if a == 192 and b == 168:
        return True
    if a == 100 and 64 <= b <= 127:  # RFC 6598 CGNAT
        return True
    return False


def count_ips(text: str) -> int:
    total = 0
    for match in IPV4.findall(text):
        ip = valid_ipv4(match)
        if ip and is_non_public_ip(ip):
            total += 1
    return total


def count_emails(text: str, kotlin_labels: bool = False) -> int:
    # Credentials embedded in URLs are reported as secrets, not mailboxes.
    text = URL_USERINFO.sub("", text)
    if kotlin_labels:
        # Kotlin qualified labels (this@Scope, return@label, ...) are syntax,
        # not mailboxes. Mask only the labeled token; real addresses are
        # untouched because they never start with these keyword receivers.
        text = KOTLIN_LABEL_REF.sub(lambda m: " " * len(m.group(0)), text)
    total = 0
    for match in EMAIL.findall(text):
        domain = match.rsplit("@", 1)[-1].lower()
        if domain not in EMAIL_ALLOWED_DOMAINS:
            total += 1
    return total


def count_secrets(text: str) -> int:
    total = len(PEM_KEY.findall(text)) + len(AWS_AKID.findall(text))
    total += len(URL_USERINFO.findall(text))
    for value in SECRET_ASSIGN.findall(text):
        if not PLACEHOLDER_VALUES.match(value.strip()):
            total += 1
    return total


def count_flavor_refs(rel_path: str, text: str) -> int:
    if not rel_path.startswith(SOURCE_SET_PREFIXES):
        return 0
    count = 0
    if rel_path.startswith("app/src/main/"):
        # Main sources compile against both flavors; neither flavor-only SDK
        # nor a flavor marker may be hard-wired here.
        count += len(SPATIAL_SDK.findall(text))
        count += len(COMPAT3D.findall(text))
    elif rel_path.startswith("app/src/spatial/"):
        count += len(COMPAT3D.findall(text))
    elif rel_path.startswith("app/src/compat3d/"):
        count += len(SPATIAL_SDK.findall(text))
    return count


def scan_text(rel_path: str, text: str) -> dict[str, int]:
    is_kotlin = rel_path.endswith(".kt") or rel_path.endswith(".kts")
    return {
        "paths": len(HOME_PATH.findall(text)),
        "emails": count_emails(text, kotlin_labels=is_kotlin),
        "private_ips": count_ips(text),
        "secrets": count_secrets(text),
        "flavor_refs": count_flavor_refs(rel_path, text),
    }


def scan_git_files(repo_root: str) -> list[tuple[str, bytes]]:
    result = subprocess.run(
        ["git", "-C", repo_root, "ls-files", "-z"],
        check=True,
        capture_output=True,
    )
    entries = []
    for raw in result.stdout.split(b"\0"):
        if not raw:
            continue
        rel_path = raw.decode("utf-8", errors="surrogateescape")
        if not is_text_file(rel_path):
            continue
        full = os.path.join(repo_root, rel_path)
        try:
            with open(full, "rb") as handle:
                entries.append((rel_path, handle.read()))
        except OSError:
            # Deleted in the working tree but still tracked: skip unreadable.
            continue
    return entries


def scan_apk(
    apk_path: str, check_flavor: bool = True
) -> tuple[list[tuple[str, dict[str, int]]], str]:
    """Scan standard string pools of DEX files and the binary manifest.

    ``check_flavor`` enables the zero hard-reference gate (compat3d mode);
    spatial mode passes ``False`` because that flavor legitimately contains
    the spatial SDK references.
    """
    digest = hashlib.sha256()
    with open(apk_path, "rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)

    findings: list[tuple[str, dict[str, int]]] = []
    with zipfile.ZipFile(apk_path) as archive:
        for info in archive.infolist():
            name = info.filename
            if name.endswith(".dex"):
                try:
                    strings = parse_dex_strings(archive.read(name))
                except ApkFormatError as exc:
                    raise ApkFormatError(f"{name}: {exc}") from exc
            elif name == "AndroidManifest.xml":
                try:
                    strings = parse_axml_strings(archive.read(name))
                except ApkFormatError as exc:
                    raise ApkFormatError(f"{name}: {exc}") from exc
            else:
                continue

            # Join pool entries with newlines so a match can never span two
            # unrelated strings or glue adjacent pool entries together.
            text = "\n".join(strings)
            counts = {
                "paths": len(HOME_PATH.findall(text)),
                "emails": count_emails(text),
                "private_ips": count_ips(text),
                "secrets": count_secrets(text),
                "flavor_refs": 0,
            }
            if check_flavor:
                # The two patterns overlap on "com.pico.spatial"; dedupe by
                # span within the pooled text.
                spans = set()
                for pattern in (SPATIAL_SDK, SPATIAL_META):
                    for match in pattern.finditer(text):
                        spans.add(match.span())
                counts["flavor_refs"] = len(spans)
            if any(counts.values()):
                findings.append((name, counts))
    return findings, digest.hexdigest()


def repo_head(repo_root: str) -> str:
    result = subprocess.run(
        ["git", "-C", repo_root, "rev-parse", "HEAD"],
        capture_output=True,
        text=True,
    )
    return result.stdout.strip() if result.returncode == 0 else "unborn"


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--hashes", action="store_true",
                        help="print sha256 per scanned file before the report")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--compat-apk",
                      help="compat3d APK: privacy checks plus zero spatial "
                           "hard-reference gate")
    mode.add_argument("--spatial-apk",
                     help="spatial APK: privacy checks only")
    args = parser.parse_args()

    apk_path = args.compat_apk or args.spatial_apk
    apk_flavor_gate = args.compat_apk is not None

    repo_root = subprocess.run(
        ["git", "rev-parse", "--show-toplevel"],
        check=True,
        capture_output=True,
        text=True,
    ).stdout.strip()

    entries = scan_git_files(repo_root)
    rows: list[tuple[str, dict[str, int]]] = []
    totals = {key: 0 for key in CATEGORIES}

    for rel_path, blob in entries:
        text = blob.decode("utf-8", errors="replace")
        counts = scan_text(rel_path, text)
        if any(counts.values()):
            rows.append((rel_path, counts))
        for key in CATEGORIES:
            totals[key] += counts[key]

    if args.hashes:
        for rel_path, blob in entries:
            print(f"{hashlib.sha256(blob).hexdigest()}  {rel_path}")

    print("relative_file " + " ".join(CATEGORIES))
    for rel_path, counts in rows:
        print(f"{rel_path} " + " ".join(str(counts[key]) for key in CATEGORIES))

    apk_findings: list[tuple[str, dict[str, int]]] = []
    apk_hash = None
    if apk_path:
        if not os.path.isfile(apk_path):
            print(f"error: apk not found: {os.path.basename(apk_path)}",
                  file=sys.stderr)
            return 2
        try:
            apk_findings, apk_hash = scan_apk(
                apk_path, check_flavor=apk_flavor_gate
            )
        except ApkFormatError as exc:
            print(f"error: malformed APK entry: {exc}", file=sys.stderr)
            return 2
        for name, counts in apk_findings:
            print(f"apk:{name} " + " ".join(str(counts[key]) for key in CATEGORIES))
            for key in CATEGORIES:
                # In spatial mode flavor_refs is not gated; ignore it even if
                # the parser still reports a count.
                if key == "flavor_refs" and not apk_flavor_gate:
                    continue
                totals[key] += counts[key]

    head = repo_head(repo_root)
    finding_total = sum(totals.values())
    print(
        f"summary: tracked_text_files={len(entries)} findings={finding_total} "
        f"head={head[:12]}"
        + (f" apk_sha256={apk_hash}" if apk_hash else "")
    )
    return 1 if finding_total else 0


if __name__ == "__main__":
    raise SystemExit(main())
