#!/usr/bin/env python3
"""Checks that ntfy relays behave the way Walcott uses them. Standard library only.

    scripts/check-relays.py [--state FILE] [URL ...]      # the checks below, now
    scripts/check-relays.py --recheck --state FILE        # hours later: is the cache still there?

Per relay, on a fresh random topic, with random bytes (nothing about any family):
  health      GET /v1/health
  socket      WebSocket /<topic>/ws answers an "open" event
  publish     POST of a small body answers JSON with id and time (Walcott's receipt)
  live        that message arrives on the open socket
  poll        GET /<topic>/json?poll=1&since=all returns it, and since=<unix time> too
  large       POST of a 6 kB body (as Walcott sends it: no Filename) comes back as an
              attachment on the SAME host under /file/ (RelayBacklog.onRelay), and the file
              holds the same bytes; "no" means the relay refuses attachments (largeMessages=false)
  --recheck   polls the topics of an earlier run: the small message must still be cached
              (Walcott reads up to 12 h of backlog) and the attachment's expiry is reported.
"""
import argparse, base64, json, os, socket, ssl, sys, time, urllib.parse, urllib.request

DEFAULT = [
    "https://ntfy.sh",
    "https://ntfy.envs.net", "https://ntfy.adminforge.de", "https://ntfy.hostux.net",
    "https://ntfy.mzte.de",
]  # ntfy.tedomum.fr and notify.utilibre.org work but refuse attachments (2026-12-08): left out.
UA = "walcott-relay-check"


def http(method, url, body=None, timeout=15):
    req = urllib.request.Request(url, data=body, method=method, headers={"User-Agent": UA})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return r.status, r.read()
    except urllib.error.HTTPError as e:
        return e.code, e.read()


def lines(data):
    return [json.loads(l) for l in data.decode().splitlines() if l.strip()]


class Ws:
    """Just enough of RFC 6455 to read ntfy's text frames."""

    def __init__(self, url, timeout=10):
        u = urllib.parse.urlparse(url)
        raw = socket.create_connection((u.hostname, u.port or 443), timeout=timeout)
        self.s = ssl.create_default_context().wrap_socket(raw, server_hostname=u.hostname)
        key = base64.b64encode(os.urandom(16)).decode()
        self.s.sendall((f"GET {u.path}?{u.query} HTTP/1.1\r\nHost: {u.hostname}\r\nUser-Agent: {UA}\r\n"
                        f"Upgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: {key}\r\n"
                        f"Sec-WebSocket-Version: 13\r\n\r\n").encode())
        head = b""
        while b"\r\n\r\n" not in head:
            chunk = self.s.recv(1)
            if not chunk:
                raise IOError("closed during handshake")
            head += chunk
        if b" 101 " not in head.split(b"\r\n")[0]:
            raise IOError(head.split(b"\r\n")[0].decode())

    def _read(self, n):
        out = b""
        while len(out) < n:
            chunk = self.s.recv(n - len(out))
            if not chunk:
                raise IOError("closed")
            out += chunk
        return out

    def next_text(self, deadline):
        while time.time() < deadline:
            self.s.settimeout(max(0.1, deadline - time.time()))
            b0, b1 = self._read(2)
            n = b1 & 0x7F
            if n == 126:
                n = int.from_bytes(self._read(2), "big")
            elif n == 127:
                n = int.from_bytes(self._read(8), "big")
            payload = self._read(n)
            if b0 & 0x0F == 1:
                return json.loads(payload)
        raise TimeoutError

    def close(self):
        self.s.close()


def check(base, results):
    r = {"relay": base, "topic": "wcheck" + os.urandom(8).hex()}
    topic_url = f"{base}/{r['topic']}"
    st, body = http("GET", f"{base}/v1/health")
    r["health"] = st == 200 and json.loads(body or b"{}").get("healthy") is True
    ws = None
    try:
        ws = Ws(f"{base.replace('https://', 'wss://')}/{r['topic']}/ws")
        r["socket"] = ws.next_text(time.time() + 10).get("event") == "open"
    except Exception as e:  # noqa: BLE001
        r["socket"] = f"no ({e})"
    small = base64.b64encode(os.urandom(96))
    st, body = http("POST", topic_url, small)
    pub = json.loads(body) if st == 200 else {}
    r["publish"] = bool(pub.get("id") and pub.get("time")) or f"no (HTTP {st} {body[:80]!r})"
    if ws and r["socket"] is True:
        try:
            deadline = time.time() + 10
            while True:
                ev = ws.next_text(deadline)
                if ev.get("event") == "message":
                    r["live"] = ev.get("id") == pub.get("id") and ev.get("message", "").encode() == small
                    break
        except Exception as e:  # noqa: BLE001
            r["live"] = f"no ({e})"
        ws.close()
    # Some relays (ntfy.sh, adminforge measured 2026-12-08) write their cache in batches: a poll
    # straight after the publish does not see it yet. Walcott never polls that soon (the socket
    # delivers live; polls read a backlog), so wait like it would.
    time.sleep(3)
    st, body = http("GET", f"{topic_url}/json?poll=1&since=all")
    ids = [m.get("id") for m in lines(body)] if st == 200 else []
    st2, body2 = http("GET", f"{topic_url}/json?poll=1&since={int(pub.get('time', time.time())) - 5}")
    ids2 = [m.get("id") for m in lines(body2)] if st2 == 200 else []
    r["poll"] = pub.get("id") in ids and pub.get("id") in ids2
    big = base64.b64encode(os.urandom(4500))  # 6000 bytes, over ntfy's 4096-byte message limit
    st, body = http("POST", topic_url, big)
    att = (json.loads(body).get("attachment") if st == 200 else None) or {}
    url = att.get("url", "")
    if not url:
        r["large"] = f"no (HTTP {st} {body[:80]!r})"
    else:
        same = urllib.parse.urlparse(url)
        here = urllib.parse.urlparse(base)
        on_relay = (same.scheme, same.hostname, same.port) == (here.scheme, here.hostname, here.port) \
            and same.path.startswith("/file/")
        fst, fbody = http("GET", url)
        r["large"] = on_relay and fst == 200 and fbody == big or f"no (on_relay={on_relay} file={fst} url={url})"
        r["attachment_expires_in_h"] = round((att.get("expires", 0) - time.time()) / 3600, 1)
    r["small_id"], r["published_at"] = pub.get("id"), pub.get("time")
    results.append(r)
    ok = all(r.get(k) is True for k in ("health", "socket", "publish", "live", "poll"))
    flags = " ".join(f"{k}={'ok' if r.get(k) is True else r.get(k)}" for k in
                     ("health", "socket", "publish", "live", "poll", "large"))
    print(f"{'OK  ' if ok else 'FAIL'} {base}: {flags}"
          + (f" attachment_expiry={r['attachment_expires_in_h']}h" if "attachment_expires_in_h" in r else ""))


def recheck(state):
    for r in state:
        if not r.get("small_id"):
            continue
        st, body = http("GET", f"{r['relay']}/{r['topic']}/json?poll=1&since=all")
        ids = [m.get("id") for m in lines(body)] if st == 200 else []
        age_h = (time.time() - r["published_at"]) / 3600
        print(f"{'OK  ' if r['small_id'] in ids else 'GONE'} {r['relay']}: message published "
              f"{age_h:.1f} h ago {'still cached' if r['small_id'] in ids else 'no longer cached'}")


def main():
    p = argparse.ArgumentParser()
    p.add_argument("relays", nargs="*")
    p.add_argument("--state", help="where to keep topics and ids for --recheck")
    p.add_argument("--recheck", action="store_true")
    a = p.parse_args()
    if a.recheck:
        recheck(json.load(open(a.state)))
        return
    results = []
    for base in a.relays or DEFAULT:
        try:
            check(base.rstrip("/"), results)
        except Exception as e:  # noqa: BLE001
            print(f"FAIL {base}: {e}")
        time.sleep(1)
    if a.state:
        json.dump(results, open(a.state, "w"), indent=1)


if __name__ == "__main__":
    sys.exit(main())
