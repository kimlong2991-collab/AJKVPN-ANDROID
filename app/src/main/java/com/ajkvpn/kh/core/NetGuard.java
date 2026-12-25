package com.ajkvpn.kh.core;

/**
 * Keeps the internet working while the VPN is on, whatever the phone's network does. One thread, one rule: after a change, or when
 * nothing comes back any more, the old connections are cut and the server is asked for a real answer from the internet, again and
 * again, until there is one. Before, a change cut the connections once and hoped; a second change within 3 seconds (Wi-Fi off ->
 * mobile data up -> its address arrives) was thrown away, and then only disconnecting and connecting the VPN helped.
 */
public final class NetGuard {
    /** What the guard watches and does; everything runs on its thread and may block. */
    public interface Env {
        boolean running();
        /** Bytes of app connections through the server, without DNS. */
        long up();
        long down();
        /** Connections or lookups keep failing right now. */
        boolean trouble();
        /** The phone has a network. */
        boolean online();
        /** A real answer from the internet through the server. */
        boolean check();
        /** Cut everything that was opened before, forget what was learned on the old network, open anew. */
        void reset();
        /** true: no internet for a while, working on it. false: it is back. */
        void state(boolean recovering);
        /** Still nothing after several tries although the phone is online. True = another server takes over: stop here. */
        boolean dead(int tries);
    }

    private static final long TICK = 2000;
    private static final int[] WAIT = {300, 700, 1500, 2500, 4000, 5000};
    static final long STALL_MS = 6000;
    /** A check that found everything fine: the next suspicion waits this long (a slow or dead site is not the VPN). */
    static final long CALM_MS = 20000;

    private final Env env;
    private final Object lock = new Object();
    private boolean changed, poked, stopped;
    private volatile boolean recovering;
    private Thread thread;

    public NetGuard(Env env) { this.env = env; }

    public void start() {
        Thread t = new Thread(new Runnable() { public void run() { loop(); } }, "ajk-net-guard");
        t.setDaemon(true);
        thread = t;
        t.start();
    }

    public void stop() {
        synchronized (lock) { stopped = true; lock.notifyAll(); }
    }

    /** The phone's network or address changed. Never blocks; every call counts, also in the middle of a recovery. */
    public void changed() {
        synchronized (lock) { changed = true; lock.notifyAll(); }
    }

    /** Look now (the screen was switched on): the path may have died while the phone slept. */
    public void poke() {
        synchronized (lock) { poked = true; lock.notifyAll(); }
    }

    public boolean recovering() { return recovering; }

    private static long now() { return System.nanoTime() / 1000000L; }

    private boolean live() {
        synchronized (lock) { if (stopped) return false; }
        return env.running();
    }

    private boolean takeChange() {
        synchronized (lock) { boolean c = changed; changed = false; return c; }
    }

    /** Waits up to [ms]; a change ends the wait at once. */
    private void pause(long ms, boolean pokes) {
        long end = now() + ms;
        synchronized (lock) {
            long left;
            while (!stopped && !changed && !(pokes && poked) && (left = end - now()) > 0) {
                try { lock.wait(left); } catch (InterruptedException e) { return; }
            }
        }
    }

    private void loop() {
        long lastUp = -1, lastDown = -1, since = 0, calmUntil = 0;
        while (live()) {
            pause(TICK, true);
            if (!live()) return;
            boolean poke;
            synchronized (lock) { poke = poked; poked = false; }
            try {
                if (takeChange()) {
                    if (!recover()) return;
                    lastUp = -1; since = 0; calmUntil = 0;
                    continue;
                }
                long up = env.up(), down = env.down(), t = now();
                boolean quiet = lastUp >= 0 && down == lastDown;
                if (!quiet) since = 0;
                else if (since == 0 && up > lastUp) since = t;      // something was asked and nothing has come back since
                lastUp = up;
                lastDown = down;
                boolean stalled = since != 0 && t - since >= STALL_MS;
                if (poke && t < calmUntil) poke = false;
                if (!poke && (t < calmUntil || !(stalled || env.trouble()))) continue;
                since = 0;
                if (env.online() && !env.check()) {
                    if (!recover()) return;
                    lastUp = -1;
                    calmUntil = 0;
                } else calmUntil = now() + CALM_MS;
            } catch (RuntimeException e) {
                // the session is ending under us
            }
        }
    }

    /** False = the session is over. */
    private boolean recover() {
        recovering = true;
        long t0 = now(), lastReset = now();
        boolean told = false;
        int tries = 0, offline = 0;
        try {
            env.reset();
            while (live()) {
                if (takeChange()) {
                    // several events belong to one change: wait for them a moment, then once more for all of them
                    long gap = 700 - (now() - lastReset);
                    if (gap > 0) { try { Thread.sleep(gap); } catch (InterruptedException e) { return false; } takeChange(); }
                    env.reset();
                    lastReset = now();
                    tries = 0;
                }
                if (!told && now() - t0 > 4000) { told = true; env.state(true); }
                // no network: nothing to try. Now and then anyway, the phone's own view can be wrong
                if (!env.online() && ++offline % 8 != 0) { pause(1000, false); continue; }
                if (env.check()) {
                    if (told) env.state(false);
                    return true;
                }
                if (!live()) return false;
                synchronized (lock) { if (changed) continue; }
                tries++;
                if (tries >= 3 && env.online() && env.dead(tries)) return false;
                pause(WAIT[Math.min(tries, WAIT.length) - 1], false);
                synchronized (lock) { if (changed) continue; }
                if (tries % 2 == 0) { env.reset(); lastReset = now(); }
            }
            return false;
        } finally {
            recovering = false;
        }
    }
}
