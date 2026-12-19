package com.ajkvpn.kh.core;
public class ResolverTest {
  static int fails = 0;
  static void eq(String what, Object a, Object b) { boolean ok = String.valueOf(a).equals(String.valueOf(b)); if (!ok) fails++; System.out.println((ok ? "OK   " : "FAIL ") + what + " -> " + a + (ok ? "" : "   expected " + b)); }
  public static void main(String[] x) {
    Profile p = Profile.parse("ajk://s3cret@1.2.3.4:53?type=dns&security=none&host=t.example.com&resolver=8.8.8.8:53#A");
    eq("dns + resolver 8.8.8.8:53: dnsHost", p.dnsHost(), "8.8.8.8"); eq("  dnsPort", p.dnsPort(), 53); eq("  resolver stored", p.resolver, "8.8.8.8:53");
    eq("  link round-trip has resolver", Profile.parse(p.toLink()).resolver, "8.8.8.8:53");
    p = Profile.parse("ajk://s3cret@ipvps:53?type=dns&host=t.example.com&resolver=ipvps:5353");
    eq("resolver ipvps:5353 port", p.dnsPort(), 5353); eq("  host", p.dnsHost(), "ipvps");
    p = Profile.parse("ajk://s3cret@9.9.9.9:53?type=dns&host=t.example.com");
    eq("no resolver -> address", p.dnsHost() + ":" + p.dnsPort(), "9.9.9.9:53"); eq("  link has no resolver param", p.toLink().contains("resolver="), false);
    p = Profile.parse("ajk://s3cret@203.0.113.10:53?type=dns&host=t.example.com&resolver=1.1.1.1");
    eq("resolver without port defaults 53", p.dnsHost() + ":" + p.dnsPort(), "1.1.1.1:53");
    p = Profile.parse("ajk://s3cret@203.0.113.10:53?type=dns2&host=abc123&resolver=1.1.1.1");
    eq("dns2 ignores resolver (dials server)", p.dnsHost() + ":" + p.dnsPort() + " resolver='" + p.resolver + "'", "203.0.113.10:53 resolver=''");
    eq("dns2 link has no resolver param", p.toLink().contains("resolver="), false);
    p = new Profile(); p.secret = "k"; p.type = "dns"; p.host = "t.example.com"; p.address = "8.8.8.8:53"; p.port = 0; p.validate();
    eq("address field '8.8.8.8:53' split", p.address + "|" + p.port, "8.8.8.8|53");
    p = new Profile(); p.secret = "k"; p.type = "dns"; p.host = "t.example.com"; p.address = "ipvps:5300"; p.port = 53; p.validate();
    eq("address field 'ipvps:5300' split", p.address + "|" + p.port, "ipvps|5300");
    p = new Profile(); p.secret = "k"; p.type = "dns"; p.host = "t.example.com"; p.address = "x"; p.port = 53; p.resolver = "[2001:4860:4860::8888]:53"; p.validate();
    eq("ipv6 resolver", p.dnsHost() + "|" + p.dnsPort() + "|" + p.resolver, "2001:4860:4860::8888|53|[2001:4860:4860::8888]:53");
    p = new Profile(); p.secret = "k"; p.type = "ws"; p.address = "e.com"; p.resolver = "8.8.8.8:53"; p.validate();
    eq("ws ignores resolver", p.resolver, "");
    try { p = new Profile(); p.secret = "k"; p.type = "dns"; p.host = "t.example.com"; p.address = "x"; p.port = 53; p.resolver = "8.8.8.8:99999"; p.validate(); eq("bad resolver rejected", "accepted", "rejected"); }
    catch (IllegalArgumentException e) { eq("bad resolver rejected", "rejected", "rejected"); }
    System.out.println(fails == 0 ? "RESOLVER TESTS PASSED" : "FAILURES: " + fails); System.exit(fails);
  }
}
