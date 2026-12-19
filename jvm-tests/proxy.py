"""Mock HTTP proxy for tests (port 18081).
 * request with Host == www.cdn.com  -> answered locally (like a CDN edge answering /cdn-cgi/trace)
 * CONNECT host:port                 -> plain tunnel to the AJK server
 * request with any other Host       -> raw pipe to the AJK server (head forwarded as is)
 * first byte 0x16 (TLS hello)       -> raw pipe to the TLS listener
Every request line is logged to proxy.log."""
import asyncio, os
LOG = open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "proxy.log"), "a", buffering=1)
PLAIN, TLS = ("127.0.0.1", 18080), ("127.0.0.1", 18443)

async def pipe(r, w):
    try:
        while True:
            d = await r.read(65536)
            if not d: break
            w.write(d); await w.drain()
    except Exception: pass
    finally:
        try: w.close()
        except Exception: pass

async def tunnel(cr, cw, dest, first=b""):
    ur, uw = await asyncio.open_connection(*dest)
    if first: uw.write(first); await uw.drain()
    await asyncio.gather(pipe(cr, uw), pipe(ur, cw))

async def handle(cr, cw):
    try:
        while True:
            first = await cr.readexactly(1)
            if first == b"\x16":
                LOG.write("TLS-HELLO\n"); return await tunnel(cr, cw, TLS, first)
            head = first + await cr.readuntil(b"\r\n\r\n")
            lines = head.decode("latin1").split("\r\n")
            req = lines[0]
            hdr = {l.split(":",1)[0].strip().lower(): l.split(":",1)[1].strip() for l in lines[1:] if ":" in l}
            LOG.write(f"REQ {req} | host={hdr.get('host','')} | upgrade={hdr.get('upgrade','')} | conn={hdr.get('connection','')}\n")
            if req.startswith("CONNECT "):
                cw.write(b"HTTP/1.1 200 Connection established\r\n\r\n"); await cw.drain()
                return await tunnel(cr, cw, TLS if req.split()[1].endswith(":18443") else PLAIN)
            if hdr.get("host","") == "www.cdn.com":
                body = b"fl=1\nh=www.cdn.com\nvisit_scheme=http\n"
                cw.write(b"HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: %d\r\n\r\n" % len(body) + body)
                await cw.drain(); continue
            return await tunnel(cr, cw, PLAIN, head)
    except Exception as e:
        LOG.write(f"ERR {e!r}\n")
    finally:
        try: cw.close()
        except Exception: pass

async def main():
    s = await asyncio.start_server(handle, "127.0.0.1", 18081)
    async with s: await s.serve_forever()
asyncio.run(main())
