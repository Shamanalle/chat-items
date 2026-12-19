package com.kasper.chatitems.server;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.server.permissions.Permissions;

/**
 * Who may change the server's settings (Minecraft 1.21.11 and later, which replaced permission levels
 * with permission sets): the console, game masters (operators of level 2 or more), and the singleplayer
 * host (not LAN guests).
 */
public final class AdminPermission {

    private AdminPermission() {
    }

    public static boolean isAdmin(CommandSourceStack source) {
        ServerPlayer player = source.getPlayer();
        return player == null
                || source.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER)
                || McCompat.isSingleplayerHost(source.getServer(), player);
    }

    public static boolean isAdminSuggestionSource(Object source) {
        if (source instanceof CommandSourceStack) {
            return isAdmin((CommandSourceStack) source);
        }
        if (source == null) {
            return false;
        }
        try {
            Object perms = source.getClass().getMethod("permissions").invoke(source);
            if (perms instanceof PermissionSet
                    && ((PermissionSet) perms).hasPermission(Permissions.COMMANDS_GAMEMASTER)) {
                return true;
            }
            Object serverObj = source.getClass().getMethod("server").invoke(source);
            Object entityObj = source.getClass().getMethod("entity").invoke(source);
            if (entityObj == null) {
                return serverObj instanceof MinecraftServer;
            }
            if (serverObj instanceof MinecraftServer && entityObj instanceof ServerPlayer) {
                return McCompat.isSingleplayerHost((MinecraftServer) serverObj, (ServerPlayer) entityObj);
            }
        } catch (ReflectiveOperationException ignored) {
            // Unknown suggestion context implementation
        }
        return false;
    }
}
