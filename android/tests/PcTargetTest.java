package jp.kohaku.roomlink;

import java.io.IOException;
import java.net.*;
import java.util.Arrays;

/** Exercise the Android-independent LAN logic without sending anything to a real PC. */
public final class PcTargetTest {
    private static final String MAC = "a0-b1-c2-d3-e4-f5";
    private static final String IP = "192.168.7.130";

    private static void check(boolean value) {
        if (!value) throw new AssertionError();
    }

    private static void reject(String mac, String ip, String port) {
        try {
            new PcTarget(mac, ip, port);
            throw new AssertionError("Invalid target accepted");
        } catch (IllegalArgumentException expected) {}
    }

    private static final class Capture extends DatagramSocket {
        int sends;
        DatagramPacket packet;
        boolean fail;
        Capture() throws SocketException { super((SocketAddress) null); }
        @Override public void send(DatagramPacket data) throws IOException {
            sends++;
            if (fail) throw new IOException();
            packet = data;
        }
    }

    public static void main(String[] args) throws Exception {
        for (String mac : new String[]{"", "ABCDEF", "000000000000", "ffffffffffff",
                "01:00:5E:00:00:01", "00:00:00:00:00:ZZ"}) reject(mac, IP, "");
        for (String ip : new String[]{"localhost", "8.8.8.8", "127.0.0.1", "::1", "169.254.0.1",
                "172.32.1.1", "192.168.01.1", "192.168.1.256", "10.1", "10.0.0.1."}) reject(MAC, ip, "");
        for (String port : new String[]{"0", "-1", "65536", "1.1", "80/tcp"}) reject(MAC, IP, port);
        PcTarget pc = new PcTarget(MAC, IP, "");
        check(pc.mac.equals("A0:B1:C2:D3:E4:F5") && pc.port == 0);
        check(new PcTarget("a0b1c2d3e4f5", "172.31.0.1", "65535").port == 65535);
        InetAddress local = InetAddress.getByName("192.168.7.129");
        PcTarget wakeOnly = new PcTarget(MAC, "", "");
        check(wakeOnly.address == null && wakeOnly.port == 0);
        check(wakeOnly.broadcastFor(local, 26).getHostAddress().equals("192.168.7.191"));
        check(wakeOnly.broadcastFor(InetAddress.getByName("8.8.8.8"), 24) == null);
        reject(MAC, "", "443");
        InetAddress dest = pc.broadcastFor(local, 26);
        check(dest.getHostAddress().equals("192.168.7.191"));
        check(pc.broadcastFor(local, 23).getHostAddress().equals("192.168.7.255"));
        check(pc.broadcastFor(local, 31) == null && pc.broadcastFor(local, 0) == null);
        check(pc.broadcastFor(pc.address, 24) == null);
        check(pc.broadcastFor(InetAddress.getByName("192.168.7.10"), 26) == null);
        for (String ip : new String[]{"192.168.7.128", "192.168.7.191"})
            check(new PcTarget(MAC, ip, "").broadcastFor(local, 26) == null);
        try (Capture out = new Capture()) {
            pc.wake(out, dest);
            check(out.sends == 1 && out.getBroadcast() && out.packet.getAddress().equals(dest));
            check(out.packet.getPort() == 9 && out.packet.getLength() == 102);
            byte[] packet = out.packet.getData();
            for (int i = 0; i < 6; i++) check(packet[i] == -1);
            byte[] mac = {(byte)0xa0,(byte)0xb1,(byte)0xc2,(byte)0xd3,(byte)0xe4,(byte)0xf5};
            for (int i = 6; i < 102; i += 6)
                check(Arrays.equals(mac, Arrays.copyOfRange(packet, i, i + 6)));
            out.fail = true;
            try { pc.wake(out, dest); throw new AssertionError(); }
            catch (IOException expected) { check(out.sends == 2); }
        }
        PcTarget tcp = new PcTarget(MAC, IP, "443");
        try (Socket socket = new Socket() {
            @Override public void connect(SocketAddress addr, int timeout) {
                check(addr.equals(new InetSocketAddress(tcp.address, 443)) && timeout == 1600);
            }
        }) { tcp.checkTcp(socket); }
        try (Socket socket = new Socket() {
            @Override public void connect(SocketAddress addr, int timeout) throws IOException {
                throw new SocketTimeoutException();
            }
        }) {
            try { tcp.checkTcp(socket); throw new AssertionError(); }
            catch (SocketTimeoutException expected) {}
        }
        System.out.println("PC: validation, subnet, magic packet, single send and TCP checks passed.");
    }
}
