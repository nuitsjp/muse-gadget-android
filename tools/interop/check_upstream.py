#!/usr/bin/env python3
"""Fetch, classify, diff, and update the tracked upstream meta/muse-gadget-sdk baseline."""

from __future__ import annotations

import argparse
from collections import Counter
import fnmatch
import json
import os
import subprocess
import sys
from pathlib import Path
from typing import Any

REPO_ROOT = Path(__file__).resolve().parents[2]
CONFIG_PATH = REPO_ROOT / "upstream" / "muse-gadget-sdk.json"
CACHE_SDK_DIR = REPO_ROOT / ".cache" / "muse-gadget-sdk"


def load_config() -> dict[str, Any]:
    return json.loads(CONFIG_PATH.read_text(encoding="utf-8"))


def run_git(sdk_dir: Path, *args: str) -> str:
    res = subprocess.run(
        ["git", "-C", str(sdk_dir), *args],
        check=True,
        capture_output=True,
        text=True,
        encoding="utf-8",
    )
    return res.stdout


def has_commit(sdk_dir: Path, rev: str) -> bool:
    res = subprocess.run(
        ["git", "-C", str(sdk_dir), "cat-file", "-e", f"{rev}^{{commit}}"],
        capture_output=True,
        text=True,
    )
    return res.returncode == 0


def ensure_sdk_repo(cfg: dict[str, Any], fetch: bool = True) -> Path:
    env_dir = os.environ.get("MUSE_SDK_DIR")
    if env_dir:
        p = Path(env_dir)
        if not (p / ".git").exists():
            raise RuntimeError(f"MUSE_SDK_DIR is not a git repository: {p}")
        if fetch:
            is_shallow = run_git(p, "rev-parse", "--is-shallow-repository").strip() == "true"
            if is_shallow:
                subprocess.run(["git", "-C", str(p), "fetch", "--unshallow", "origin"], check=True)
            else:
                subprocess.run(["git", "-C", str(p), "fetch", "origin", cfg["branch"]], check=True)
        return p

    if not (CACHE_SDK_DIR / ".git").exists():
        if not fetch:
            raise RuntimeError(
                f"Cached SDK repository not found at {CACHE_SDK_DIR}. Run without --no-fetch first."
            )
        CACHE_SDK_DIR.parent.mkdir(parents=True, exist_ok=True)
        subprocess.run(
            ["git", "clone", "--filter=blob:none", cfg["repo"], str(CACHE_SDK_DIR)],
            check=True,
        )
    elif fetch:
        is_shallow = run_git(CACHE_SDK_DIR, "rev-parse", "--is-shallow-repository").strip() == "true"
        if is_shallow:
            subprocess.run(["git", "-C", str(CACHE_SDK_DIR), "fetch", "--unshallow", "origin"], check=True)
        else:
            subprocess.run(["git", "-C", str(CACHE_SDK_DIR), "fetch", "origin", cfg["branch"]], check=True)
    return CACHE_SDK_DIR


def match_pattern(path: str, pattern: str) -> bool:
    # Support **/* cleanly across Python versions while keeping single * within one path segment.
    if "/**/" in pattern:
        prefix, rest = pattern.split("/**/", 1)
        if not path.startswith(prefix + "/"):
            return False
        sub = path[len(prefix) + 1 :]
        return match_pattern(sub, rest) or any(
            match_pattern(sub[i + 1 :], rest)
            for i, ch in enumerate(sub)
            if ch == "/"
        )
    if "**" not in pattern:
        path_parts = path.split("/")
        pat_parts = pattern.split("/")
        return (
            "" not in path_parts
            and len(path_parts) == len(pat_parts)
            and all(fnmatch.fnmatchcase(seg, pat) for seg, pat in zip(path_parts, pat_parts))
        )
    return fnmatch.fnmatchcase(path, pattern)


def classify_path(path: str, rules: list[dict[str, Any]]) -> dict[str, Any]:
    norm = path.replace("\\", "/")
    for rule in rules:
        for pat in rule["patterns"]:
            if match_pattern(norm, pat):
                return {
                    "category": rule["category"],
                    "kotlinTargets": rule.get("kotlinTargets", []),
                    "note": rule.get("note", ""),
                }
    return {
        "category": "unknown",
        "kotlinTargets": [],
        "note": "未分類パス（新規モジュールまたは仕様追加の可能性があるため必ず差分を確認する）",
    }


def resolve_commit_meta(sdk_dir: Path, rev: str) -> dict[str, str]:
    sha = run_git(sdk_dir, "rev-parse", f"{rev}^{{commit}}").strip()
    date = run_git(sdk_dir, "show", "-s", "--format=%cI", sha).strip()
    subj = run_git(sdk_dir, "show", "-s", "--format=%s", sha).strip()
    return {"sha": sha, "date": date, "subject": subj}


def collect_report(sdk_dir: Path, cfg: dict[str, Any], target_ref: str) -> dict[str, Any]:
    base_sha = cfg["baselineCommit"]
    if not has_commit(sdk_dir, base_sha):
        raise RuntimeError(
            f"Baseline commit {base_sha} is not present in {sdk_dir}. Run without --no-fetch."
        )
    target = resolve_commit_meta(sdk_dir, target_ref)
    target_sha = target["sha"]

    if base_sha == target_sha:
        return {
            "upToDate": True,
            "actionRequired": False,
            "baselineCommit": base_sha,
            "targetCommit": target_sha,
            "targetCommitDate": target["date"],
            "targetSubject": target["subject"],
            "commitCount": 0,
            "commits": [],
            "counts": {"in_scope": 0, "review_test": 0, "unknown": 0, "excluded": 0},
            "files": [],
        }

    log_raw = run_git(
        sdk_dir, "log", "--reverse", "--format=%H\t%cI\t%s", f"{base_sha}..{target_sha}"
    )
    commits = []
    for line in log_raw.splitlines():
        if not line.strip():
            continue
        sha, cdate, subj = line.split("\t", 2)
        commits.append({"sha": sha, "date": cdate, "subject": subj})

    diff_raw = run_git(sdk_dir, "diff", "-z", "--no-renames", "--name-status", base_sha, target_sha)
    files = []
    counts = {"in_scope": 0, "review_test": 0, "unknown": 0, "excluded": 0}
    tokens = diff_raw.split("\0")
    if tokens and tokens[-1] == "":
        tokens.pop()
    for i in range(0, len(tokens) - 1, 2):
        status = tokens[i]
        rel_path = tokens[i + 1]
        info = classify_path(rel_path, cfg["scopeRules"])
        cat = info["category"]
        counts[cat] = counts.get(cat, 0) + 1
        files.append(
            {
                "status": status,
                "path": rel_path,
                "category": cat,
                "kotlinTargets": info["kotlinTargets"],
                "note": info["note"],
            }
        )

    action_required = (counts["in_scope"] + counts["review_test"] + counts["unknown"]) > 0
    return {
        "upToDate": False,
        "actionRequired": action_required,
        "baselineCommit": base_sha,
        "targetCommit": target_sha,
        "targetCommitDate": target["date"],
        "targetSubject": target["subject"],
        "commitCount": len(commits),
        "commits": commits,
        "counts": counts,
        "files": files,
    }


def print_human_report(rep: dict[str, Any]) -> None:
    print(f"Baseline : {rep['baselineCommit']}")
    print(f"Target   : {rep['targetCommit']} ({rep['targetCommitDate']}) {rep['targetSubject']}")
    if rep["upToDate"]:
        print("Status   : UP_TO_DATE (上流の新規コミットはありません)")
        return

    c = rep["counts"]
    status = "ACTION_REQUIRED" if rep["actionRequired"] else "EXCLUDED_ONLY"
    print(
        f"Status   : {status} ({rep['commitCount']} commits; "
        f"in_scope={c['in_scope']}, review_test={c['review_test']}, "
        f"unknown={c['unknown']}, excluded={c['excluded']})"
    )
    print("\n--- Commits ---")
    for cm in rep["commits"]:
        print(f"  {cm['sha'][:10]} {cm['date']} {cm['subject']}")

    relevant = [f for f in rep["files"] if f["category"] != "excluded"]
    if relevant:
        print("\n--- Relevant Changed Files (in_scope / review_test / unknown) ---")
        for f in relevant:
            targets = ", ".join(f["kotlinTargets"]) if f["kotlinTargets"] else "-"
            print(f"  [{f['category']}] {f['status']}\t{f['path']} -> {targets}")
    else:
        print("\n移植対象・関連テスト・未分類ファイルへの変更はありません（すべて除外対象のみ）。")


def set_baseline(sdk_dir: Path, cfg: dict[str, Any], rev: str) -> None:
    meta = resolve_commit_meta(sdk_dir, rev)
    cfg["baselineCommit"] = meta["sha"]
    cfg["baselineCommitDate"] = meta["date"]
    cfg["baselineSubject"] = meta["subject"]
    CONFIG_PATH.write_text(json.dumps(cfg, ensure_ascii=False, indent=2) + "\n", encoding="utf-8", newline="\n")
    print(f"Updated {CONFIG_PATH.relative_to(REPO_ROOT)} baselineCommit -> {meta['sha']}")


def audit_tree(sdk_dir: Path, cfg: dict[str, Any], rev: str) -> int:
    tree_raw = run_git(sdk_dir, "ls-tree", "-r", "-z", "--name-only", rev)
    tree_files = [p for p in tree_raw.split("\0") if p]
    categories = {p: classify_path(p, cfg["scopeRules"])["category"] for p in tree_files}
    counts = Counter(categories.values())
    print(" ".join(f"{name}={counts[name]}" for name in ("in_scope", "review_test", "excluded", "unknown")))
    unknowns = [p for p, category in categories.items() if category == "unknown"]
    if unknowns:
        print(f"UNKNOWN paths in {rev} ({len(unknowns)}):")
        for u in unknowns:
            print(f"  {u}")
        return 1
    print(f"Audit OK: all {len(tree_files)} tracked files in {rev[:10]} matched explicit scopeRules.")
    return 0


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--target", default=None, help="Target git ref to compare against (default: origin/<branch>)")
    ap.add_argument("--no-fetch", action="store_true", help="Skip git fetch before comparing")
    ap.add_argument("--json", action="store_true", help="Output report as JSON")
    ap.add_argument("--diff", action="store_true", help="Print git diff for non-excluded files")
    ap.add_argument("--set-baseline", metavar="COMMIT", help="Update upstream/muse-gadget-sdk.json baselineCommit")
    ap.add_argument("--audit-tree", action="store_true", help="Verify all files at baseline match scopeRules")
    args = ap.parse_args()

    cfg = load_config()
    sdk_dir = ensure_sdk_repo(cfg, fetch=not args.no_fetch)

    if args.audit_tree:
        return audit_tree(sdk_dir, cfg, args.target or cfg["baselineCommit"])

    if args.set_baseline:
        set_baseline(sdk_dir, cfg, args.set_baseline)
        return 0

    target_ref = args.target or f"origin/{cfg['branch']}"

    rep = collect_report(sdk_dir, cfg, target_ref)
    if args.json:
        print(json.dumps(rep, ensure_ascii=False, indent=2))
        return 0

    print_human_report(rep)
    if args.diff and not rep["upToDate"]:
        paths = [f["path"] for f in rep["files"] if f["category"] != "excluded"]
        if paths:
            print("\n=== git diff (non-excluded files) ===")
            diff_out = run_git(
                sdk_dir, "-c", "core.quotePath=false", "diff", "--no-renames",
                rep["baselineCommit"], rep["targetCommit"], "--", *paths,
            )
            print(diff_out)
    return 0


if __name__ == "__main__":
    sys.exit(main())
