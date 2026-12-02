"""Android bridge for the built-in yt-dlp engine."""

import json
import os


def _make_options(options_json, quickjs_path, playlist=False):
    from yt_dlp import YoutubeDL

    supplied = json.loads(options_json or "{}")
    options = {
        "quiet": True,
        "no_warnings": True,
        "skip_download": True,
        "noplaylist": not playlist,
        "extract_flat": "in_playlist" if playlist else False,
        "ignoreerrors": False,
        "socket_timeout": 30,
        "retries": 2,
        "fragment_retries": 2,
        "cachedir": False,
    }

    format_selector = supplied.get("format")
    if format_selector:
        options["format"] = format_selector

    for source_key, target_key in (
        ("user_agent", "user_agent"),
        ("referer", "referer"),
        ("proxy", "proxy"),
        ("cookies_file", "cookiefile"),
        ("extractor_args", "extractor_args"),
    ):
        value = supplied.get(source_key)
        if value:
            options[target_key] = value

    if supplied.get("geo_bypass", True):
        options["geo_bypass"] = True

    if quickjs_path and os.path.isfile(quickjs_path):
        try:
            os.chmod(quickjs_path, 0o700)
        except OSError:
            pass
        options["js_runtimes"] = {"quickjs": {"path": quickjs_path}}

    return YoutubeDL(options)


def version_info():
    import yt_dlp
    from yt_dlp import version

    return json.dumps({
        "version": getattr(version, "__version__", getattr(yt_dlp, "version", "unknown")),
        "channel": getattr(version, "CHANNEL", "stable"),
        "commit": getattr(version, "RELEASE_GIT_HEAD", ""),
        "origin": getattr(version, "ORIGIN", ""),
        "variant": getattr(version, "VARIANT", ""),
    })


def extract_media(url, options_json=None, quickjs_path=None):
    with _make_options(options_json, quickjs_path, playlist=False) as ydl:
        info = ydl.extract_info(url, download=False)
        if not info:
            raise RuntimeError("yt-dlp did not return video metadata")
        return json.dumps(ydl.sanitize_info(info), separators=(",", ":"))


def extract_playlist(url, options_json=None, quickjs_path=None):
    with _make_options(options_json, quickjs_path, playlist=True) as ydl:
        info = ydl.extract_info(url, download=False)
        if not info:
            raise RuntimeError("yt-dlp did not return playlist metadata")
        return json.dumps(ydl.sanitize_info(info), separators=(",", ":"))
