#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""轻页 LanPage 0.0.1 本地多语言词典维护工具。

不调用任何在线翻译服务，所有译文都保存在仓库内的 TSV 文件中，由项目离线维护与校对。
用法：
  python3 tools/i18n_tool.py check
  python3 tools/i18n_tool.py sync          # 把 Android 词典同步到桌面端 resources/i18n
  python3 tools/i18n_tool.py lookup 启动服务
  python3 tools/i18n_tool.py set en 启动服务 "Start Service"
"""
import argparse, shutil, sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
ANDROID = ROOT / "LanPageNative" / "assets" / "i18n"
DESKTOP = ROOT / "LanPageWinJvm" / "resources" / "i18n"
LANGUAGES = [
    ("zh-CN", "简体中文"), ("zh-TW", "繁體中文"), ("en", "English"), ("ja", "日本語"), ("ko", "한국어"),
    ("es", "Español"), ("fr", "Français"), ("de", "Deutsch"), ("it", "Italiano"), ("pt-BR", "Português (Brasil)"),
    ("ru", "Русский"), ("ar", "العربية"), ("hi", "हिन्दी"), ("id", "Bahasa Indonesia"), ("vi", "Tiếng Việt"),
    ("th", "ไทย"), ("tr", "Türkçe"), ("nl", "Nederlands"), ("pl", "Polski"), ("uk", "Українська"),
    ("fa", "فارسی"), ("ms", "Bahasa Melayu"),
]
CODES = [code for code, _ in LANGUAGES]


def parse(path: Path):
    header, entries, duplicates = None, [], []
    seen = set()
    for line in path.read_text(encoding="utf-8").splitlines():
        if not line.strip():
            continue
        if line.startswith("#"):
            header = line
            continue
        if "\t" not in line:
            raise ValueError(f"{path}: 缺少 TAB 分隔符: {line!r}")
        key, value = line.split("\t", 1)
        if key in seen:
            duplicates.append(key)
        seen.add(key)
        entries.append((key, value))
    return header, entries, duplicates


def check():
    errors = []
    base_keys = None
    for folder in (ANDROID, DESKTOP):
        if not folder.is_dir():
            errors.append(f"缺少词典目录: {folder}")
            continue
        for code in CODES:
            p = folder / f"{code}.tsv"
            if not p.is_file():
                errors.append(f"缺少文件: {p}")
                continue
            try:
                _, entries, dups = parse(p)
            except Exception as e:
                errors.append(str(e))
                continue
            keys = [k for k, _ in entries]
            if dups:
                errors.append(f"{p}: 重复键 {dups}")
            if code == "zh-CN":
                if base_keys is None:
                    base_keys = keys
                elif keys != base_keys:
                    errors.append(f"{p}: 键顺序与 Android zh-CN 不一致")
            if code != "zh-CN" and base_keys is not None and keys != base_keys:
                missing = [k for k in base_keys if k not in keys]
                extra = [k for k in keys if k not in base_keys]
                if missing or extra:
                    errors.append(f"{p}: 缺失 {missing[:3]} 多余 {extra[:3]}")
    for code in CODES:
        a, d = ANDROID / f"{code}.tsv", DESKTOP / f"{code}.tsv"
        if a.is_file() and d.is_file() and a.read_bytes() != d.read_bytes():
            errors.append(f"两端词典不一致: {code}（运行 sync 修复）")
    if errors:
        print("i18n 检查失败：")
        for e in errors:
            print(" -", e)
        return 1
    print(f"i18n 检查通过：{len(CODES)} 种语言 × {len(base_keys or [])} 条词条，Android / 桌面端完全同步。")
    return 0


def sync():
    ANDROID.mkdir(parents=True, exist_ok=True)
    DESKTOP.mkdir(parents=True, exist_ok=True)
    for code in CODES:
        src = ANDROID / f"{code}.tsv"
        if src.is_file():
            shutil.copyfile(src, DESKTOP / f"{code}.tsv")
    print("已同步 Android 词典到桌面端 resources/i18n。")
    return 0


def lookup(text):
    print(f"{text} ==")
    for code in CODES:
        _, entries, _ = parse(ANDROID / f"{code}.tsv")
        for k, v in entries:
            if k == text:
                print(f"  {code:5s} {v}")
                break
    return 0


def set_value(code, key, value):
    for folder in (ANDROID, DESKTOP):
        p = folder / f"{code}.tsv"
        lines = p.read_text(encoding="utf-8").splitlines()
        changed = False
        for i, line in enumerate(lines):
            if "\t" in line and not line.startswith("#") and line.split("\t", 1)[0] == key:
                lines[i] = f"{key}\t{value}"
                changed = True
                break
        if not changed:
            lines.append(f"{key}\t{value}")
        p.write_text("\n".join(lines) + "\n", encoding="utf-8")
    print(f"已更新 {code}: {key} -> {value}")
    return 0


def main():
    ap = argparse.ArgumentParser(description="LanPage 本地多语言词典维护工具（离线，不调用在线翻译）")
    sub = ap.add_subparsers(dest="cmd", required=True)
    sub.add_parser("check", help="校验 22 种语言词典完整性及两端同步")
    sub.add_parser("sync", help="把 Android 词典同步到桌面端")
    p = sub.add_parser("lookup", help="查看一条中文原文在 22 种语言中的译文")
    p.add_argument("text")
    p = sub.add_parser("set", help="手动更新某语言的译文")
    p.add_argument("code"); p.add_argument("key"); p.add_argument("value")
    args = ap.parse_args()
    if args.cmd == "check": return check()
    if args.cmd == "sync": return sync()
    if args.cmd == "lookup": return lookup(args.text)
    if args.cmd == "set": return set_value(args.code, args.key, args.value)
    return 2

if __name__ == "__main__":
    sys.exit(main())
