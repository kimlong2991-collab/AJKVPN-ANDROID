package com.ajkvpn.kh.core;

/** Test only: a TUN interface of this PC (needs root), see jvm-tests/tundev.c. */
final class TunDev {
  static { System.loadLibrary("tundev"); }
  static native int open(String name, String ip, int mtu);
  static native void close(int fd);
}
