package org.librepods.updates;

final class ReleasePolicy {
    // Older watch builds report versions but have no browsable update screen.
    static boolean canOpenInstaller(long installed, long ready, long queued) {
        return installed >= 1008 && ready > installed && ready >= queued;
    }
    static String status(long phone, long watch, long ready) {
        String result = "Watch replied • version " + watch;
        if (ready > watch) return result + "\nUpdate " + ready + " verified. Tap Updates on your watch.";
        if (phone == watch) return result + "\nVersions match.";
        return result + (phone > watch ? "\nSend the watch update below." : "\nUpdate this phone.");
    }
    static boolean shouldTransfer(long current, long latest, long queued, boolean manual) {
        return latest >= current && (manual || (latest > current && queued != latest));
    }
    static long code(String tag) {
        if (!tag.matches("relay-[1-9][0-9]{0,9}")) return 0;
        long version = Long.parseLong(tag.substring(6));
        return version <= 2100000000L ? version : 0;
    }
    static boolean accept(long installed, long expected, long received, boolean transferToWatch) {
        return expected == received && (expected > installed || (transferToWatch && expected == installed));
    }
}
