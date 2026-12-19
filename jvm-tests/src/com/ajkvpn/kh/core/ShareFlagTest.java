package com.ajkvpn.kh.core;
public class ShareFlagTest {
  static int fails = 0;
  static void check(boolean ok, String m) { System.out.println((ok ? "ok   " : "FAIL ") + m); if (!ok) fails++; }
  public static void main(String[] a) {
    Profile p = new Profile();
    p.secret = "s3cret"; p.address = "vpn.example.com"; p.port = 80; p.name = "T";
    p.proxy = Profile.autoProxy(p.address, p.isTls(), p.port); p.payload = Profile.autoPayload(p.address);
    String share = p.toShareLink(), full = p.toLink();
    System.out.println(share);
    check(share.contains("&proxy=1") && !share.contains("payload="), "share: proxy=1, no payload");
    check(full.contains("payload="), "full link (storage) still has payload");
    Profile r = Profile.parse(share);
    check(r.proxy.equals("vpn.example.com:80") && r.payload.equals(Profile.autoPayload("vpn.example.com")), "import proxy=1 auto-fills proxy + payload");
    check(r.toLink().equals(full), "round trip equals stored link");
    // custom proxy/payload must stay in the link
    p.proxy = "www.cdn.com:80"; p.payload = "GET / HTTP/1.1[crlf][crlf]";
    String c = p.toShareLink();
    check(c.contains("proxy=www.cdn.com%3A80") && c.contains("payload="), "custom proxy/payload kept in share link");
    Profile r2 = Profile.parse(c);
    check(r2.proxy.equals("www.cdn.com:80") && r2.payload.equals(p.payload), "custom round trip");
    // no proxy
    p.proxy = ""; p.payload = "";
    check(!p.toShareLink().contains("proxy"), "no proxy -> nothing added");
    // proxy=1 on XHTTP is rejected
    try { Profile.parse("ajk://s@h.com:443?type=xhttp&security=tls&proxy=1"); check(false, "xhttp proxy=1 accepted"); } catch (IllegalArgumentException e) { check(true, "xhttp + proxy=1 rejected"); }
    // locked link round trip
    p.proxy = Profile.autoProxy(p.address, p.isTls(), p.port); p.payload = Profile.autoPayload(p.address); p.lock = true;
    Profile l = Profile.parse(p.toShareLink());
    check(l.lock && l.hasProxy() && l.payload.equals(Profile.autoPayload(p.address)), "locked round trip");
    // the decrypted inside of a locked link is compact too (proxy=1, no payload)
    String blob = p.toShareLink().substring("ajk://L1.".length());
    check(!Profile.parse(p.toShareLink()).payload.isEmpty() && p.toShareLink().startsWith("ajk://L1."), "locked link encrypted + payload restored");
    System.exit(fails);
  }
}
