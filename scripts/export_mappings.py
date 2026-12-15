#!/usr/bin/env python3
"""
Export compact Intermediary -> Mojang Named Tiny v2 mappings (.tiny.gz) for Minecraft 1.21.11
from the local Fabric Loom cache directly into config/mcmcp_mappings.tiny.gz (or a custom output path).

Strips unused official/obfuscated columns, parameter names, and comments so the resulting
gzipped mapping file is tiny (~400-700 KB) and lazy-loads in <150ms inside SymbolResolver.
"""

import argparse
import gzip
import pathlib
import sys


def find_loom_tiny(repo_root: pathlib.Path) -> pathlib.Path:
    cache_dir = repo_root / ".gradle" / "loom-cache" / "source_mappings"
    if cache_dir.is_dir():
        candidates = sorted(cache_dir.glob("*.tiny"), key=lambda p: p.stat().st_size, reverse=True)
        if candidates:
            return candidates[0]
    raise FileNotFoundError(
        f"No .tiny mapping file found in {cache_dir}. Run gradlew.bat build once to populate Loom cache."
    )


def export_compact_tiny_gz(src_tiny: pathlib.Path, out_gz: pathlib.Path) -> tuple[int, int, int]:
    classes = 0
    fields = 0
    methods = 0

    out_gz.parent.mkdir(parents=True, exist_ok=True)

    with src_tiny.open("r", encoding="utf-8", errors="replace") as fin, gzip.open(
        out_gz, "wt", encoding="utf-8", compresslevel=9
    ) as fout:
        header = fin.readline()
        if not header.startswith("tiny\t2\t"):
            raise ValueError(f"Unsupported mapping header: {header!r}")
        cols = [c.strip() for c in header.rstrip("\r\n").split("\t")]
        namespaces = cols[3:]
        if "intermediary" not in namespaces:
            raise ValueError(f"Missing 'intermediary' namespace in {namespaces}")
        named_ns = next((n for n in ("named", "mojang", "yarn") if n in namespaces), None)
        if named_ns is None:
            raise ValueError(f"Missing readable namespace (named/mojang/yarn) in {namespaces}")

        inter_idx = namespaces.index("intermediary")
        named_idx = namespaces.index(named_ns)

        fout.write("tiny\t2\t0\tintermediary\tnamed\n")

        for line in fin:
            if line.startswith("c\t"):
                parts = line.rstrip("\r\n").split("\t")
                if len(parts) > 1 + max(inter_idx, named_idx):
                    inter = parts[1 + inter_idx]
                    named = parts[1 + named_idx]
                    if inter and named:
                        fout.write(f"c\t{inter}\t{named}\n")
                        classes += 1
            elif line.startswith("\tf\t") or line.startswith("\tm\t"):
                parts = line.rstrip("\r\n").split("\t")
                # \t f|m \t desc \t ns0 \t ns1 ...
                if len(parts) > 3 + max(inter_idx, named_idx):
                    kind = parts[1]
                    inter = parts[3 + inter_idx]
                    named = parts[3 + named_idx]
                    if inter and named and inter != named:
                        fout.write(f"\t{kind}\t_\t{inter}\t{named}\n")
                        if kind == "f":
                            fields += 1
                        else:
                            methods += 1

    return classes, fields, methods


def main() -> int:
    repo_root = pathlib.Path(__file__).resolve().parent.parent
    parser = argparse.ArgumentParser(description="Export compact 1.21.11 Tiny v2 mappings (.tiny.gz)")
    parser.add_argument("--src", type=pathlib.Path, default=None, help="Source .tiny file (auto-detected from Loom cache)")
    parser.add_argument(
        "--out",
        type=pathlib.Path,
        default=repo_root / "build" / "mcmcp_mappings.tiny.gz",
        help="Destination .tiny.gz file",
    )
    args = parser.parse_args()

    src = args.src if args.src else find_loom_tiny(repo_root)
    classes, fields, methods = export_compact_tiny_gz(src, args.out)
    size_kb = args.out.stat().st_size / 1024.0
    print(
        f"Exported {args.out} ({size_kb:.1f} KB): "
        f"{classes} classes, {fields} fields, {methods} methods from {src.name}"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())