package com.fruscio.launcher;

final class Versions {
    /** Compares the numeric part of two versions ("v1.2.0-alpha-3" counts as 1.2.0). */
    static boolean isNewer(String remote, String installed) {
        String[] a = numbers(remote);
        String[] b = numbers(installed);
        for (int i = 0; i < Math.max(a.length, b.length); i++) {
            int x = i < a.length ? Integer.parseInt(a[i]) : 0;
            int y = i < b.length ? Integer.parseInt(b[i]) : 0;
            if (x != y) return x > y;
        }
        return false;
    }

    /**
     * Whether a release should be downloaded. installedTag guards against a tag that does not match
     * its versionName (it would reinstall forever); skipTag is a release Android refused.
     */
    static boolean wanted(String tag, String installed, String installedTag, String skipTag) {
        if (installed == null) return true;
        return isNewer(tag, installed) && !tag.equals(installedTag) && !tag.equals(skipTag);
    }

    private static String[] numbers(String version) {
        return version.replaceFirst("^v", "").split("-", 2)[0].split("\\.");
    }
}
