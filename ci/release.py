"""Decides whether main holds something to release, and puts a tested version on the download page.

  release.py plan      writes release, code and name to $GITHUB_OUTPUT
  release.py publish APK CODE

Every phone installs a published version by itself and cannot go back, so this stops when in doubt.
"""
import hashlib
import json
import os
import re
import subprocess
import sys
import time
import urllib.request

PAGE = "ThymoFieten/iptv-player"  # The public repository that phones look at.
LATEST = f"https://raw.githubusercontent.com/{PAGE}/main/latest.json"
PACKAGE = "app.iptvplayer.cast"
# Only changes to these reach a phone.
APP = ("app/src/main/", "app/build.gradle.kts", "app/proguard-rules.pro", "build.gradle.kts", "settings.gradle.kts", "gradle.properties", "gradle/")
# These decide what may be released, so a change to them waits for a person: Actions > Release > Run workflow.
GUARDS = (".github/", "ci/", "config/", "REVIEW.md")
REVIEW = "Review"  # The name of the job in review.yml.


def run(*command, **more):
    return subprocess.run(command, check=True, text=True, stdout=subprocess.PIPE, **more).stdout.strip()


def github(path):
    return json.loads(run("gh", "api", path))


def reaches_phones(files):
    return any(f.startswith(APP) for f in files)


def guards_changed(files):
    return [f for f in files if f.startswith(GUARDS)]


def next_version(latest):
    code = int(latest["code"]) + 1
    return code, f"0.{code}"


def unreviewed(commits, pulls_of, checks_of):
    """The commits that did not come in through a pull request whose last state passed the review."""
    bad = []
    for sha in commits:
        merged = [p for p in pulls_of(sha) if p.get("merged_at") and p.get("merge_commit_sha") == sha]
        if not any(c["name"] == REVIEW and c["conclusion"] == "success" for p in merged for c in checks_of(p["head"]["sha"])):
            bad.append(sha)
    return bad


def describe(code, name, sha256, apk, commit):
    """What the app reads. It ignores the commit, which tells the next release where this one ended."""
    return json.dumps({"code": code, "name": name, "apk": apk, "sha256": sha256, "commit": commit}) + "\n"


def readme(text, name):
    """Points the download links at the new version. The links to the old app under its first name stay."""
    new, count = re.subn(rf"https://github\.com/{PAGE}/(?:raw/main/iptv-player-[\d.]+\.apk|releases/download/v[\d.]+/iptv-player\.apk)",
                         f"https://github.com/{PAGE}/releases/download/v{name}/iptv-player.apk", text)
    if not count:
        raise SystemExit("The README of the download page has no link to replace.")
    return re.sub(r"iptv-player-[\d.]+\.apk", "iptv-player.apk", new)


def published():
    # raw.githubusercontent.com may be minutes behind, so ask the repository itself.
    return json.loads(run("gh", "api", f"repos/{PAGE}/contents/latest.json", "-H", "Accept: application/vnd.github.raw+json"))


def plan():
    latest = published()
    code, name = next_version(latest)
    last = latest["commit"]
    run("git", "merge-base", "--is-ancestor", last, "HEAD")
    again = os.environ.get("AGAIN", "")
    if again:
        if not re.fullmatch(r"v[\d.]+", again):
            raise SystemExit("Give the name of an earlier version, such as v0.23.")
        run("git", "rev-parse", "--verify", f"refs/tags/{again}")
        release = True
    else:
        files = run("git", "diff", "--name-only", last, "HEAD").splitlines()
        release = reaches_phones(files)
        if release and guards_changed(files) and os.environ.get("APPROVED") != "true":
            raise SystemExit("Not released: the checks themselves changed, so a person has to start this release. " + ", ".join(guards_changed(files)))
        if release:
            repo = os.environ["GITHUB_REPOSITORY"]
            commits = run("git", "rev-list", "--first-parent", f"{last}..HEAD").split()
            bad = unreviewed(commits, lambda s: github(f"repos/{repo}/commits/{s}/pulls"),
                             lambda s: github(f"repos/{repo}/commits/{s}/check-runs?check_name={REVIEW}&filter=latest")["check_runs"])
            if bad:
                raise SystemExit("Not released: no passed review for " + ", ".join(bad))
    print(f"Last release {latest['name']}. " + (f"Next: {name}." if release else "Nothing in it reaches the phones."))
    with open(os.environ["GITHUB_OUTPUT"], "a") as out:
        out.write(f"release={'true' if release else 'false'}\ncode={code}\nname={name}\n")


def publish(apk, code):
    latest, code, name = published(), int(code), f"0.{int(code)}"
    if next_version(latest)[0] != code:
        raise SystemExit(f"The download page moved on to {latest['name']} in the meantime.")
    tag, folder = f"v{name}", os.path.join(os.environ["RUNNER_TEMP"], "page")
    sha256 = hashlib.sha256(open(apk, "rb").read()).hexdigest()
    upload = os.path.join(os.environ["RUNNER_TEMP"], "iptv-player.apk")
    os.replace(apk, upload)
    run("gh", "release", "create", tag, upload, "--repo", PAGE, "--target", "main", "--title", f"IPTV Player {name}", "--notes", "Installs itself on phones that have the app.")
    link = f"https://github.com/{PAGE}/releases/download/{tag}/iptv-player.apk"
    with urllib.request.urlopen(link, timeout=120) as answer:
        if hashlib.sha256(answer.read()).hexdigest() != sha256:
            raise SystemExit("The uploaded file is damaged. No phone was told about it.")
    run("gh", "auth", "setup-git")
    run("git", "clone", "--quiet", "--depth", "1", f"https://github.com/{PAGE}", folder)
    page = os.path.join(folder, "README.md")
    text = readme(open(page).read(), name)
    open(page, "w").write(text)
    open(os.path.join(folder, "latest.json"), "w").write(describe(code, name, sha256, link, os.environ["GITHUB_SHA"]))
    run("git", "-C", folder, "-c", "user.name=release", "-c", "user.email=release@users.noreply.github.com", "commit", "--quiet", "-am", f"Publish IPTV Player {name}")
    run("git", "-C", folder, "push", "--quiet")
    for _ in range(20):
        with urllib.request.urlopen(LATEST, timeout=30) as answer:
            if json.load(answer)["code"] == code:
                return print(f"Published {name}.")
        time.sleep(30)
    raise SystemExit("Published, but the address that phones read still shows the old version.")


if __name__ == "__main__":
    {"plan": plan, "publish": publish}[sys.argv[1]](*sys.argv[2:])
