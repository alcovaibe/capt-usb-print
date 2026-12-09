package com.cryonum.captusbprint.updates;

import java.net.URI;
import java.net.URISyntaxException;

/** URL authority is checked before OkHttp/browser normalization. No remote URL configuration. */
public final class UpdateUrls {
    public static final String LEGACY_MANIFEST = "https://raw.githubusercontent.com/alcovaibe/capt-usb-print/refs/heads/updates/updates/android.json";
    public static final String MANIFEST = "https://raw.githubusercontent.com/alcovaibe/capt-usb-print/refs/heads/updates/updates/android-v2.json";
    private static final String LEGACY_NAME = "0\\.1\\.0-a2\\.[1-9][0-9]{0,8}";
    private static final String SEMVER = "(?:0|[1-9][0-9]{0,8})\\.(?:0|[1-9][0-9]{0,8})\\.(?:0|[1-9][0-9]{0,8})";
    public static final String APPLICATION_ID = "com.cryonum.captusbprint";
    private UpdateUrls() {}

    private static URI parse(String value, String host) {
        if (value == null || value.length() > 300) throw new IllegalArgumentException("URL length");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c <= 32 || c >= 127 || c == '\\' || c == '%')
                throw new IllegalArgumentException("Ambiguous URL");
        }
        try {
            URI uri = new URI(value);
            if (!"https".equals(uri.getScheme()) || !host.equals(uri.getHost())
                    || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                    || uri.getRawFragment() != null || (uri.getPort() != -1 && uri.getPort() != 443)
                    || !(host.equals(uri.getRawAuthority()) || (host + ":443").equals(uri.getRawAuthority())))
                throw new IllegalArgumentException("URL authority");
            return uri;
        } catch (URISyntaxException error) {
            throw new IllegalArgumentException("Invalid URL", error);
        }
    }

    public static URI manifest(String value) {
        URI uri = parse(value, "raw.githubusercontent.com");
        if (!uri.getRawPath().matches("/alcovaibe/capt-usb-print/refs/heads/updates/updates/android(?:-v2)?\\.json")) throw new IllegalArgumentException("Manifest path");
        return uri;
    }

    public static boolean isLegacy(String name) { return name != null && name.matches(LEGACY_NAME); }
    public static boolean isSemver(String name) { return name != null && name.matches(SEMVER); }

    public static String tag(String name, int code) {
        if (isLegacy(name)) return "v0.1.0-a2-signed.build." + name.substring(name.lastIndexOf('.') + 1);
        int build = code - 1000;
        if (!isSemver(name) || build < 1 || build > 999999999)
            throw new IllegalArgumentException("Version name or build");
        return "v" + name + "+build." + build;
    }

    public static String assetName(String name, int code, String abi) {
        tag(name, code);
        if (abi != null && !abi.matches("arm64-v8a|armeabi-v7a|x86_64"))
            throw new IllegalArgumentException("ABI");
        String prefix = isLegacy(name) ? "0.1.0-a2-build-" + name.substring(name.lastIndexOf('.') + 1)
                : name + "-build-" + (code - 1000);
        return "CAPT-USB-Print-" + prefix + (abi == null ? "" : "-" + abi) + ".apk";
    }

    public static URI release(String value) {
        URI uri = parse(value, "github.com");
        if (!uri.getRawPath().matches("/alcovaibe/capt-usb-print/releases/tag/(?:v0\\.1\\.0-a2-signed\\.build\\.[1-9][0-9]{0,8}|v" + SEMVER + "\\+build\\.[1-9][0-9]{0,8})"))
            throw new IllegalArgumentException("Release path");
        return uri;
    }
}
