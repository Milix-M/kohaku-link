package jp.kohaku.roomlink;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.util.Locale;

/** One locally configured desktop. No hostnames or destinations from Muse. */
final class PcTarget {
    static final int PROBE_TIMEOUT_MS = 1600;
    final String mac;
    final Inet4Address address; // null for wake-only registrations
    final int port; // zero selects Android's reachability probe
    private final byte[] hardware = new byte[6];

    PcTarget(String macInput, String ipInput, String tcpInput) {
        String hex = macInput.trim().replace('-', ':').toUpperCase(Locale.ROOT);
        if (!hex.matches("(?:[0-9A-F]{2}:){5}[0-9A-F]{2}|[0-9A-F]{12}"))
            throw new IllegalArgumentException("MACアドレスを確認してください");
        hex = hex.replace(":", "");
        StringBuilder normalized = new StringBuilder();
        for (int i = 0; i < hardware.length; i++) {
            String pair = hex.substring(i * 2, i * 2 + 2);
            hardware[i] = (byte) Integer.parseInt(pair, 16);
            if (i > 0) normalized.append(':');
            normalized.append(pair);
        }
        if ((hardware[0] & 1) != 0 || hex.equals("000000000000"))
            throw new IllegalArgumentException("PCのMACアドレスを指定してください");
        mac = normalized.toString();

        String tcp = tcpInput.trim();
        if (ipInput.trim().isEmpty()) {
            if (!tcp.isEmpty()) throw new IllegalArgumentException("状態確認にはIPv4アドレスが必要です");
            address = null;
            port = 0;
            return;
        }
        String[] parts = ipInput.trim().split("\\.", -1);
        String invalidIp = "PCのプライベートIPv4アドレスを指定してください";
        if (parts.length != 4) throw new IllegalArgumentException(invalidIp);
        byte[] bytes = new byte[4];
        for (int i = 0; i < 4; i++) {
            if (!parts[i].matches("0|[1-9][0-9]{0,2}") || Integer.parseInt(parts[i]) > 255)
                throw new IllegalArgumentException(invalidIp);
            bytes[i] = (byte) Integer.parseInt(parts[i]);
        }
        address = ipv4(bytes);
        if (!address.isSiteLocalAddress()) throw new IllegalArgumentException(invalidIp);
        if (!tcp.isEmpty() && (!tcp.matches("[1-9][0-9]{0,4}") || Integer.parseInt(tcp) > 65535))
            throw new IllegalArgumentException("TCPポートは1〜65535で指定してください");
        port = tcp.isEmpty() ? 0 : Integer.parseInt(tcp);
    }

    private static Inet4Address ipv4(byte[] bytes) {
        try {
            return (Inet4Address) InetAddress.getByAddress(bytes);
        } catch (UnknownHostException impossible) {
            throw new AssertionError(impossible);
        }
    }

    // Reject off-link, own, network and directed broadcast addresses for both operations.
    Inet4Address broadcastFor(InetAddress local, int prefix) {
        if (!(local instanceof Inet4Address) || !local.isSiteLocalAddress() ||
                prefix < 1 || prefix > 30 || local.equals(address))
            return null;
        int mask = -1 << (32 - prefix);
        int network = ByteBuffer.wrap(local.getAddress()).getInt() & mask;
        int broadcast = network | ~mask;
        if (address != null) {
            int pc = ByteBuffer.wrap(address.getAddress()).getInt();
            if ((pc & mask) != network || pc == network || pc == broadcast) return null;
        }
        return ipv4(ByteBuffer.allocate(4).putInt(broadcast).array());
    }

    void wake(DatagramSocket socket, InetAddress broadcast) throws IOException {
        byte[] packet = new byte[102];
        java.util.Arrays.fill(packet, 0, 6, (byte) 0xff);
        for (int offset = 6; offset < packet.length; offset += 6)
            System.arraycopy(hardware, 0, packet, offset, 6);
        socket.setBroadcast(true);
        socket.send(new DatagramPacket(packet, packet.length, broadcast, 9));
    }

    void checkTcp(Socket socket) throws IOException {
        if (port == 0) throw new IllegalStateException("No TCP port configured");
        socket.connect(new InetSocketAddress(address, port), PROBE_TIMEOUT_MS);
    }
}
