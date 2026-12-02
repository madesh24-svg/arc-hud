package io.archud.link;

import android.content.Context;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;

/**
 * POWER ON for a TV that is off. The TV's own network chip stays awake and wakes the TV when it receives a magic
 * packet (6 bytes of FF, then its hardware address 16 times) in a frame addressed to it. A broadcast never reaches a
 * sleeping Wi-Fi chip, so the packet is sent straight to every address of this phone's own network, the saved TV
 * address and the low addresses first: no address has to be known or stay the same, because only the sleeping TV's
 * chip answers for its own address. When the TV announces itself again, ARC on the TV is told to light the screen.
 * Measured on a Google TV in real standby: one such packet wakes it for about 6 seconds, long enough for this.
 * Measured too: a TV that has settled into deep standby, or just lost mains power, has its Wi-Fi off and cannot be
 * woken from the network at all; with ARC holding its keep-reachable lock the TV looks off but stays reachable, and
 * the first step below is enough. The phone says "The TV is on" only when ARC reports that the screen really is on.
 */
final class PowerOn {
    interface Say {
        void say(String message);
    }

    private static final int PORT = 9;
    private static final int ROUNDS = 8;
    private static final long ROUND_MS = 1800;
    private static volatile boolean running;

    private PowerOn() {
    }

    /** Starts the wake in the background; reports progress through say (called on a background thread). */
    static void start(final Context context, final Say say) {
        if (running) {
            say.say("Already trying to wake the TV.");
            return;
        }
        final Context c = context.getApplicationContext();
        running = true;
        Thread t = new Thread(() -> {
            try {
                run(c, say);
            } finally {
                running = false;
            }
        }, "arclink-poweron");
        t.setDaemon(true);
        t.start();
    }

    private static void run(Context c, Say say) {
        // 1. the TV is reachable (it looks off but ARC on it is listening): just ask it to light the screen
        String[] now = Finder.status(c);
        if (now != null && !"OFFLINE".equals(now[1])) {
            say.say("Waking the TV...");
            lightScreen(c, say);
            return;
        }
        // 2. the TV is off the network: a network wake needs its real hardware address
        byte[] mac = mac(Store.tvMac(c));
        if (mac == null) {
            say.say("The TV is not on the network and has not told this phone a hardware address, so it cannot be "
                    + "woken from here. Switch it on once with its own remote; after that ARC keeps it reachable.");
            return;
        }
        byte[] packet = new byte[6 + 16 * 6];
        for (int i = 0; i < 6; i++) {
            packet[i] = (byte) 0xFF;
        }
        for (int i = 0; i < 16; i++) {
            System.arraycopy(mac, 0, packet, 6 + i * 6, 6);
        }
        List<String> targets = targets(Store.host(c));
        if (targets.isEmpty()) {
            say.say("Connect the phone to the home Wi-Fi to power on the TV.");
            return;
        }
        long start = System.currentTimeMillis();
        say.say("Waking the TV...");
        try (DatagramSocket socket = new DatagramSocket()) {
            for (int round = 1; round <= ROUNDS; round++) {
                for (String ip : targets) {
                    try {
                        socket.send(new DatagramPacket(packet, packet.length, InetAddress.getByName(ip), PORT));
                    } catch (IOException ignored) {
                        // that address is not reachable from here; the others still go out
                    }
                }
                try {
                    Thread.sleep(ROUND_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (Finder.heardSince(c, start)) {
                    lightScreen(c, say);
                    return;
                }
            }
        } catch (IOException e) {
            say.say("Could not send on the network: " + e.getMessage());
            return;
        }
        say.say("The TV did not wake. Its network wake may be off: check the TV's Network standby or Wake on Wi-Fi "
                + "setting, or use its own remote.");
    }

    /** The TV is on the network again: tell ARC on it to light the screen and keep itself reachable. */
    private static void lightScreen(Context c, Say say) {
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                TvClient.Reply r = TvClient.post(Store.host(c), "/key", Store.pin(c), "k=screenon&n=1");
                if (r.ok()) {
                    say.say("The TV is on.");
                    return;
                }
                say.say("The TV answered: " + r.text);
                return;

            } catch (IOException e) {
                try {
                    Thread.sleep(700);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
        say.say("The TV woke but did not answer the screen-on request; try SCREEN ON.");
    }

    /** "aa:bb:cc:dd:ee:ff" to its 6 bytes, or null if it is not a hardware address. */
    static byte[] mac(String text) {
        if (text == null || !text.matches("(?i)([0-9a-f]{2}:){5}[0-9a-f]{2}")
                || text.equals("02:00:00:00:00:00") || text.equals("00:00:00:00:00:00")) {
            return null; // not an address, or the placeholder Android 11+ hands out instead of the real one
        }
        byte[] b = new byte[6];
        String[] parts = text.split(":");
        for (int i = 0; i < 6; i++) {
            b[i] = (byte) Integer.parseInt(parts[i], 16);
        }
        return b;
    }

    /**
     * Every address of this phone's own network except its own, in the order most likely to hit first: the saved TV
     * address, then the low addresses (home routers hand those out first), then the rest. A very large network
     * (wider than /22) is cut to the 254 addresses around the phone.
     */
    static List<String> targets(String savedHost) {
        List<String> out = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs != null && ifs.hasMoreElements()) {
                NetworkInterface ni = ifs.nextElement();
                if (!ni.isUp() || ni.isLoopback()) {
                    continue;
                }
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    InetAddress a = ia.getAddress();
                    if (!(a instanceof Inet4Address) || !a.isSiteLocalAddress()) {
                        continue;
                    }
                    int prefix = ia.getNetworkPrefixLength();
                    if (prefix < 22 || prefix > 30) {
                        prefix = 24;
                    }
                    byte[] ab = a.getAddress();
                    int me = ((ab[0] & 0xff) << 24) | ((ab[1] & 0xff) << 16) | ((ab[2] & 0xff) << 8) | (ab[3] & 0xff);
                    int mask = -1 << (32 - prefix);
                    int base = me & mask;
                    int count = (1 << (32 - prefix)) - 2;
                    if (!savedHost.isEmpty() && TvClient.isLocalIp(savedHost) && !out.contains(savedHost)) {
                        out.add(savedHost);
                    }
                    for (int pass = 0; pass < 2; pass++) {
                        for (int i = 1; i <= count; i++) {
                            boolean low = i <= 30 || (i & 0xff) <= 30;
                            if ((pass == 0) != low) {
                                continue;
                            }
                            int addr = base + i;
                            if (addr == me) {
                                continue;
                            }
                            String s = ((addr >> 24) & 0xff) + "." + ((addr >> 16) & 0xff) + "."
                                    + ((addr >> 8) & 0xff) + "." + (addr & 0xff);
                            if (!out.contains(s)) {
                                out.add(s);
                            }
                        }
                    }
                    return out;
                }
            }
        } catch (IOException ignored) {
            // no interface information
        }
        return out;
    }
}
