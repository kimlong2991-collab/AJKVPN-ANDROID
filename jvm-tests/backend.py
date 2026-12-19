# tiny backend: TCP echo on 18998, HTTP on 18999 (/big = 6MB deterministic), UDP DNS-like responder on 15353
import socket, threading, hashlib, http.server, socketserver
def big():
    out=bytearray(); i=0
    while len(out) < 6*1024*1024:
        out += hashlib.sha256(str(i).encode()).digest(); i+=1
    return bytes(out)
BIG=big()
class H(http.server.BaseHTTPRequestHandler):
    protocol_version="HTTP/1.1"
    def do_GET(self):
        b = BIG if self.path=="/big" else b"hello from backend\n"
        self.send_response(200); self.send_header("Content-Length",str(len(b))); self.end_headers(); self.wfile.write(b)
    def log_message(self,*a): pass
class TS(socketserver.ThreadingMixIn, http.server.HTTPServer): daemon_threads=True; allow_reuse_address=True
threading.Thread(target=TS(("127.0.0.1",18999),H).serve_forever,daemon=True).start()
def echo():
    s=socket.socket(); s.setsockopt(socket.SOL_SOCKET,socket.SO_REUSEADDR,1); s.bind(("127.0.0.1",18998)); s.listen(50)
    while True:
        c,_=s.accept()
        def run(c=c):
            while True:
                d=c.recv(65536)
                if not d: break
                c.sendall(d)
            try: c.shutdown(socket.SHUT_WR)
            except: pass
        threading.Thread(target=run,daemon=True).start()
threading.Thread(target=echo,daemon=True).start()
u=socket.socket(socket.AF_INET,socket.SOCK_DGRAM); u.bind(("127.0.0.1",15353))
def dns():
    while True:
        d,a=u.recvfrom(4096)
        n=d[13:13+d[12]]
        try:
            open("/home/claude/jtest/env/dnsq.log","a").write(n.decode("latin1").lower()+"\n")
        except Exception: pass
        ttl = b"\x00\x00\x00\x01" if n==b"stale1" else b"\x00\x00\x00\x3c"
        # reply = same id, QR bit set, same question, plus marker bytes
        r=bytearray(d); r[2]|=0x80
        if n.lower().startswith(b"cache") or n==b"stale1": r[6]=0; r[7]=1      # ANCOUNT=1 -> cacheable positive answer
        r+=b"\xc0\x0c\x00\x01\x00\x01"+ttl+b"\x00\x04\x7f\x00\x00\x01"
        if d[12:16]==b"\x03big": r+=b"\x00"*1600
        if d[12:16]==b"\x04slow": 
            import time; time.sleep(0.3)
        u.sendto(bytes(r),a)
threading.Thread(target=dns,daemon=True).start()
print("backend up",flush=True)
threading.Event().wait()
