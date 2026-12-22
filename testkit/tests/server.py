# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 harrison-Fx
import http.server, socketserver, sys, time, os
ROOT = sys.argv[2]
class H(http.server.BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def do_HEAD(self): self.do_GET(head=True)
    def do_GET(self, head=False):
        path = self.path.split('?')[0]
        if path == '/forbidden':
            self.send_response(403); self.end_headers(); return
        if path == '/hang':
            time.sleep(600); return
        f = os.path.join(ROOT, os.path.basename(path))
        if not os.path.isfile(f):
            self.send_response(404); self.end_headers(); return
        size = os.path.getsize(f)
        self.send_response(200); self.send_header('Content-Type', 'video/mp4'); self.send_header('Content-Length', str(size)); self.end_headers()
        if head: return
        slow = path.startswith('/slow')
        with open(f, 'rb') as fh:
            while True:
                b = fh.read(16384)
                if not b: break
                try: self.wfile.write(b)
                except Exception: return
                if slow: time.sleep(0.25)
class S(socketserver.ThreadingMixIn, http.server.HTTPServer): daemon_threads = True
S(('127.0.0.1', int(sys.argv[1])), H).serve_forever()
