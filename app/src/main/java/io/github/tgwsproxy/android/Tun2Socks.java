package io.github.tgwsproxy.android;

/** JNI bridge to hev-socks5-tunnel (names are fixed at native build time). */
final class Tun2Socks {
    static { System.loadLibrary("hev-socks5-tunnel"); }

    static native void TProxyStartService(String configPath, int fd);
    static native void TProxyStopService();
    static native long[] TProxyGetStats();
}
