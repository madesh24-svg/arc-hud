"""Test client for the Google TV Remote Service (protocol v2): pair, hold connections, send keys.

Needs Python 3 and the `openssl` command line tool (found on PATH, or set ARC_OPENSSL to its location).
Configuration is read from the environment, nothing is hard-coded:
  ARC_TV_HOST   the TV's address on your LAN
  ARC_CRED_DIR  where the test credential (self-signed certificate) is kept; defaults to ./atvcred
                (never commit this directory: it is a full-control credential for the TV)

  python atv_remote.py pair              shows a code on the TV; type it when asked
  python atv_remote.py hold SECONDS      two simultaneous connections with the same credential
  python atv_remote.py key CODE [CODE]   send Android key codes (3 = HOME wakes a TV that is asleep but reachable)

See docs/HANDOVER_POWER_ON.md section 5.3 for what was measured with it."""
import hashlib
import os
import shutil
import socket
import ssl
import subprocess
import sys
import time

HOST = os.environ.get("ARC_TV_HOST", "")
CRED = os.environ.get("ARC_CRED_DIR", os.path.join(os.getcwd(), "atvcred"))
OPENSSL = os.environ.get("ARC_OPENSSL") or shutil.which("openssl") or "openssl"


def varint(n):
    out = bytearray()
    while True:
        b = n & 0x7F
        n >>= 7
        if n:
            out.append(b | 0x80)
        else:
            out.append(b)
            return bytes(out)


def f_int(no, v):
    return varint(no << 3) + varint(v)


def f_ld(no, data):
    if isinstance(data, str):
        data = data.encode()
    return varint((no << 3) | 2) + varint(len(data)) + data


def _read_varint(buf, i):
    v = 0
    shift = 0
    while True:
        b = buf[i]
        i += 1
        v |= (b & 0x7F) << shift
        shift += 7
        if not b & 0x80:
            return v, i


def parse(buf):
    out = {}
    i = 0
    while i < len(buf):
        tag, i = _read_varint(buf, i)
        no, wt = tag >> 3, tag & 7
        if wt == 0:
            out[no], i = _read_varint(buf, i)
        elif wt == 2:
            ln, i = _read_varint(buf, i)
            out[no] = bytes(buf[i:i + ln])
            i += ln
        else:
            raise ValueError("wire type %d" % wt)
    return out


def read_frame(s):
    ln = 0
    shift = 0
    while True:
        b = s.recv(1)
        if not b:
            raise EOFError("closed")
        ln |= (b[0] & 0x7F) << shift
        shift += 7
        if not b[0] & 0x80:
            break
    data = b""
    while len(data) < ln:
        chunk = s.recv(ln - len(data))
        if not chunk:
            raise EOFError("closed")
        data += chunk
    return data


def send_frame(s, payload):
    s.sendall(varint(len(payload)) + payload)


def ensure_cred():
    os.makedirs(CRED, exist_ok=True)
    key, crt = os.path.join(CRED, "k.pem"), os.path.join(CRED, "c.pem")
    if not os.path.exists(crt):
        subprocess.run([OPENSSL, "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-keyout", key, "-out", crt,
                        "-subj", "/CN=atvremote", "-days", "3650"], check=True, capture_output=True)
    return crt, key


def modulus(path, der=False):
    args = [OPENSSL, "x509", "-noout", "-modulus", "-in", path]
    if der:
        args[2:2] = ["-inform", "DER"]
    h = subprocess.run(args, check=True, capture_output=True, text=True).stdout.strip().split("=")[1]
    return bytes.fromhex(h if len(h) % 2 == 0 else "0" + h)


def tls(port):
    if not HOST:
        sys.exit("set ARC_TV_HOST to the TV's address")
    crt, key = ensure_cred()
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    ctx.check_hostname = False
    ctx.verify_mode = ssl.CERT_NONE
    ctx.maximum_version = ssl.TLSVersion.TLSv1_2  # both ports accept only TLS 1.2
    ctx.set_ciphers("DEFAULT:@SECLEVEL=0")
    ctx.load_cert_chain(crt, key)
    return ctx.wrap_socket(socket.create_connection((HOST, port), timeout=10))


def outer(no, payload):
    return f_int(1, 2) + f_int(2, 200) + f_ld(no, payload)


def pair():
    s = tls(6467)
    der_path = os.path.join(CRED, "server.der")
    with open(der_path, "wb") as fh:
        fh.write(s.getpeercert(True) or b"")
    server_mod = modulus(der_path, der=True)
    client_mod = modulus(os.path.join(CRED, "c.pem"))
    exp = bytes([1, 0, 1])
    send_frame(s, outer(10, f_ld(1, "atvremote") + f_ld(2, "ARC-test")))
    print("pairing request ->", sorted(parse(read_frame(s))))
    enc = f_int(1, 3) + f_int(2, 6)
    send_frame(s, outer(20, f_ld(1, enc) + f_int(3, 1)))
    print("option ->", sorted(parse(read_frame(s))))
    send_frame(s, outer(30, f_ld(1, enc) + f_int(2, 1)))
    print("configuration ->", sorted(parse(read_frame(s))))
    code = input("Type the 6-character code now shown on the TV: ").strip().lower()
    digest = hashlib.sha256(client_mod + exp + server_mod + exp + bytes.fromhex(code[2:])).digest()
    print("check byte", "OK" if digest[0] == int(code[:2], 16) else "MISMATCH (wrong code)")
    send_frame(s, outer(40, f_ld(1, digest)))
    r = parse(read_frame(s))
    print("PAIRED" if 41 in r else "NOT PAIRED", "status", r.get(2))


class Remote:
    def __init__(self):
        self.s = tls(6466)
        self.s.settimeout(1.0)
        self.ready = False

    def pump(self):
        try:
            m = parse(read_frame(self.s))
        except socket.timeout:
            return
        if 1 in m:
            dev = (f_ld(1, "TV") + f_ld(2, "ARC-test") + f_int(3, 1) + f_ld(4, "1") + f_ld(5, "atvremote")
                   + f_ld(6, "1.0"))
            send_frame(self.s, f_ld(1, f_int(1, 622) + f_ld(2, dev)))
        if 2 in m:
            send_frame(self.s, f_ld(2, f_int(1, 622)))
        if 8 in m:
            send_frame(self.s, f_ld(9, f_int(1, parse(m[8]).get(1, 0))))
        if 40 in m:
            self.ready = True

    def wait_ready(self, seconds=10):
        t0 = time.time()
        while time.time() - t0 < seconds and not self.ready:
            self.pump()
        return self.ready

    def key(self, code):
        send_frame(self.s, f_ld(10, f_int(1, code) + f_int(2, 3)))


def hold(seconds):
    a, b = Remote(), Remote()
    print("A ready:", a.wait_ready(), "| B ready:", b.wait_ready())
    end = time.time() + seconds
    while time.time() < end:
        a.pump()
        b.pump()
    print("both still open after", seconds, "s")


def keys(codes):
    r = Remote()
    print("ready:", r.wait_ready())
    for c in codes:
        r.key(int(c))
        print("sent key", c, flush=True)
        time.sleep(0.6)
        r.pump()


if __name__ == "__main__":
    mode = sys.argv[1] if len(sys.argv) > 1 else ""
    if mode == "pair":
        pair()
    elif mode == "hold" and len(sys.argv) > 2:
        hold(int(sys.argv[2]))
    elif mode == "key" and len(sys.argv) > 2:
        keys(sys.argv[2:])
    else:
        print(__doc__)
