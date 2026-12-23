"""Glue between the Android service and the (bundled or downloaded) core."""
import asyncio
import collections
import importlib
import json
import logging
import os
import sys
import threading
import time

import tgws_updater as updater

_root = None
_lock = threading.RLock()
_thread = None
_loop = None
_stop = None
_core = None          # imported proxy.tg_ws_proxy
_core_version = None
_core_path = None     # sys.path entry of a downloaded core
_error = ""
_started_at = 0.0
_update = {"status": "idle", "latest": None, "message": ""}
_logs = collections.deque(maxlen=400)


class _Ring(logging.Handler):
    def emit(self, record):
        try:
            _logs.append(self.format(record))
        except Exception:
            pass


def configure(files_dir):
    global _root
    with _lock:
        if _root:
            return
        _root = os.path.join(files_dir, "cores")
        handler = _Ring()
        handler.setFormatter(logging.Formatter("%(asctime)s %(levelname)-5s %(message)s", "%H:%M:%S"))
        root = logging.getLogger()
        root.setLevel(logging.INFO)
        root.addHandler(handler)
        for noisy in ("asyncio", "httpx", "httpcore", "hpack"):
            logging.getLogger(noisy).setLevel(logging.WARNING)


def _purge():
    global _core, _core_path
    for name in [n for n in sys.modules if n == "proxy" or n.startswith("proxy.")]:
        del sys.modules[name]
    if _core_path in sys.path:
        sys.path.remove(_core_path)
    _core = _core_path = None
    importlib.invalidate_caches()


def _load():
    global _core, _core_path, _core_version
    _purge()
    base = updater.bundled_version()
    pick = updater.best_downloaded(_root, base)
    if pick:
        _core_version, _core_path = pick
        sys.path.insert(0, _core_path)
    else:
        _core_version = base
    _core = importlib.import_module("proxy.tg_ws_proxy")
    # Hide the Cloudflare domains in the on-screen log, like the desktop app
    censor = sys.modules["proxy.utils"].DomainCensorFilter()
    for handler in logging.getLogger().handlers:
        if isinstance(handler, _Ring):
            handler.filters = [censor]


def _apply_config(cfg):
    config = sys.modules["proxy.config"]
    pc = config.proxy_config
    pc.host = "127.0.0.1"
    pc.port = int(cfg["port"])
    pc.secret = cfg["secret"]
    pc.dc_redirects = config.parse_dc_ip_list(cfg.get("dc_ip", "").split())
    pc.pool_size = max(0, min(16, int(cfg.get("pool_size", 4))))
    pc.fallback_cfproxy = bool(cfg.get("cfproxy", True))
    pc.cfproxy_user_domains = config.coerce_domain_list(cfg.get("cf_domain", ""))
    pc.cfproxy_worker_domains = config.coerce_domain_list(cfg.get("worker_domain", ""))


def _serve(cfg, ready, failure):
    global _loop, _stop
    loop = asyncio.new_event_loop()
    asyncio.set_event_loop(loop)

    async def main():
        global _stop
        _stop = asyncio.Event()
        task = asyncio.ensure_future(_core._run(_stop))
        while not task.done() and getattr(_core, "_server_instance", None) is None:
            await asyncio.sleep(0.05)
        if not task.done():
            ready.set()
        await task

    try:
        _loop = loop
        loop.run_until_complete(main())
    except BaseException as exc:
        logging.getLogger("tgws").error("Proxy stopped: %r", exc)
        failure.append(exc)
    finally:
        try:
            loop.close()
        finally:
            ready.set()


def start(config_json):
    """Blocks until listening or failed. Returns "" or an error text."""
    global _thread, _error, _started_at
    with _lock:
        if is_running():
            return ""
        cfg = json.loads(config_json)
        _error = ""
        for _ in range(3):
            failure = []
            try:
                _load()
                _apply_config(cfg)
                ready = threading.Event()
                _thread = threading.Thread(target=_serve, args=(cfg, ready, failure), daemon=True)
                _thread.start()
                ready.wait(15)
            except Exception as exc:
                failure.append(exc)
            if not failure:
                if is_running():
                    _started_at = time.time()
                    return ""
                failure.append(RuntimeError("прокси не запустился"))
            exc = failure[0]
            # A busy port or bad settings are not the downloaded core's fault
            if _core_path or _version_is_downloaded():
                if not isinstance(exc, (OSError, ValueError)):
                    logging.getLogger("tgws").warning(
                        "Core %s is broken (%r), rolling back", _core_version, exc)
                    updater.mark_bad(_root, _core_version)
                    continue
            _error = _describe(exc)
            return _error
        _error = "не удалось запустить ядро"
        return _error


def _version_is_downloaded():
    return bool(_core_version) and os.path.isdir(os.path.join(_root, _core_version))


def _describe(exc):
    if isinstance(exc, OSError) and exc.errno in (48, 98):
        return "Порт занят. Выберите другой в настройках"
    return str(exc) or type(exc).__name__


def stop():
    global _thread
    with _lock:
        if _loop is not None and _stop is not None and not _loop.is_closed():
            try:
                _loop.call_soon_threadsafe(_stop.set)
            except RuntimeError:
                pass
        if _thread is not None:
            _thread.join(8)
            if not _thread.is_alive():
                _thread = None


def is_running():
    return _thread is not None and _thread.is_alive()


def state():
    # No lock: the UI must not freeze while start() is working
    out = {"running": is_running(), "error": _error, "up": 0, "down": 0,
           "active": 0, "total": 0, "ws": 0, "cf": 0, "tcp": 0, "uptime": 0,
           "update": _update}
    try:
        base = updater.bundled_version()
        pick = updater.best_downloaded(_root, base)
        newest = pick[0] if pick else base
        out["core"] = _core_version if out["running"] else newest
        out["bundled"] = base
        out["pending"] = newest if out["running"] and newest != _core_version else ""
        stats = sys.modules.get("proxy.stats")
        s = getattr(stats, "stats", None)
        if s is not None:
            out.update(up=s.bytes_up, down=s.bytes_down, active=s.connections_active,
                       total=s.connections_total, ws=s.connections_ws,
                       cf=s.connections_cfproxy, tcp=s.connections_tcp_fallback)
        if out["running"]:
            out["uptime"] = int(time.time() - _started_at)
    except Exception as exc:
        out["error"] = str(exc)
    return json.dumps(out)


def check_update(download=True):
    global _update
    _update = {"status": "checking", "latest": None, "message": "Проверяю GitHub…"}
    base = updater.bundled_version()
    pick = updater.best_downloaded(_root, base)
    current = pick[0] if pick else base
    _update = updater.check(_root, current, bool(download))
    logging.getLogger("tgws").info("Update check: %s", _update["status"])
    return _update["status"]


def logs():
    return "\n".join(list(_logs))
