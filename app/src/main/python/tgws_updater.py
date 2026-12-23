"""Fetches newer releases of the proxy core from GitHub. Stdlib + certifi only,
so a broken downloaded core can never break the updater itself."""
import io
import json
import os
import re
import shutil
import ssl
import threading
import urllib.request
import zipfile

REPO = "Flowseal/tg-ws-proxy"
API_URL = "https://api.github.com/repos/%s/releases/latest" % REPO
ZIP_URL = "https://github.com/%s/archive/refs/tags/%s.zip"
TAG_RE = re.compile(r"^v?(\d+(?:\.\d+){1,3})$")
MAX_ZIP = 30 * 1024 * 1024
MAX_FILE = 2 * 1024 * 1024
# Version of the proxy/ folder shipped inside the APK; update together with it
BUNDLED = "1.12.0"
REQUIRED = ("__init__.py", "tg_ws_proxy.py", "config.py", "stats.py", "utils.py")

_lock = threading.Lock()


def version_tuple(v):
    parts = [int(x) for x in v.split(".")]
    return tuple(parts + [0] * (4 - len(parts)))


def read_version(package_dir):
    with open(os.path.join(package_dir, "__init__.py"), encoding="utf-8") as f:
        m = re.search(r"__version__\s*=\s*['\"]([\d.]+)['\"]", f.read())
    if not m:
        raise ValueError("no __version__ in core")
    return m.group(1)


def bundled_version():
    return BUNDLED


def _bad_file(root):
    return os.path.join(root, "bad.json")


def bad_versions(root):
    try:
        with open(_bad_file(root), encoding="utf-8") as f:
            return set(json.load(f))
    except (OSError, ValueError):
        return set()


def mark_bad(root, version):
    bad = bad_versions(root) | {version}
    os.makedirs(root, exist_ok=True)
    with open(_bad_file(root), "w", encoding="utf-8") as f:
        json.dump(sorted(bad), f)
    shutil.rmtree(os.path.join(root, version), ignore_errors=True)


def best_downloaded(root, base):
    """(version, sys.path entry) of the newest usable download, or None."""
    found = []
    bad = bad_versions(root)
    try:
        names = os.listdir(root)
    except OSError:
        return None
    for name in names:
        if not TAG_RE.match(name) or name in bad:
            continue
        if not os.path.isfile(os.path.join(root, name, "proxy", "tg_ws_proxy.py")):
            continue
        if version_tuple(name) > version_tuple(base):
            found.append(name)
    if not found:
        return None
    best = max(found, key=version_tuple)
    return best, os.path.join(root, best)


def _get(url, limit):
    ctx = ssl.create_default_context()
    try:
        import certifi
        ctx.load_verify_locations(cafile=certifi.where())
    except Exception:
        pass
    req = urllib.request.Request(url, headers={
        "User-Agent": "tgws-android",
        "Accept": "application/vnd.github+json",
    })
    with urllib.request.urlopen(req, timeout=20, context=ctx) as resp:
        data = resp.read(limit + 1)
    if len(data) > limit:
        raise ValueError("download too large")
    return data


def install_zip(root, version, data):
    """Extract only proxy/*.py, syntax-check it, then publish atomically."""
    tmp = os.path.join(root, ".tmp-" + version)
    shutil.rmtree(tmp, ignore_errors=True)
    os.makedirs(os.path.join(tmp, "proxy"))
    try:
        names = set()
        with zipfile.ZipFile(io.BytesIO(data)) as z:
            for info in z.infolist():
                parts = info.filename.split("/")
                # <repo>-<version>/proxy/<file>.py
                if len(parts) != 3 or parts[1] != "proxy":
                    continue
                name = parts[2]
                if not re.match(r"^\w+\.py$", name):
                    continue
                if info.file_size > MAX_FILE:
                    raise ValueError("file too large: " + name)
                source = z.read(info)
                compile(source, name, "exec")
                with open(os.path.join(tmp, "proxy", name), "wb") as f:
                    f.write(source)
                names.add(name)
        missing = [n for n in REQUIRED if n not in names]
        if missing:
            raise ValueError("incomplete core, missing " + ", ".join(missing))
        if read_version(os.path.join(tmp, "proxy")) != version:
            raise ValueError("version does not match the release tag")
        target = os.path.join(root, version)
        shutil.rmtree(target, ignore_errors=True)
        os.rename(tmp, target)
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


def check(root, current, download=True):
    """Returns {status, latest, message}. status: latest|downloaded|available|bad|error"""
    with _lock:
        try:
            release = json.loads(_get(API_URL, 1024 * 1024))
            tag = str(release.get("tag_name", ""))
            m = TAG_RE.match(tag)
            if not m:
                raise ValueError("unexpected release tag %r" % tag)
            latest = m.group(1)
            if version_tuple(latest) <= version_tuple(current):
                return {"status": "latest", "latest": latest,
                        "message": "Установлена последняя версия"}
            if latest in bad_versions(root):
                return {"status": "bad", "latest": latest,
                        "message": "Версия %s не запустилась, пропущена" % latest}
            if os.path.isdir(os.path.join(root, latest)):
                return {"status": "downloaded", "latest": latest,
                        "message": "Версия %s готова к запуску" % latest}
            if not download:
                return {"status": "available", "latest": latest,
                        "message": "Доступна версия %s" % latest}
            os.makedirs(root, exist_ok=True)
            install_zip(root, latest, _get(ZIP_URL % (REPO, tag), MAX_ZIP))
            return {"status": "downloaded", "latest": latest,
                    "message": "Версия %s скачана" % latest}
        except Exception as exc:
            return {"status": "error", "latest": None,
                    "message": "Не удалось проверить: %s" % exc}
