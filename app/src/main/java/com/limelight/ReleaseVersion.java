package com.limelight;

import java.util.regex.Pattern;

final class ReleaseVersion {
    static final String RELEASES = "https://github.com/NeoNatural/xr-3d-viewer/releases";
    private static final Pattern TAG = Pattern.compile("v[0-9]{1,8}(?:\\.[0-9]{1,8}){1,3}");

    static boolean newer(String tag, String installedName) {
        if (tag == null || installedName == null || !TAG.matcher(tag).matches()) return false;
        int prefix = installedName.lastIndexOf("-xr");
        String local = prefix >= 0 ? "v" + installedName.substring(prefix + 3) : installedName;
        if (!TAG.matcher(local).matches()) return false;
        String[] release = tag.substring(1).split("\\.");
        String[] installed = local.substring(1).split("\\.");
        for (int i = 0; i < Math.max(release.length, installed.length); i++) {
            int a = i < release.length ? Integer.parseInt(release[i]) : 0;
            int b = i < installed.length ? Integer.parseInt(installed[i]) : 0;
            if (a != b) return a > b;
        }
        return false;
    }

    static String asset(String tag) {
        return "xr-3d-viewer-" + tag + ".apk";
    }

    static String downloadUrl(String tag) {
        return RELEASES + "/download/" + tag + "/" + asset(tag);
    }
}
