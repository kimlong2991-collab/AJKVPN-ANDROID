package com.ajkvpn.kh.core

/**
 * The shell scripts of root mode, as plain text (no Android classes here, so they can be run and checked on a PC).
 *
 * Hotspot: Android sends hotspot guests straight to mobile data / Wi-Fi, never into a VPN. With root the guests' packets
 * are routed into the VPN interface instead:
 *  - ip rule  PREF      "came in from the hotspot"        -> own table: default = VPN interface
 *  - ip rule  PREF + 1  "answers from the VPN to a guest" -> own table: guest subnet = hotspot interface
 *  - iptables: guests may pass (before Android's own chain, which drops them), get the phone's VPN address (MASQUERADE),
 *    and their DNS lookups go to the VPN's DNS server
 *  - IPv6 of guests is refused (the VPN is IPv4 only), so nothing goes around it
 *  - Android 12+ forwards guests in the kernel's fast path (BPF programs on the hotspot interface) before any of this;
 *    those programs are taken off
 * The table ends in "unreachable": when the VPN interface disappears, guests lose the internet instead of leaking.
 */
object RootScript {
    private const val PREF = 1033                 // before all of Android's own rules (10000 and up)
    private const val TABLE = 102331              // Android's tables are 1000 + interface number

    /** One hotspot interface: ap0 / wlan1 / rndis0 ... with its subnet, e.g. 192.168.43.0/24. */
    data class Tether(val iface: String, val net: String)

    private val NAME = Regex("^[A-Za-z0-9._-]{1,15}$")
    private val NET = Regex("^\\d{1,3}(\\.\\d{1,3}){3}/\\d{1,2}$")
    private val IP = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")

    /** Only names and addresses that are nothing but names and addresses ever reach the root shell. */
    fun valid(t: Tether) = NAME.matches(t.iface) && NET.matches(t.net)

    private val HEAD = """
        PATH=/system/bin:/system/xbin:/vendor/bin:${'$'}PATH
        W="-w 5"; iptables -w 5 -nL FORWARD >/dev/null 2>&1 || W=""
        t4() { iptables ${'$'}W "${'$'}@" 2>/dev/null; }
        t6() { ip6tables ${'$'}W "${'$'}@" 2>/dev/null; }
    """.trimIndent()

    private val CLEAN = """
        n=0; while [ ${'$'}n -lt 20 ] && ip rule del pref $PREF 2>/dev/null; do n=${'$'}((n+1)); done
        n=0; while [ ${'$'}n -lt 20 ] && ip rule del pref ${PREF + 1} 2>/dev/null; do n=${'$'}((n+1)); done
        ip route flush table $TABLE 2>/dev/null
        while t4 -D FORWARD -j ajk_fwd; do :; done; t4 -F ajk_fwd; t4 -X ajk_fwd
        while t4 -t nat -D PREROUTING -j ajk_dns; do :; done; t4 -t nat -F ajk_dns; t4 -t nat -X ajk_dns
        while t4 -t nat -D POSTROUTING -j ajk_nat; do :; done; t4 -t nat -F ajk_nat; t4 -t nat -X ajk_nat
        while t4 -t mangle -D FORWARD -j ajk_mss; do :; done; t4 -t mangle -F ajk_mss; t4 -t mangle -X ajk_mss
        while t6 -D FORWARD -j ajk_fwd; do :; done; t6 -F ajk_fwd; t6 -X ajk_fwd
        while t6 -D INPUT -j ajk_in; do :; done; t6 -F ajk_in; t6 -X ajk_in
    """.trimIndent()

    /** Takes everything away; hotspot guests use the phone's normal internet again. [dir] = folder of [offload]. */
    fun clean(dir: String) = HEAD + "\n" + CLEAN + "\n" + """
        F='$dir/offload.old'
        if [ -f "${'$'}F" ]; then
          V=${'$'}(cat "${'$'}F"); rm -f "${'$'}F"
          case "${'$'}V" in 0|1) settings put global tether_offload_disabled "${'$'}V";; *) settings delete global tether_offload_disabled;; esac >/dev/null 2>&1
        fi
        true
    """.trimIndent()

    /** Tethering hardware acceleration off while the VPN shares (read by Android when a hotspot starts). The old value is kept. */
    fun offload(dir: String) = """
        PATH=/system/bin:/system/xbin:${'$'}PATH
        F='$dir/offload.old'
        [ -f "${'$'}F" ] || settings get global tether_offload_disabled > "${'$'}F" 2>/dev/null
        settings put global tether_offload_disabled 1 >/dev/null 2>&1
        true
    """.trimIndent()

    /** Routes the guests of [tethers] into [tun]. Safe to run again at any time. Prints "ok", or what failed. */
    fun apply(tun: String, mtu: Int, dns: String, tethers: List<Tether>): String {
        require(NAME.matches(tun) && IP.matches(dns) && tethers.all { valid(it) }) { "bad interface" }
        val s = StringBuilder(HEAD).append('\n').append(CLEAN).append('\n')
        s.append("""
            bad() { echo "failed: ${'$'}1"; }
            [ "${'$'}(cat /proc/sys/net/ipv4/ip_forward)" = 1 ] || echo 1 > /proc/sys/net/ipv4/ip_forward
            RP=0; [ "${'$'}(cat /proc/sys/net/ipv4/conf/all/rp_filter 2>/dev/null)" = 1 ] && RP=2
            echo ${'$'}RP > /proc/sys/net/ipv4/conf/$tun/rp_filter 2>/dev/null
            ip route add unreachable default metric 9999 table $TABLE || bad route
            ip route add default dev $tun table $TABLE || bad route
            t4 -N ajk_fwd; t4 -t nat -N ajk_dns; t4 -t nat -N ajk_nat; t4 -t mangle -N ajk_mss
            t6 -N ajk_fwd; t6 -N ajk_in
            t4 -t mangle -A ajk_mss -o $tun -p tcp --tcp-flags SYN,RST SYN -j TCPMSS --set-mss ${mtu - 40}
            t4 -t mangle -A ajk_mss -i $tun -p tcp --tcp-flags SYN,RST SYN -j TCPMSS --set-mss ${mtu - 40}
        """.trimIndent()).append('\n')
        for (t in tethers) s.append("""
            # ${t.iface}
            echo ${'$'}RP > /proc/sys/net/ipv4/conf/${t.iface}/rp_filter 2>/dev/null
            ${bpfOff(t.iface)}
            ip route add ${t.net} dev ${t.iface} table $TABLE || bad route
            t4 -A ajk_fwd -i ${t.iface} -o $tun -j ACCEPT || bad forward
            t4 -A ajk_fwd -i $tun -o ${t.iface} -j ACCEPT || bad forward
            t4 -t nat -A ajk_nat -s ${t.net} -o $tun -j MASQUERADE || bad nat
            t4 -t nat -A ajk_dns -i ${t.iface} -p udp --dport 53 -j DNAT --to-destination $dns:53 || bad dns
            t4 -t nat -A ajk_dns -i ${t.iface} -p tcp --dport 53 -j DNAT --to-destination $dns:53 || bad dns
            t6 -A ajk_fwd -i ${t.iface} -j REJECT --reject-with icmp6-no-route || t6 -A ajk_fwd -i ${t.iface} -j DROP
            t6 -A ajk_in -i ${t.iface} -p udp --dport 53 -j REJECT || t6 -A ajk_in -i ${t.iface} -p udp --dport 53 -j DROP
            t6 -A ajk_in -i ${t.iface} -p tcp --dport 53 -j REJECT || t6 -A ajk_in -i ${t.iface} -p tcp --dport 53 -j DROP
        """.trimIndent()).append('\n')
        s.append("""
            t4 -I FORWARD 1 -j ajk_fwd || bad forward
            t4 -t nat -I PREROUTING 1 -j ajk_dns || bad dns
            t4 -t nat -I POSTROUTING 1 -j ajk_nat || bad nat
            t4 -t mangle -I FORWARD 1 -j ajk_mss
            t6 -I FORWARD 1 -j ajk_fwd; t6 -I INPUT 1 -j ajk_in
        """.trimIndent()).append('\n')
        for (t in tethers) s.append("""
            ip rule add pref ${PREF + 1} iif $tun to ${t.net} lookup $TABLE || bad rule
            ip rule add pref $PREF iif ${t.iface} lookup $TABLE || bad rule
        """.trimIndent()).append('\n')
        return s.append("echo ok\n").toString()
    }

    private fun bpfOff(iface: String) =
        "tc filter show dev $iface ingress 2>/dev/null | grep -q tether && tc filter del dev $iface ingress 2>/dev/null"

    /** Cheap check, run every few seconds: takes a returned fast path off again; prints "missing" when Android removed the rules. */
    fun check(tethers: List<Tether>): String {
        require(tethers.all { valid(it) }) { "bad interface" }
        val s = StringBuilder(HEAD).append('\n')
        for (t in tethers) s.append(bpfOff(t.iface)).append('\n')
        s.append("R=\$(ip rule)\n")
        for (t in tethers) s.append("echo \"\$R\" | grep -q 'iif ${t.iface} lookup $TABLE' || echo missing\n")
        s.append("t4 -C FORWARD -j ajk_fwd && t4 -t nat -C POSTROUTING -j ajk_nat && t4 -t nat -C PREROUTING -j ajk_dns || echo missing\n")
        return s.append("true\n").toString()
    }

    /**
     * The keeper: a small loop outside the app. Some phones kill or "force stop" an app when it is cleared from recents;
     * the keeper sees that the app is gone while the VPN should be on and starts the service again. It ends by itself
     * when the VPN is disconnected (file "keep" removed), when a newer keeper runs, or when the app is uninstalled.
     */
    fun keeper(dir: String, pkg: String, service: String, action: String, user: Int, sdk: Int): String {
        val start = if (sdk >= 26) "start-foreground-service" else "startservice"
        return """
            #!/system/bin/sh
            PATH=/system/bin:/system/xbin:${'$'}PATH
            D='$dir'
            # leave the app's process group: Android kills the whole group together with the app
            for g in /acct /dev/cg2_bpf /sys/fs/cgroup /dev/memcg/apps; do
              [ -f ${'$'}g/cgroup.procs ] && echo ${'$'}${'$'} > ${'$'}g/cgroup.procs
            done 2>/dev/null
            echo ${'$'}${'$'} > "${'$'}D/keeper.pid"
            alive() {
              P=${'$'}(cat "${'$'}D/app.pid" 2>/dev/null)
              [ -n "${'$'}P" ] && [ "${'$'}(tr '\0' '\n' 2>/dev/null < /proc/${'$'}P/cmdline | head -n 1)" = "$pkg" ]
            }
            WAIT=10
            while sleep 3; do
              [ "${'$'}(cat "${'$'}D/keeper.pid" 2>/dev/null)" = ${'$'}${'$'} ] || { [ -d "${'$'}D" ] && exit 0; break; }
              [ -f "${'$'}D/keep" ] || { alive && exit 0; break; }
              if alive; then WAIT=10; continue; fi
              am $start --user $user -n $service -a $action >/dev/null 2>&1
              sleep ${'$'}WAIT
              [ ${'$'}WAIT -lt 160 ] && WAIT=${'$'}((WAIT*2))
            done
        """.trimIndent() + "\n" + clean(dir) + "\n"
    }

    /** Starts the keeper (written to [dir]/keeper.sh) so that it outlives the app and this shell. */
    fun startKeeper(dir: String) = """
        PATH=/system/bin:/system/xbin:${'$'}PATH
        if command -v setsid >/dev/null 2>&1; then setsid sh '$dir/keeper.sh' </dev/null >/dev/null 2>&1 &
        else nohup sh '$dir/keeper.sh' </dev/null >/dev/null 2>&1 &
        fi
        true
    """.trimIndent()

    /** Battery saver and background limits must not stop the VPN. Only what was not allowed before is noted, to be undone. */
    fun protect(dir: String, pkg: String) = """
        PATH=/system/bin:/system/xbin:${'$'}PATH
        dumpsys deviceidle whitelist 2>/dev/null | grep -q ',$pkg,' || { dumpsys deviceidle whitelist +$pkg && : > '$dir/idle.mine'; } >/dev/null 2>&1
        cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1
        true
    """.trimIndent()

    fun unprotect(dir: String, pkg: String) = """
        PATH=/system/bin:/system/xbin:${'$'}PATH
        [ -f '$dir/idle.mine' ] && { dumpsys deviceidle whitelist -$pkg; rm -f '$dir/idle.mine'; } >/dev/null 2>&1
        true
    """.trimIndent()
}
