package org.librepods.updates;

final class ReleasePolicy {
    static long code(String tag) {
        if (!tag.matches("relay-[1-9][0-9]{0,9}")) return 0;
        long version = Long.parseLong(tag.substring(6));
        return version <= 2100000000L ? version : 0;
    }
    static boolean accept(long installed, long expected, long received, boolean transferToWatch) {
        return expected == received && (expected > installed || (transferToWatch && expected == installed));
    }
}
