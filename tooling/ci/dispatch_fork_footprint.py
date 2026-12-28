#!/usr/bin/env python3
# Copyright 2026 Collie contributors
# SPDX-License-Identifier: AGPL-3.0-only
"""Refresh Fork footprint sticky comments on demand via workflow_dispatch."""
from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import re
import stat
import subprocess
import sys
import time
from urllib.error import HTTPError
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener

import fork_footprint as fp
import fork_grader_config as fg_config


REPO = Path(__file__).resolve().parents[2]
FORK_FOOTPRINT_SCRIPT = Path(__file__).resolve().with_name("fork_footprint.py")
REPO_RE = re.compile(r"\A[A-Za-z0-9-]+/[A-Za-z0-9_.-]+\Z")
PR_NUMBER_RE = re.compile(r"\A[1-9][0-9]*\Z")
SHA_RE = re.compile(r"\A[0-9a-f]{40,64}\Z")
GRADE_RE = re.compile(r"^## Rebase burden: (~?(?:A\+|[SABCDF])|\?)", re.M)
NEXT_LINK_RE = re.compile(r'<([^>]+)>;\s*rel="next"')
SAFE_GIT = ("git", "-c", "core.hooksPath=/dev/null", "-c", "core.fsmonitor=false")

MAX_OPEN_PRS = 1000
MAX_REPORTS_PER_RUN = 100
MAX_PR_PAGES = 10
MAX_COMMENT_PAGES = 20
MAX_DETAIL_CHARS = 160
API_TIMEOUT_SECONDS = 20
GIT_TIMEOUT_SECONDS = 120
REPORT_TIMEOUT_SECONDS = 300
DEFAULT_BATCH_DEADLINE_SECONDS = 20 * 60
MIN_RATE_LIMIT_REMAINING = 50
ESTIMATED_POST_REQUESTS_PER_PR = 6


class _NoRedirectHandler(HTTPRedirectHandler):
    """Reject all HTTP redirects on mutating GitHub API writes."""

    def redirect_request(self, req, fp_obj, code, msg, headers, newurl):
        return None


def write_urlopen(req: Request, timeout: float = API_TIMEOUT_SECONDS):
    """Open a mutating GitHub API request without following any redirects."""
    return build_opener(_NoRedirectHandler()).open(req, timeout=timeout)


def _record_rate_limit(headers, state: dict[str, int | None] | None) -> None:
    if state is None or headers is None:
        return
    raw = headers.get("X-RateLimit-Remaining")
    if raw is None:
        raw = headers.get("x-ratelimit-remaining")
    if isinstance(raw, str) and raw.isascii() and raw.isdigit():
        state["remaining"] = int(raw)


def validate_repository(repository: str) -> str:
    if not isinstance(repository, str) or not REPO_RE.fullmatch(repository):
        raise ValueError("GITHUB_REPOSITORY must be an owner/repository name")
    return repository


def validate_token(token: str) -> str:
    if not isinstance(token, str) or not token.strip():
        raise ValueError("GITHUB_TOKEN must be non-empty")
    return token


def parse_pr_number(raw: str) -> int | None:
    if not isinstance(raw, str):
        raise ValueError("pr_number must be a string")
    if raw == "":
        return None
    if not PR_NUMBER_RE.fullmatch(raw):
        raise ValueError("pr_number must be empty or a positive decimal number")
    return int(raw)


def require_pr_number(raw: str) -> int:
    number = parse_pr_number(raw)
    if number is None:
        raise ValueError("PR_NUMBER must be a positive decimal number")
    return number


def validate_sha(raw: str, name: str) -> str:
    if not isinstance(raw, str) or not SHA_RE.fullmatch(raw):
        raise ValueError(f"{name} must be 40-64 lowercase hex characters")
    return raw


def parse_bool_flag(raw: str) -> bool:
    if not isinstance(raw, str):
        raise ValueError("only_missing_or_stale must be a string")
    low = raw.lower()
    if low in ("", "false"):
        return False
    if low == "true":
        return True
    raise ValueError("only_missing_or_stale must be '', 'true', or 'false'")


def parse_positive_int(raw: int | str, name: str) -> int:
    if isinstance(raw, bool):
        raise ValueError(f"{name} must be a positive integer")
    try:
        value = int(raw)
    except (TypeError, ValueError) as exc:
        raise ValueError(f"{name} must be a positive integer") from exc
    if value <= 0 or (isinstance(raw, float) and raw != value):
        raise ValueError(f"{name} must be a positive integer")
    return value


def sanitize_note(text: str, limit: int = MAX_DETAIL_CHARS) -> str:
    cleaned = "".join(
        " " if ord(ch) < 0x20 or ord(ch) == 0x7F or ch in ("\u2028", "\u2029") else ch
        for ch in str(text)
    )
    cleaned = " ".join(cleaned.split())
    cleaned = cleaned.replace("::", ": ").replace("##[", "# #[")
    if len(cleaned) > limit:
        cleaned = cleaned[: limit - 1] + "…"
    return cleaned


def _api_headers(token: str, cfg: fg_config.ForkGraderConfig) -> dict[str, str]:
    return {
        "Authorization": f"Bearer {token}",
        "Accept": "application/vnd.github+json",
        "X-GitHub-Api-Version": "2022-11-28",
        "User-Agent": cfg.user_agent,
    }


def _validate_api_url(url: str) -> None:
    parsed = urlsplit(url)
    if parsed.scheme != "https" or parsed.netloc != "api.github.com":
        raise ValueError("GitHub pagination URL left api.github.com")


def _next_link(headers) -> str:
    link = headers.get("Link", "") if headers is not None else ""
    if not isinstance(link, str):
        return ""
    match = NEXT_LINK_RE.search(link)
    return match.group(1) if match else ""


def _validate_pr_object(
    pr: object,
    repository: str,
    expected_number: int | None = None,
    *,
    require_open: bool = True,
) -> dict:
    if not isinstance(pr, dict):
        raise ValueError("GitHub pull request payload must be an object")
    number = pr.get("number")
    if type(number) is not int or number < 1:
        raise ValueError("Pull request number must be a positive integer")
    if expected_number is not None and number != expected_number:
        raise ValueError(f"Pull request number mismatch: expected {expected_number}, got {number}")
    state = pr.get("state")
    if require_open and state != "open":
        raise ValueError(f"PR #{number} is not open")
    base = pr.get("base")
    head = pr.get("head")
    if not isinstance(base, dict) or not isinstance(head, dict):
        raise ValueError(f"PR #{number} is missing base or head metadata")
    base_repo = base.get("repo")
    if not isinstance(base_repo, dict) or base_repo.get("full_name") != repository:
        raise ValueError(f"PR #{number} base repository does not match {repository}")
    base_sha = base.get("sha")
    head_sha = head.get("sha")
    if not isinstance(base_sha, str) or not SHA_RE.fullmatch(base_sha):
        raise ValueError(f"PR #{number} has an invalid base SHA")
    if not isinstance(head_sha, str) or not SHA_RE.fullmatch(head_sha):
        raise ValueError(f"PR #{number} has an invalid head SHA")
    result = {"number": number, "base_sha": base_sha, "head_sha": head_sha}
    if not require_open:
        result["state"] = state
    return result


def fetch_single_pr(
    repository: str,
    pr_number: int,
    token: str,
    cfg: fg_config.ForkGraderConfig,
    *,
    require_open: bool = True,
    timeout: float = API_TIMEOUT_SECONDS,
    deadline: float | None = None,
    rate_limit: dict[str, int | None] | None = None,
) -> dict:
    url = f"https://api.github.com/repos/{repository}/pulls/{pr_number}"
    _validate_api_url(url)
    req = Request(url, headers=_api_headers(token, cfg))
    req_timeout = _bounded_timeout(timeout, deadline)
    with fp.urlopen(req, timeout=req_timeout) as response:
        _record_rate_limit(getattr(response, "headers", None), rate_limit)
        payload = json.load(response)
    return _validate_pr_object(
        payload,
        repository,
        expected_number=pr_number,
        require_open=require_open,
    )


def fetch_open_prs(
    repository: str,
    token: str,
    cfg: fg_config.ForkGraderConfig,
    *,
    max_prs: int = MAX_OPEN_PRS,
    max_pages: int = MAX_PR_PAGES,
    timeout: float = API_TIMEOUT_SECONDS,
    deadline: float | None = None,
    rate_limit: dict[str, int | None] | None = None,
    truncation: dict[str, str] | None = None,
) -> list[dict]:
    # Sort by immutable creation order (oldest first); opening or closing PRs
    # concurrently during page-based enumeration can still shift page boundaries.
    url = f"https://api.github.com/repos/{repository}/pulls?state=open&per_page=100&sort=created&direction=asc"
    headers = _api_headers(token, cfg)
    prs: list[dict] = []
    seen_numbers: set[int] = set()
    for page_num in range(1, max_pages + 1):
        _validate_api_url(url)
        req = Request(url, headers=headers)
        req_timeout = _bounded_timeout(timeout, deadline)
        with fp.urlopen(req, timeout=req_timeout) as response:
            _record_rate_limit(getattr(response, "headers", None), rate_limit)
            payload = json.load(response)
            next_url = _next_link(response.headers)
        if not isinstance(payload, list):
            raise ValueError("GitHub open pull requests response must be a list")
        capped_mid_page = False
        for item in payload:
            pr = _validate_pr_object(item, repository)
            if pr["number"] in seen_numbers:
                continue
            if len(prs) >= max_prs:
                capped_mid_page = True
                break
            seen_numbers.add(pr["number"])
            prs.append(pr)
        if capped_mid_page:
            reason = f"Open PR listing capped at {max_prs}; re-run with only_missing_or_stale=true to continue"
            if truncation is not None:
                truncation["reason"] = reason
                break
            raise ValueError(reason)
        if not next_url:
            break
        _validate_api_url(next_url)
        if len(prs) >= max_prs:
            reason = f"Open PR listing capped at {max_prs} with more pages remaining; re-run with only_missing_or_stale=true to continue"
            if truncation is not None:
                truncation["reason"] = reason
                break
            raise ValueError(reason)
        if page_num >= max_pages:
            reason = f"Open PR pagination capped at {max_pages} pages; re-run with only_missing_or_stale=true to continue"
            if truncation is not None:
                truncation["reason"] = reason
                break
            raise ValueError(reason)
        url = next_url
    return prs


def find_bot_comment(
    repository: str,
    pr_number: int,
    token: str,
    cfg: fg_config.ForkGraderConfig,
    *,
    max_pages: int = MAX_COMMENT_PAGES,
    timeout: float = API_TIMEOUT_SECONDS,
    deadline: float | None = None,
    rate_limit: dict[str, int | None] | None = None,
) -> dict | None:
    url = f"https://api.github.com/repos/{repository}/issues/{pr_number}/comments?per_page=100"
    headers = _api_headers(token, cfg)
    for page_num in range(1, max_pages + 1):
        _validate_api_url(url)
        req = Request(url, headers=headers)
        req_timeout = _bounded_timeout(timeout, deadline)
        with fp.urlopen(req, timeout=req_timeout) as response:
            _record_rate_limit(getattr(response, "headers", None), rate_limit)
            comments = json.load(response)
            next_url = _next_link(response.headers)
        if not isinstance(comments, list):
            raise ValueError(f"GitHub comments response for PR #{pr_number} must be a list")
        for comment in comments:
            if not isinstance(comment, dict):
                continue
            body = comment.get("body") if isinstance(comment.get("body"), str) else ""
            user = comment.get("user") if isinstance(comment.get("user"), dict) else {}
            if (
                cfg.comment_marker in body
                and user.get("type") == "Bot"
                and user.get("login") == "github-actions[bot]"
            ):
                return comment
        if not next_url:
            return None
        _validate_api_url(next_url)
        if page_num >= max_pages:
            raise ValueError(f"Comment pagination for PR #{pr_number} exceeded cap ({max_pages} pages)")
        url = next_url
    return None


def has_fresh_comment(
    repository: str,
    pr_number: int,
    base_sha: str,
    head_sha: str,
    token: str,
    cfg: fg_config.ForkGraderConfig,
    *,
    max_pages: int = MAX_COMMENT_PAGES,
    timeout: float = API_TIMEOUT_SECONDS,
    deadline: float | None = None,
    rate_limit: dict[str, int | None] | None = None,
) -> bool:
    existing = find_bot_comment(
        repository,
        pr_number,
        token,
        cfg,
        max_pages=max_pages,
        timeout=timeout,
        deadline=deadline,
        rate_limit=rate_limit,
    )
    if existing is None:
        return False
    body = existing.get("body") if isinstance(existing.get("body"), str) else ""
    return f"Base: `{base_sha}`" in body and f"Head: `{head_sha}`" in body


def live_pr_matches_open(
    repository: str,
    pr_number: int,
    base_sha: str,
    head_sha: str,
    token: str,
    cfg: fg_config.ForkGraderConfig,
    *,
    timeout: float = API_TIMEOUT_SECONDS,
    deadline: float | None = None,
) -> tuple[bool, str]:
    url = f"https://api.github.com/repos/{repository}/pulls/{pr_number}"
    _validate_api_url(url)
    req = Request(url, headers=_api_headers(token, cfg))
    req_timeout = _bounded_timeout(timeout, deadline)
    with fp.urlopen(req, timeout=req_timeout) as response:
        pr = json.load(response)
    if not isinstance(pr, dict):
        raise ValueError("GitHub pull request payload must be an object")
    if pr.get("state") != "open":
        return False, "PR closed"
    base = pr.get("base") if isinstance(pr.get("base"), dict) else {}
    base_repo = base.get("repo") if isinstance(base.get("repo"), dict) else {}
    head = pr.get("head") if isinstance(pr.get("head"), dict) else {}
    if (
        type(pr.get("number")) is not int
        or pr["number"] != pr_number
        or base_repo.get("full_name") != repository
        or base.get("sha") != base_sha
        or head.get("sha") != head_sha
    ):
        return False, "PR revision changed"
    return True, ""


def _unprivileged_env(*, strip_report_vars: bool = False) -> dict[str, str]:
    env = os.environ.copy()
    env.pop("GITHUB_TOKEN", None)
    env.pop("GH_TOKEN", None)
    if strip_report_vars:
        env.pop("GITHUB_STEP_SUMMARY", None)
        env.pop("PR_NUMBER", None)
        env.pop("GITHUB_PR_NUMBER", None)
    return env


def _run_git(
    *args: str,
    check: bool = True,
    timeout: float = GIT_TIMEOUT_SECONDS,
) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        [*SAFE_GIT, *args],
        cwd=REPO,
        env=_unprivileged_env(),
        shell=False,
        text=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        timeout=timeout,
        check=check,
    )


def _has_commit(sha: str, *, timeout: float = GIT_TIMEOUT_SECONDS) -> bool:
    if not SHA_RE.fullmatch(sha):
        raise ValueError("commit SHA must be 40-64 lowercase hex characters")
    return _run_git("cat-file", "-e", f"{sha}^{{commit}}", check=False, timeout=timeout).returncode == 0


def _bounded_timeout(cap: float, deadline: float | None) -> float:
    if deadline is None:
        return cap
    remaining = deadline - time.monotonic()
    if remaining <= 0:
        raise TimeoutError("batch time budget exceeded")
    return min(cap, max(1.0, remaining))


def fetch_pr_commits(
    pr_number: int,
    base_sha: str,
    head_sha: str,
    *,
    deadline: float | None = None,
) -> tuple[bool, str]:
    if type(pr_number) is not int or pr_number < 1:
        raise ValueError("pr_number must be a positive integer")
    if not SHA_RE.fullmatch(base_sha) or not SHA_RE.fullmatch(head_sha):
        raise ValueError("base_sha and head_sha must be 40-64 lowercase hex characters")
    if not _has_commit(base_sha, timeout=_bounded_timeout(GIT_TIMEOUT_SECONDS, deadline)):
        _run_git(
            "fetch",
            "--no-tags",
            "--no-recurse-submodules",
            "origin",
            base_sha,
            timeout=_bounded_timeout(GIT_TIMEOUT_SECONDS, deadline),
        )
        if not _has_commit(base_sha, timeout=_bounded_timeout(GIT_TIMEOUT_SECONDS, deadline)):
            raise RuntimeError(f"base commit {base_sha[:12]} missing after fetch")
    _run_git(
        "fetch",
        "--no-tags",
        "--no-recurse-submodules",
        "origin",
        f"refs/pull/{pr_number}/head",
        timeout=_bounded_timeout(GIT_TIMEOUT_SECONDS, deadline),
    )
    fetched_head = _run_git(
        "rev-parse",
        "--verify",
        "FETCH_HEAD",
        timeout=_bounded_timeout(GIT_TIMEOUT_SECONDS, deadline),
    ).stdout.strip().lower()
    if fetched_head != head_sha:
        return False, "skipped (PR moved during fetch)"
    if not _has_commit(head_sha, timeout=_bounded_timeout(GIT_TIMEOUT_SECONDS, deadline)):
        raise RuntimeError(f"head commit {head_sha[:12]} missing after fetch")
    return True, ""


def _validate_report_bytes(raw: bytes, base_sha: str, head_sha: str, cfg: fg_config.ForkGraderConfig) -> str:
    if len(raw) > fp.MAX_COMMENT_BYTES:
        raise ValueError("report exceeds comment size limit")
    try:
        report = raw.decode("utf-8")
    except UnicodeDecodeError as exc:
        raise ValueError("report is not valid UTF-8") from exc
    if not report.startswith(f"{cfg.comment_marker}\n"):
        raise ValueError("report is missing its marker")
    if f"Base: `{base_sha}`" not in report or f"Head: `{head_sha}`" not in report:
        raise ValueError("report base or head SHA does not match")
    return report


def _ensure_safe_report_dir(report_dir: Path, *, create: bool) -> Path:
    if report_dir.is_symlink():
        raise ValueError("report directory must not be a symlink")
    if create:
        report_dir.mkdir(parents=True, exist_ok=True)
    if not report_dir.is_dir():
        raise ValueError("report directory does not exist or is not a directory")
    return report_dir.resolve(strict=True)


def write_report_file(report_dir: Path, pr_number: int, raw: bytes) -> Path:
    if type(pr_number) is not int or pr_number < 1:
        raise ValueError("pr_number must be a positive integer")
    root = _ensure_safe_report_dir(report_dir, create=True)
    report_path = report_dir / f"pr-{pr_number}.md"
    if report_path.is_symlink():
        raise ValueError("report file must not be a symlink")
    if not (root / f"pr-{pr_number}.md").is_relative_to(root):
        raise ValueError("report path escaped report directory")
    flags = os.O_WRONLY | os.O_CREAT | os.O_TRUNC | getattr(os, "O_NOFOLLOW", 0)
    fd = os.open(report_path, flags, 0o600)
    with os.fdopen(fd, "wb") as handle:
        handle.write(raw)
    return report_path


def read_report_file(
    report_dir: Path,
    pr_number: int,
    base_sha: str,
    head_sha: str,
    cfg: fg_config.ForkGraderConfig,
) -> str:
    if type(pr_number) is not int or pr_number < 1:
        raise ValueError("pr_number must be a positive integer")
    root = _ensure_safe_report_dir(report_dir, create=False)
    report_path = report_dir / f"pr-{pr_number}.md"
    if report_path.is_symlink():
        raise ValueError("report file must not be a symlink")
    flags = os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0)
    fd = os.open(report_path, flags)
    try:
        st = os.fstat(fd)
        if not stat.S_ISREG(st.st_mode):
            raise ValueError("report path must be a regular file")
        resolved = report_path.resolve(strict=True)
        if not resolved.is_relative_to(root):
            raise ValueError("report path escaped report directory")
        with os.fdopen(fd, "rb") as handle:
            fd = -1
            raw = handle.read(fp.MAX_COMMENT_BYTES + 1)
    finally:
        if fd >= 0:
            os.close(fd)
    return _validate_report_bytes(raw, base_sha, head_sha, cfg)


def run_pr_report(
    base_sha: str,
    head_sha: str,
    cfg: fg_config.ForkGraderConfig,
    *,
    timeout: float = REPORT_TIMEOUT_SECONDS,
) -> dict:
    proc = subprocess.run(
        [
            sys.executable,
            str(FORK_FOOTPRINT_SCRIPT),
            "pr-report",
            "--base",
            base_sha,
            "--head",
            head_sha,
        ],
        cwd=REPO,
        env=_unprivileged_env(strip_report_vars=True),
        shell=False,
        text=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        timeout=timeout,
        check=False,
    )
    if proc.returncode != 0:
        return {
            "status": "error",
            "grade": "?",
            "note": sanitize_note(proc.stderr or proc.stdout or f"exit {proc.returncode}"),
        }
    report = fp.bounded_comment(proc.stdout, config=cfg)
    raw = report.encode("utf-8")
    _validate_report_bytes(raw, base_sha, head_sha, cfg)
    match = GRADE_RE.search(proc.stdout)
    grade = match.group(1) if match else "?"
    return {"status": "ready", "grade": grade, "note": "", "report_bytes": raw}


def render_summary(results: list[dict], *, extra_note: str = "") -> str:
    total = len(results)
    ready = sum(1 for row in results if row["status"] == "ready")
    errors = sum(1 for row in results if row["status"] == "error")
    skipped = sum(1 for row in results if row["status"].startswith("skipped"))
    lines = [
        "## Fork footprint dispatch summary",
        "",
        f"- Total: {total} · Ready: {ready} · Skipped: {skipped} · Errors: {errors}",
    ]
    if extra_note:
        lines.append(f"- Notice: {fp.inline_code(sanitize_note(extra_note), limit=MAX_DETAIL_CHARS)}")
    lines.extend([
        "",
        "| PR | Base | Head | Grade | Status | Note |",
        "| ---: | --- | --- | :---: | --- | --- |",
    ])
    for row in results:
        raw_note = sanitize_note(row.get("note", ""))
        note = fp.inline_code(raw_note, limit=MAX_DETAIL_CHARS).replace("|", r"\|") if raw_note else ""
        lines.append(
            f"| #{row['number']} | `{row['base_sha'][:12]}` | `{row['head_sha'][:12]}` "
            f"| {row['grade']} | {row['status']} | {note} |"
        )
    return "\n".join(lines) + "\n"


def write_summary(summary_text: str) -> None:
    summary_path = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary_path:
        with open(summary_path, "a", encoding="utf-8") as handle:
            handle.write(summary_text)


def write_outputs(outputs: dict[str, str]) -> bool:
    output_path = os.environ.get("GITHUB_OUTPUT")
    if not output_path:
        return False
    for key, value in outputs.items():
        if "\n" in key or "\r" in key or "\n" in value or "\r" in value:
            raise ValueError(f"invalid newline in GITHUB_OUTPUT entry for {key!r}")
    with open(output_path, "a", encoding="utf-8") as handle:
        for key, value in outputs.items():
            handle.write(f"{key}={value}\n")
    return True


def process_pr(
    pr: dict,
    repository: str,
    token: str,
    cfg: fg_config.ForkGraderConfig,
    *,
    only_missing_or_stale: bool,
    report_dir: Path | None = None,
    refresh_live: bool = True,
    deadline: float | None = None,
    rate_limit: dict[str, int | None] | None = None,
) -> dict:
    number = pr["number"]
    base_sha = pr["base_sha"]
    head_sha = pr["head_sha"]
    result = {
        "number": number,
        "base_sha": base_sha,
        "head_sha": head_sha,
        "grade": "?",
        "status": "error",
        "note": "",
    }
    try:
        if refresh_live:
            live = fetch_single_pr(
                repository,
                number,
                token,
                cfg,
                require_open=False,
                deadline=deadline,
                rate_limit=rate_limit,
            )
            base_sha = live["base_sha"]
            head_sha = live["head_sha"]
            result["base_sha"] = base_sha
            result["head_sha"] = head_sha
            if live.get("state") != "open":
                result["status"] = "skipped (PR closed)"
                return result
        if only_missing_or_stale and has_fresh_comment(
            repository,
            number,
            base_sha,
            head_sha,
            token,
            cfg,
            deadline=deadline,
            rate_limit=rate_limit,
        ):
            live_after = fetch_single_pr(
                repository,
                number,
                token,
                cfg,
                require_open=False,
                deadline=deadline,
                rate_limit=rate_limit,
            )
            if live_after.get("state") != "open":
                result["base_sha"] = live_after["base_sha"]
                result["head_sha"] = live_after["head_sha"]
                result["status"] = "skipped (PR closed)"
                return result
            if live_after["base_sha"] != base_sha or live_after["head_sha"] != head_sha:
                base_sha = live_after["base_sha"]
                head_sha = live_after["head_sha"]
                result["base_sha"] = base_sha
                result["head_sha"] = head_sha
            else:
                result["status"] = "skipped (up to date)"
                return result
        ready, reason = fetch_pr_commits(number, base_sha, head_sha, deadline=deadline)
        if not ready:
            result["status"] = reason
            return result
        outcome = run_pr_report(
            base_sha,
            head_sha,
            cfg,
            timeout=_bounded_timeout(REPORT_TIMEOUT_SECONDS, deadline),
        )
        raw_report = outcome.pop("report_bytes", None)
        if outcome["status"] == "ready" and report_dir is not None:
            if not isinstance(raw_report, bytes):
                raise ValueError("missing generated report payload")
            write_report_file(report_dir, number, raw_report)
        result.update(outcome)
        return result
    except TimeoutError as exc:
        result["note"] = sanitize_note(str(exc))
        return result
    except subprocess.TimeoutExpired as exc:
        result["note"] = sanitize_note(f"timed out after {exc.timeout}s")
        return result
    except subprocess.CalledProcessError as exc:
        detail = exc.stderr or exc.stdout or str(exc)
        result["note"] = sanitize_note(detail)
        return result
    except (HTTPError, OSError, RuntimeError, ValueError) as exc:
        result["note"] = sanitize_note(str(exc))
        return result


def cmd_grade(args: argparse.Namespace) -> int:
    rate_limit: dict[str, int | None] = {"remaining": None}
    truncation: dict[str, str] = {}
    try:
        repository = validate_repository(os.environ.get("GITHUB_REPOSITORY", ""))
        token = validate_token(os.environ.get("GITHUB_TOKEN", ""))
        pr_number = parse_pr_number(args.pr_number)
        raw_only = (
            os.environ.get("INPUT_ONLY_MISSING_OR_STALE", "")
            if args.only_missing_or_stale is None
            else args.only_missing_or_stale
        )
        only_missing_or_stale = parse_bool_flag(raw_only)
        deadline_seconds = parse_positive_int(args.deadline_seconds, "deadline_seconds")
        deadline = time.monotonic() + deadline_seconds
        _ensure_safe_report_dir(args.report_dir, create=True)
        cfg = fp.get_config()
        single_pr_mode = pr_number is not None
        if single_pr_mode:
            prs = [
                fetch_single_pr(
                    repository,
                    pr_number,
                    token,
                    cfg,
                    deadline=deadline,
                    rate_limit=rate_limit,
                )
            ]
        else:
            prs = fetch_open_prs(
                repository,
                token,
                cfg,
                deadline=deadline,
                rate_limit=rate_limit,
                truncation=truncation,
            )
    except (HTTPError, OSError, TimeoutError, ValueError) as exc:
        print(f"dispatch_fork_footprint: {sanitize_note(str(exc))}", file=sys.stderr)
        return 2

    results: list[dict] = []
    matrix: list[dict[str, str]] = []
    for idx, pr in enumerate(prs):
        if deadline - time.monotonic() <= 0:
            for remaining_pr in prs[idx:]:
                row = {
                    "number": remaining_pr["number"],
                    "base_sha": remaining_pr["base_sha"],
                    "head_sha": remaining_pr["head_sha"],
                    "grade": "?",
                    "status": "error",
                    "note": "batch time budget exceeded",
                }
                results.append(row)
                print(
                    f"PR #{row['number']} {row['base_sha'][:12]}..{row['head_sha'][:12]}: "
                    f"{row['status']} [grade={row['grade']}] ({row['note']})"
                )
            break
        if len(matrix) >= MAX_REPORTS_PER_RUN:
            for remaining_pr in prs[idx:]:
                row = {
                    "number": remaining_pr["number"],
                    "base_sha": remaining_pr["base_sha"],
                    "head_sha": remaining_pr["head_sha"],
                    "grade": "?",
                    "status": "error",
                    "note": f"per-run report cap ({MAX_REPORTS_PER_RUN}) reached; re-run with only_missing_or_stale=true to continue",
                }
                results.append(row)
                print(
                    f"PR #{row['number']} {row['base_sha'][:12]}..{row['head_sha'][:12]}: "
                    f"{row['status']} [grade={row['grade']}] ({row['note']})"
                )
            break
        reserved_requests = MIN_RATE_LIMIT_REMAINING + (len(matrix) + 1) * ESTIMATED_POST_REQUESTS_PER_PR
        if rate_limit["remaining"] is not None and rate_limit["remaining"] < reserved_requests:
            for remaining_pr in prs[idx:]:
                row = {
                    "number": remaining_pr["number"],
                    "base_sha": remaining_pr["base_sha"],
                    "head_sha": remaining_pr["head_sha"],
                    "grade": "?",
                    "status": "error",
                    "note": "GitHub API rate-limit budget low; re-run with only_missing_or_stale=true after reset",
                }
                results.append(row)
                print(
                    f"PR #{row['number']} {row['base_sha'][:12]}..{row['head_sha'][:12]}: "
                    f"{row['status']} [grade={row['grade']}] ({row['note']})"
                )
            break
        row = process_pr(
            pr,
            repository,
            token,
            cfg,
            only_missing_or_stale=only_missing_or_stale,
            report_dir=args.report_dir,
            refresh_live=not single_pr_mode,
            deadline=deadline,
            rate_limit=rate_limit,
        )
        results.append(row)
        if row["status"] == "ready":
            matrix.append(
                {
                    "pr_number": str(row["number"]),
                    "base_sha": row["base_sha"],
                    "head_sha": row["head_sha"],
                }
            )
        note_suffix = f" ({row['note']})" if row["note"] else ""
        print(
            f"PR #{row['number']} {row['base_sha'][:12]}..{row['head_sha'][:12]}: "
            f"{row['status']} [grade={row['grade']}]{note_suffix}"
        )

    truncation_note = truncation.get("reason", "")
    if truncation_note:
        print(f"dispatch_fork_footprint: {sanitize_note(truncation_note)}", file=sys.stderr)
    had_errors = bool(truncation_note) or any(row["status"] == "error" for row in results)
    has_reports = bool(matrix)
    write_summary(render_summary(results, extra_note=truncation_note))
    wrote_outputs = write_outputs(
        {
            "has_reports": "true" if has_reports else "false",
            "had_errors": "true" if had_errors else "false",
            "reports_matrix": json.dumps(matrix, separators=(",", ":")),
        }
    )
    if wrote_outputs:
        return 0
    return 1 if had_errors else 0


def post_report_for_pr(
    report_dir: Path,
    repository: str,
    pr_number: int,
    base_sha: str,
    head_sha: str,
    token: str,
    cfg: fg_config.ForkGraderConfig,
    *,
    only_missing_or_stale: bool,
) -> tuple[str, str]:
    report = read_report_file(report_dir, pr_number, base_sha, head_sha, cfg)
    is_open, reason = live_pr_matches_open(repository, pr_number, base_sha, head_sha, token, cfg)
    if not is_open:
        return f"skipped ({reason})", ""

    existing = find_bot_comment(repository, pr_number, token, cfg)
    existing_id = None
    if existing is not None:
        existing_body = existing.get("body") if isinstance(existing.get("body"), str) else ""
        if only_missing_or_stale and f"Base: `{base_sha}`" in existing_body and f"Head: `{head_sha}`" in existing_body:
            is_open, reason = live_pr_matches_open(repository, pr_number, base_sha, head_sha, token, cfg)
            if not is_open:
                return f"skipped ({reason})", ""
            return "skipped (up to date)", ""
        existing_id = existing.get("id")
        if type(existing_id) is not int or existing_id < 1:
            raise ValueError(f"existing comment for PR #{pr_number} has an invalid id")
        write_url = f"https://api.github.com/repos/{repository}/issues/comments/{existing_id}"
        method = "PATCH"
        status = "updated"
    else:
        write_url = f"https://api.github.com/repos/{repository}/issues/{pr_number}/comments"
        method = "POST"
        status = "created"

    is_open, reason = live_pr_matches_open(repository, pr_number, base_sha, head_sha, token, cfg)
    if not is_open:
        return f"skipped ({reason})", ""

    _validate_api_url(write_url)
    req = Request(
        write_url,
        data=json.dumps({"body": report}).encode("utf-8"),
        headers={**_api_headers(token, cfg), "Content-Type": "application/json"},
        method=method,
    )
    with write_urlopen(req, timeout=API_TIMEOUT_SECONDS) as response:
        status_code = getattr(response, "status", None)
        if status_code is None and callable(getattr(response, "getcode", None)):
            status_code = response.getcode()
        payload = json.load(response)
    if method == "POST":
        valid = (
            status_code == 201
            and isinstance(payload, dict)
            and type(payload.get("id")) is int
            and payload["id"] >= 1
        )
    else:
        valid = (
            status_code == 200
            and isinstance(payload, dict)
            and type(payload.get("id")) is int
            and payload.get("id") == existing_id
        )
    if not valid:
        raise RuntimeError(f"unexpected GitHub comment {method} response (status={status_code})")
    return status, ""


def cmd_post(args: argparse.Namespace) -> int:
    try:
        repository = validate_repository(os.environ.get("GITHUB_REPOSITORY", ""))
        token = validate_token(os.environ.get("GITHUB_TOKEN", ""))
        pr_number = require_pr_number(args.pr_number)
        base_sha = validate_sha(args.base, "BASE_SHA")
        head_sha = validate_sha(args.head, "HEAD_SHA")
        raw_only = (
            os.environ.get("INPUT_ONLY_MISSING_OR_STALE", "")
            if args.only_missing_or_stale is None
            else args.only_missing_or_stale
        )
        only_missing_or_stale = parse_bool_flag(raw_only)
        cfg = fp.get_config()
        status, note = post_report_for_pr(
            args.report_dir,
            repository,
            pr_number,
            base_sha,
            head_sha,
            token,
            cfg,
            only_missing_or_stale=only_missing_or_stale,
        )
    except (HTTPError, OSError, RuntimeError, ValueError) as exc:
        print(f"dispatch_fork_footprint: {sanitize_note(str(exc))}", file=sys.stderr)
        return 2

    safe_note = sanitize_note(note)
    note_suffix = f" ({safe_note})" if safe_note else ""
    line = f"PR #{pr_number} {base_sha[:12]}..{head_sha[:12]}: {status}{note_suffix}"
    print(line)
    write_summary(f"- PR #{pr_number} (`{base_sha[:12]}..{head_sha[:12]}`): {status}{note_suffix}\n")
    return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)

    grade_parser = sub.add_parser("grade", help="Generate bounded reports for open pull requests (read-only).")
    grade_parser.add_argument("--report-dir", type=Path, required=True)
    grade_parser.add_argument(
        "--pr-number",
        default=os.environ.get("INPUT_PR_NUMBER", ""),
        help="Optional open PR number to refresh (blank refreshes all open PRs).",
    )
    grade_parser.add_argument(
        "--only-missing-or-stale",
        nargs="?",
        const="true",
        default=None,
        help="Skip open PRs whose existing Fork footprint comment matches live base and head SHAs.",
    )
    grade_parser.add_argument(
        "--deadline-seconds",
        default=DEFAULT_BATCH_DEADLINE_SECONDS,
        help="Soft batch time budget in seconds before stopping unattempted PRs.",
    )

    post_parser = sub.add_parser("post", help="Validate and post a pre-generated report for one pull request.")
    post_parser.add_argument("--report-dir", type=Path, required=True)
    post_parser.add_argument("--pr-number", default=os.environ.get("PR_NUMBER", ""))
    post_parser.add_argument("--base", default=os.environ.get("BASE_SHA", ""))
    post_parser.add_argument("--head", default=os.environ.get("HEAD_SHA", ""))
    post_parser.add_argument(
        "--only-missing-or-stale",
        nargs="?",
        const="true",
        default=None,
        help="Skip posting when the existing Fork footprint comment already matches base and head SHAs.",
    )
    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    if args.command == "grade":
        return cmd_grade(args)
    if args.command == "post":
        return cmd_post(args)
    parser.error(f"unknown command: {args.command}")
    return 2


if __name__ == "__main__":
    raise SystemExit(main())
