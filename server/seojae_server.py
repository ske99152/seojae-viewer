# -*- coding: utf-8 -*-
"""서재 뷰어 PC 책 서버.

책 폴더를 서재 뷰어(폰 앱·웹)에서 읽을 수 있게 내 PC에서 열어 준다.
- 이 PC 안(127.0.0.1)에서만 듣는다. 밖에서는 Cloudflare Tunnel 같은 외부 주소를 거쳐 들어온다.
- 모든 요청은 연결 키가 맞아야 한다. 키는 처음 실행할 때 만들어 seojae_server.json에 둔다.
- 파일은 읽기만 한다. 쓰는 것은 읽은 위치 파일(seojae_sync.json) 하나뿐이다.

실행:        python seojae_server.py [책 폴더] [--port 8790]
설치(윈도우): python seojae_server.py --install [책 폴더]   로그인할 때 창 없이 자동으로 켜지게 등록하고 바로 켠다
해제:        python seojae_server.py --uninstall
외부 주소:   python seojae_server.py --url https://내주소   폰에서 한 번 누르면 연결되는 링크를 보여 준다
"""
import argparse
import hmac
import json
import os
import re
import secrets
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlsplit

HERE = os.path.dirname(os.path.abspath(__file__))
CONF = os.path.join(HERE, 'seojae_server.json')
SYNC = os.path.join(HERE, 'seojae_sync.json')
EXTS = {'txt', 'text', 'log', 'md', 'markdown', 'csv', 'srt', 'smi', 'json', 'epub', 'pdf', 'zip', 'cbz',
        'html', 'htm', 'xhtml', 'docx', 'jpg', 'jpeg', 'png', 'gif', 'webp', 'bmp', 'avif', 'svg'}
MAX_DEPTH = 4
MAX_SYNC = 20 * 1024 * 1024
sync_lock = threading.Lock()


VIEWER = 'https://ske99152.github.io/seojae-viewer/'
RUN_KEY = r'Software\Microsoft\Windows\CurrentVersion\Run'
RUN_NAME = 'SeojaeBookServer'


def pick_folder():
    try:
        import tkinter
        from tkinter import filedialog
        tk = tkinter.Tk()
        tk.withdraw()
        tk.attributes('-topmost', True)
        d = filedialog.askdirectory(title='책 폴더를 고르세요')
        tk.destroy()
        return d or None
    except Exception:
        return None


def pythonw():
    w = os.path.join(os.path.dirname(sys.executable), 'pythonw.exe')
    return w if os.path.exists(w) else sys.executable


def install(conf):
    import subprocess
    import winreg
    cmd = '"%s" "%s"' % (pythonw(), os.path.abspath(__file__))
    with winreg.CreateKey(winreg.HKEY_CURRENT_USER, RUN_KEY) as k:
        winreg.SetValueEx(k, RUN_NAME, 0, winreg.REG_SZ, cmd)
    subprocess.Popen([pythonw(), os.path.abspath(__file__)], cwd=HERE, close_fds=True,
                     creationflags=subprocess.DETACHED_PROCESS | subprocess.CREATE_NEW_PROCESS_GROUP)
    if conf.get('tunnel'):  # 외부 주소용 터널도 창 없이 같이 켠다
        tcmd = cmd + ' --run-tunnel'
        with winreg.CreateKey(winreg.HKEY_CURRENT_USER, RUN_KEY) as k:
            winreg.SetValueEx(k, RUN_NAME + 'Tunnel', 0, winreg.REG_SZ, tcmd)
        subprocess.Popen([pythonw(), os.path.abspath(__file__), '--run-tunnel'], cwd=HERE, close_fds=True,
                         creationflags=subprocess.DETACHED_PROCESS | subprocess.CREATE_NEW_PROCESS_GROUP)
    print('설치했습니다. 지금 켰고, 앞으로 윈도우에 로그인하면 창 없이 자동으로 켜집니다.')


def uninstall():
    import winreg
    try:
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, RUN_KEY, 0, winreg.KEY_SET_VALUE) as k:
            for name in (RUN_NAME, RUN_NAME + 'Tunnel'):
                try:
                    winreg.DeleteValue(k, name)
                except OSError:
                    pass
    except OSError:
        pass
    print('자동 시작을 해제했습니다. 켜져 있는 서버는 PC를 다시 켜면 꺼집니다.')


def show(conf):
    from urllib.parse import quote
    print('  책 폴더 :', conf['root'])
    print('  이 PC 주소 : http://127.0.0.1:%d' % conf['port'])
    print('  연결 키 :', conf['key'])
    if conf.get('url'):
        print('  외부 주소 :', conf['url'])
        print('  폰 연결 링크 : %s#pc=%s&k=%s' % (VIEWER, quote(conf['url'], safe=''), conf['key']))


def load_conf(root, port):
    conf = {}
    if os.path.exists(CONF):
        with open(CONF, encoding='utf-8') as f:
            conf = json.load(f)
    if root:
        conf['root'] = os.path.abspath(root)
    if port:
        conf['port'] = port
    conf.setdefault('port', 8790)
    conf.setdefault('key', secrets.token_urlsafe(32))
    if not conf.get('root') and sys.stdout:
        conf['root'] = pick_folder()
    if not conf.get('root') or not os.path.isdir(conf['root']):
        sys.exit('책 폴더를 찾을 수 없습니다. 예: python seojae_server.py "C:\\Users\\나\\Desktop\\책"')
    with open(CONF, 'w', encoding='utf-8') as f:
        json.dump(conf, f, ensure_ascii=False, indent=2)
    return conf


def scan(root):
    """책 폴더 아래(하위 4단계까지)의 읽을 수 있는 파일 목록."""
    out = []
    base = root.rstrip('\\/')
    for cur, dirs, files in os.walk(base):
        rel = os.path.relpath(cur, base)
        depth = 0 if rel == '.' else rel.count(os.sep) + 1
        dirs[:] = [] if depth >= MAX_DEPTH else sorted(d for d in dirs if not d.startswith(('.', '$')))
        for name in sorted(files):
            if name.startswith('.') or name.rsplit('.', 1)[-1].lower() not in EXTS or '.' not in name:
                continue
            full = os.path.join(cur, name)
            try:
                st = os.stat(full)
            except OSError:
                continue
            out.append({'p': os.path.relpath(full, base).replace(os.sep, '/'), 'size': st.st_size, 'mt': int(st.st_mtime)})
    return out


class Handler(BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'
    conf = None

    def log_message(self, fmt, *args):
        pass

    def cors(self):
        self.send_header('Access-Control-Allow-Origin', '*')
        self.send_header('Access-Control-Allow-Headers', 'Authorization, Range, Content-Type')
        self.send_header('Access-Control-Allow-Methods', 'GET, PUT, OPTIONS')
        self.send_header('Access-Control-Expose-Headers', 'Content-Range, Content-Length, Accept-Ranges')
        self.send_header('Access-Control-Max-Age', '86400')
        self.send_header('Cache-Control', 'no-store')

    def reply(self, code, obj):
        body = json.dumps(obj, ensure_ascii=False).encode('utf-8')
        self.send_response(code)
        self.cors()
        self.send_header('Content-Type', 'application/json; charset=utf-8')
        self.send_header('Content-Length', str(len(body)))
        self.end_headers()
        if self.command != 'HEAD':
            self.wfile.write(body)

    def authed(self):
        got = self.headers.get('Authorization', '')
        got = got[7:] if got.startswith('Bearer ') else ''
        ok = hmac.compare_digest(got.encode('utf-8'), self.conf['key'].encode('utf-8'))
        if not ok:
            time.sleep(0.5)  # 키 맞히기 시도를 느리게
            self.reply(401, {'error': '연결 키가 맞지 않습니다'})
        return ok

    def resolve(self, rel):
        """책 폴더 밖을 가리키는 경로는 거절한다."""
        if any(seg.startswith('.') for seg in rel.split('/')):
            return None
        root = os.path.realpath(self.conf['root'])
        full = os.path.realpath(os.path.join(root, *[s for s in rel.split('/') if s]))
        if full != root and not full.startswith(root + os.sep):
            return None
        return full if os.path.isfile(full) else None

    def do_OPTIONS(self):
        self.send_response(204)
        self.cors()
        self.send_header('Content-Length', '0')
        self.end_headers()

    def do_GET(self):
        url = urlsplit(self.path)
        if not self.authed():
            return
        if url.path == '/api/ping':
            return self.reply(200, {'ok': True, 'name': os.path.basename(self.conf['root'].rstrip('\\/'))})
        if url.path == '/api/list':
            return self.reply(200, {'files': scan(self.conf['root'])})
        if url.path == '/api/sync':
            with sync_lock:
                try:
                    with open(SYNC, 'rb') as f:
                        body = f.read()
                except OSError:
                    body = b'{"books":[]}'
            self.send_response(200)
            self.cors()
            self.send_header('Content-Type', 'application/json; charset=utf-8')
            self.send_header('Content-Length', str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        if url.path == '/api/file':
            return self.send_file(parse_qs(url.query).get('p', [''])[0])
        self.reply(404, {'error': '없는 주소입니다'})

    def send_file(self, rel):
        full = self.resolve(rel)
        if not full:
            return self.reply(404, {'error': '파일이 없습니다'})
        size = os.path.getsize(full)
        start, end, code = 0, size - 1, 200
        m = re.fullmatch(r'bytes=(\d*)-(\d*)', self.headers.get('Range', '').strip())
        if m and (m.group(1) or m.group(2)):
            if m.group(1):
                start = int(m.group(1))
                end = min(int(m.group(2)), size - 1) if m.group(2) else size - 1
            else:
                start = max(0, size - int(m.group(2)))
            if start > end or start >= size:
                self.send_response(416)
                self.cors()
                self.send_header('Content-Range', 'bytes */%d' % size)
                self.send_header('Content-Length', '0')
                self.end_headers()
                return
            code = 206
        left = end - start + 1
        self.send_response(code)
        self.cors()
        self.send_header('Content-Type', 'application/octet-stream')
        self.send_header('Accept-Ranges', 'bytes')
        self.send_header('Content-Length', str(left))
        if code == 206:
            self.send_header('Content-Range', 'bytes %d-%d/%d' % (start, end, size))
        self.end_headers()
        try:
            with open(full, 'rb') as f:
                f.seek(start)
                while left > 0:
                    chunk = f.read(min(1 << 20, left))
                    if not chunk:
                        break
                    self.wfile.write(chunk)
                    left -= len(chunk)
        except (BrokenPipeError, ConnectionError):
            pass

    def do_PUT(self):
        if not self.authed():
            return
        if urlsplit(self.path).path != '/api/sync':
            return self.reply(404, {'error': '없는 주소입니다'})
        n = int(self.headers.get('Content-Length') or 0)
        if n <= 0 or n > MAX_SYNC:
            return self.reply(413, {'error': '기록이 너무 큽니다'})
        body = self.rfile.read(n)
        try:
            json.loads(body)
        except ValueError:
            return self.reply(400, {'error': '형식이 맞지 않습니다'})
        with sync_lock:
            tmp = SYNC + '.tmp'
            with open(tmp, 'wb') as f:
                f.write(body)
            os.replace(tmp, SYNC)
        self.reply(200, {'ok': True})


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('root', nargs='?')
    ap.add_argument('--port', type=int)
    ap.add_argument('--install', action='store_true')
    ap.add_argument('--uninstall', action='store_true')
    ap.add_argument('--url')
    ap.add_argument('--run-tunnel', action='store_true')
    a = ap.parse_args()
    if a.uninstall:
        return uninstall()
    conf = load_conf(a.root, a.port)
    if a.run_tunnel:
        import subprocess
        return subprocess.call(conf['tunnel'], creationflags=getattr(subprocess, 'CREATE_NO_WINDOW', 0))
    if a.url:
        conf['url'] = a.url.rstrip('/')
        with open(CONF, 'w', encoding='utf-8') as f:
            json.dump(conf, f, ensure_ascii=False, indent=2)
    if a.install or a.url:
        if a.install:
            install(conf)
        return show(conf)
    Handler.conf = conf
    try:
        srv = ThreadingHTTPServer(('127.0.0.1', conf['port']), Handler)
    except OSError:
        sys.exit('이미 켜져 있거나 %d번 포트를 다른 프로그램이 쓰고 있습니다.' % conf['port'])
    srv.daemon_threads = True
    print('서재 책 서버 실행 중')
    show(conf)
    print('이 창을 닫으면 서버가 꺼집니다.')
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == '__main__':
    main()
