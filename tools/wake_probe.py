"""Probe how a TV on your LAN can be woken from the network. Python 3, standard library only.

Configuration from the environment (nothing is hard-coded):
  ARC_TV_HOST    the TV's address
  ARC_TV_MAC     the TV's hardware address as aa:bb:cc:dd:ee:ff (read it with adb or the router; apps cannot)
  ARC_SUBNET     the first three parts of your network, e.g. 10.20.30  (only needed for `spray`)

  python wake_probe.py watch SECONDS    ping once every ~1.5 s and print alive or -
  python wake_probe.py probe            ping and try the usual standby ports (8009 8008 8010 6465 6466 8765 5555)
  python wake_probe.py magic            magic payload unicast to the TV (ports 9 and 7), plus broadcast
  python wake_probe.py magicb           broadcast-only magic packet (measured: does NOT wake a sleeping Wi-Fi chip)
  python wake_probe.py unicast          one small plain UDP datagram (measured: does NOT wake it)
  python wake_probe.py umagic1          one magic payload unicast to the TV (measured: wakes it for ~6 s)
  python wake_probe.py spray            the same payload to every address of ARC_SUBNET.0/24 (no IP needed)
  python wake_probe.py tcp1 PORT        one TCP connect to a port

Run `watch` in one window and a wake method in another; require 12+ seconds of dead pings before each test.
See docs/HANDOVER_POWER_ON.md section 5.1 for the measured results."""
import os
import socket
import subprocess
import sys
import time

HOST = os.environ.get("ARC_TV_HOST", "")
MAC = os.environ.get("ARC_TV_MAC", "")
SUBNET = os.environ.get("ARC_SUBNET", "")


def need(name, value):
    if not value:
        sys.exit("set " + name + " in the environment")
    return value


def alive():
    flag = "-n" if os.name == "nt" else "-c"
    wait = ["-w", "800"] if os.name == "nt" else ["-W", "1"]
    r = subprocess.run(["ping", flag, "1"] + wait + [HOST], capture_output=True, text=True)
    return "ttl=" in r.stdout.lower()


def tcp(port):
    s = socket.socket()
    s.settimeout(1.5)
    try:
        s.connect((HOST, port))
        return "open"
    except Exception as e:
        return type(e).__name__
    finally:
        s.close()


def payload():
    mac = bytes.fromhex(need("ARC_TV_MAC", MAC).replace(":", ""))
    return b"\xff" * 6 + mac * 16


def main():
    mode = sys.argv[1] if len(sys.argv) > 1 else ""
    need("ARC_TV_HOST", HOST)
    udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    udp.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
    if mode == "watch":
        for _ in range(int(sys.argv[2])):
            print(time.strftime("%H:%M:%S"), "alive" if alive() else "-", flush=True)
            time.sleep(1.5)
    elif mode == "probe":
        print("ping", alive())
        for p in (8009, 8008, 8010, 6465, 6466, 8765, 5555):
            print(p, tcp(p))
    elif mode == "magic":
        pkt = payload()
        for _ in range(3):
            for port in (9, 7):
                for dst in (HOST, "255.255.255.255"):
                    udp.sendto(pkt, (dst, port))
            time.sleep(0.3)
        print("sent")
    elif mode == "magicb":
        pkt = payload()
        for _ in range(3):
            udp.sendto(pkt, ("255.255.255.255", 9))
            time.sleep(0.3)
        print("sent broadcast-only")
    elif mode == "unicast":
        udp.sendto(b"arc-poke", (HOST, 9))
        print("sent")
    elif mode == "umagic1":
        udp.sendto(payload(), (HOST, 9))
        print("sent")
    elif mode == "spray":
        pkt = payload()
        base = need("ARC_SUBNET", SUBNET)
        for last in range(1, 255):
            try:
                udp.sendto(pkt, ("%s.%d" % (base, last), 9))
            except OSError:
                pass
        print("sprayed 254 addresses")
    elif mode == "tcp1":
        print("port", sys.argv[2], "->", tcp(int(sys.argv[2])))
    else:
        print(__doc__)


if __name__ == "__main__":
    main()
