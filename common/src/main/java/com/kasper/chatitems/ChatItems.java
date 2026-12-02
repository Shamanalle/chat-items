package com.kasper.chatitems;

import java.nio.file.Path;

/**
 * Shared server-side state and constants for Chat Items across Fabric, Forge, NeoForge, and Paper/Folia/Spigot.
 */
public final class ChatItems {

    public static final String MOD_ID = "chatitems";
    public static final String MOD_NAME = "Chat Items";
    public static final String VIEW_COMMAND_PREFIX = "/chatitems view ";

    public static final boolean DEFAULT_ENABLED = true;
    public static final boolean DEFAULT_ALLOW_ITEM = true;
    public static final boolean DEFAULT_ALLOW_INV = true;
    public static final boolean DEFAULT_ALLOW_ENDER = true;

    public static final int DEFAULT_MAX_TOKENS = 3;
    public static final int MIN_MAX_TOKENS = 1;
    public static final int MAX_MAX_TOKENS = 16;

    public static final int DEFAULT_COOLDOWN_SECONDS = 3;
    public static final int MIN_COOLDOWN_SECONDS = 0;
    public static final int MAX_COOLDOWN_SECONDS = 300;

    public static final int DEFAULT_SNAPSHOT_TTL_SECONDS = 300;
    public static final int MIN_SNAPSHOT_TTL_SECONDS = 10;
    public static final int MAX_SNAPSHOT_TTL_SECONDS = 3600;

    public static final int DEFAULT_MAX_SNAPSHOTS = 512;
    public static final int MIN_MAX_SNAPSHOTS = 16;
    public static final int MAX_MAX_SNAPSHOTS = 4096;

    private static volatile ServerSettings settings = new ServerSettings(null);
    private static volatile String platform = "server";
    private static final CooldownTracker COOLDOWNS = new CooldownTracker();

    private ChatItems() {
    }

    /**
     * Initializes the server-side settings file and platform label.
     */
    public static void init(Path configFile, String platformName) {
        if (!Jv.isBlank(platformName)) {
            platform = platformName;
        }
        ServerSettings s = new ServerSettings(configFile);
        s.load();
        settings = s;
        COOLDOWNS.clearAll();
    }

    public static void useSettings(ServerSettings s) {
        if (s != null) {
            settings = s;
        }
    }

    public static ServerSettings settings() {
        return settings;
    }

    public static String platform() {
        return platform;
    }

    public static CooldownTracker cooldowns() {
        return COOLDOWNS;
    }

    /**
     * Formats the stack count suffix inside a bracketed item tag: empty for single items,
     * {@code " ×64"} for stacks of 2 or more.
     */
    public static String countSuffix(int count) {
        return count > 1 ? " \u00d7" + count : "";
    }

    /**
     * Converts a registry identifier, translation key, or enum constant (such as
     * {@code "minecraft:diamond_sword"}, {@code "item.minecraft.diamond_sword"}, or
     * {@code "DIAMOND_SWORD"}) into a clean Title-Case fallback label ({@code "Diamond Sword"}).
     * Returns {@code "Item"} if {@code rawId} is null, blank, or refers to {@code air}.
     */
    public static String humanizeId(String rawId) {
        if (Jv.isBlank(rawId)) {
            return "Item";
        }
        String s = rawId.trim();
        int colon = s.lastIndexOf(':');
        if (colon >= 0) {
            s = s.substring(colon + 1);
        }
        int slash = s.lastIndexOf('/');
        if (slash >= 0) {
            s = s.substring(slash + 1);
        }
        int dot = s.lastIndexOf('.');
        if (dot >= 0) {
            s = s.substring(dot + 1);
        }
        s = s.trim();
        if (s.isEmpty() || s.equalsIgnoreCase("air")) {
            return "Item";
        }
        StringBuilder out = new StringBuilder(s.length());
        boolean startOfWord = true;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '_' || c == '-' || Character.isWhitespace(c)) {
                if (out.length() > 0 && out.charAt(out.length() - 1) != ' ') {
                    out.append(' ');
                }
                startOfWord = true;
            } else if (startOfWord) {
                out.append(Character.toUpperCase(c));
                startOfWord = false;
            } else {
                out.append(Character.toLowerCase(c));
            }
        }
        int end = out.length();
        while (end > 0 && out.charAt(end - 1) == ' ') {
            end--;
        }
        return end == 0 ? "Item" : out.substring(0, end);
    }
}
