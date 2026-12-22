# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 harrison-Fx
"""
yt-dlp plugin: keep the preprocessed YouTube player between runs, so the slow part of the JavaScript challenge is done
once per player. yt-dlp has this cache but leaves it off because "files are large and we do not support rotation"; the app
does the rotation. The player is public JavaScript. Anything unexpected here leaves yt-dlp behaving as it does without it.
"""
try:
    import os
    import re

    from yt_dlp.extractor.youtube.jsc._builtin.ejs import EJSBaseJCP

    _orig = EJSBaseJCP._real_bulk_solve

    def _path(self, url):
        return self.ie.cache._get_cache_fn(self._CACHE_SECTION, f'player:{url}', 'json')

    def _drop(self, url):
        try:
            os.remove(_path(self, url))
        except Exception:
            pass

    def _usable(self, url):
        data = self.ie.cache.load(self._CACHE_SECTION, f'player:{url}')
        if isinstance(data, str) and len(data) > 1000:
            try:
                os.utime(_path(self, url))  # the app keeps the most recently used files
            except Exception:
                pass
            return True
        _drop(self, url)
        return False

    def _solve(self, requests):
        requests = list(requests)
        hits = []
        for url in dict.fromkeys(r.input.player_url for r in requests):
            found = re.search(r'/s/player/([0-9A-Za-z_-]{8})', url)
            hit = _usable(self, url)
            if hit:
                hits.append(url)
            self.logger.info(f'YankyPlayerCache {"hit" if hit else "miss"} {found.group(1) if found else "unknown"}')
        try:
            out = list(_orig(self, requests))
            bad = bool(hits) and any(r.error for r in out)
        except Exception:
            if not hits:
                raise
            bad = True
        if bad:
            self.logger.info('YankyPlayerCache unreadable')
            for url in hits:
                _drop(self, url)
            out = list(_orig(self, requests))
        yield from out

    EJSBaseJCP._real_bulk_solve = _solve
    EJSBaseJCP._ENABLE_PREPROCESSED_PLAYER_CACHE = True
except Exception:
    pass
