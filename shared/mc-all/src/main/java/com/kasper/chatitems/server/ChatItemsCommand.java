package com.kasper.chatitems.server;

import com.kasper.chatitems.AdminCommands;
import com.kasper.chatitems.Jv;
import com.kasper.chatitems.Reply;
import com.kasper.chatitems.ServerText;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;

import java.lang.reflect.Proxy;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;

/**
 * {@code /chatitems} on a Fabric, Forge or NeoForge server. Any player can run
 * {@code /chatitems view <id>} (triggered by clicking {@code [inv]} or {@code [ender]} in chat),
 * {@code /chatitems status}, or {@code /chatitems help}; changing settings requires admin permission.
 */
public final class ChatItemsCommand {

    private ChatItemsCommand() {
    }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal(AdminCommands.NAME)
                .executes(ctx -> run(ctx, ""))
                .then(Commands.argument("args", greedyStringArgument())
                        .suggests(suggestionProvider())
                        .executes(ctx -> run(ctx, StringArgumentType.getString(ctx, "args")))));
    }

    @SuppressWarnings("unchecked")
    private static ArgumentType<String> greedyStringArgument() {
        // Minecraft 26.4+ wraps Brigadier arguments in SerializableArgument via StringArgument.
        try {
            Class<?> stringArg = Class.forName("net.minecraft.commands.arguments.StringArgument");
            return (ArgumentType<String>) stringArg.getMethod("greedyString").invoke(null);
        } catch (ClassNotFoundException ignored) {
            return StringArgumentType.greedyString();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Failed to create greedyString command argument", e);
        }
    }

    @SuppressWarnings("unchecked")
    private static SuggestionProvider<CommandSourceStack> suggestionProvider() {
        // Minecraft 26.4+ requires custom suggestion providers to wrap CustomSuggestion (sealed;
        // ServerOnlyCustomSuggestion is its non-sealed functional subinterface).
        try {
            Class<?> customClass = Class.forName("net.minecraft.commands.suggestions.CustomSuggestion");
            Class<?> serverOnlyClass = Class.forName("net.minecraft.commands.suggestions.ServerOnlyCustomSuggestion");
            Class<?> askServerClass = Class.forName("net.minecraft.commands.suggestions.AskServer");
            Class<?> wrapperClass = Class.forName("net.minecraft.commands.suggestions.CustomSuggestion$BrigadierWrapper");
            final Object askServer = askServerClass.getField("INSTANCE").get(null);
            Object proxy = Proxy.newProxyInstance(
                    serverOnlyClass.getClassLoader(),
                    new Class<?>[]{serverOnlyClass},
                    (instance, method, args) -> {
                        String name = method.getName();
                        if ("generate".equals(name)) {
                            CommandContext<?> ctx = (CommandContext<?>) args[args.length - 2];
                            SuggestionsBuilder builder = (SuggestionsBuilder) args[args.length - 1];
                            return suggestAny(ctx, builder);
                        }
                        if ("serializable".equals(name)) {
                            return askServer;
                        }
                        if ("equals".equals(name)) {
                            return instance == args[0];
                        }
                        if ("hashCode".equals(name)) {
                            return System.identityHashCode(instance);
                        }
                        if ("toString".equals(name)) {
                            return "ChatItemsCustomSuggestion";
                        }
                        throw new UnsupportedOperationException("Unexpected CustomSuggestion method: " + name);
                    });
            return (SuggestionProvider<CommandSourceStack>) wrapperClass.getConstructor(customClass).newInstance(proxy);
        } catch (ClassNotFoundException ignored) {
            return ChatItemsCommand::suggestAny;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Failed to create command suggestion provider", e);
        }
    }

    private static int run(CommandContext<CommandSourceStack> ctx, String args) {
        CommandSourceStack source = ctx.getSource();
        String trimmed = args == null ? "" : args.trim();
        String[] parts = Jv.isBlank(trimmed) ? new String[0] : trimmed.split("\\s+");
        if (parts.length >= 2 && parts[0].equalsIgnoreCase("view")) {
            ServerPlayer player = McCompat.player(source);
            if (player == null) {
                return 0;
            }
            if (parts.length >= 3) {
                int depth = parts.length - 2;
                if (depth > ChatItemsServer.MAX_CONTAINER_DEPTH) {
                    return 0;
                }
                int[] path = new int[depth];
                try {
                    for (int i = 0; i < depth; i++) {
                        path[i] = Integer.parseInt(parts[i + 2]);
                    }
                    return ChatItemsServer.openContainerPath(player, parts[1], path) ? 1 : 0;
                } catch (NumberFormatException ignored) {
                    return 0;
                }
            }
            return ChatItemsServer.openSnapshot(player, parts[1]) ? 1 : 0;
        }
        String sub = parts.length == 0 ? "status" : parts[0].toLowerCase(Locale.ROOT);
        boolean readOnlySub = sub.equals("status") || sub.equals("help");
        if (!readOnlySub && !AdminPermission.isAdmin(source)) {
            String lang = ChatItemsServer.languageOf(McCompat.player(source));
            Component denied = McCompat.literal(ServerText.translate(lang, "chatitems.permission.denied"))
                    .withStyle(ChatFormatting.RED);
            McCompat.sendCommandLine(source, denied);
            return 0;
        }
        Reply reply = AdminCommands.execute(trimmed, context(source));
        boolean interactive = McCompat.player(source) != null;
        for (Reply.Line line : reply.lines()) {
            ChatFormatting lineColor = color(line.kind());
            String suggested = interactive ? AdminCommands.suggestedCommand(line.text()) : null;
            Component text = suggested != null
                    ? McCompat.literal(line.text()).withStyle(style -> style
                            .withColor(lineColor)
                            .withClickEvent(McCompat.clickSuggestCommand(suggested)))
                    : McCompat.literal(line.text()).withStyle(lineColor);
            McCompat.sendCommandLine(source, text);
        }
        return reply.refused() ? 0 : 1;
    }

    private static CompletableFuture<Suggestions> suggestAny(
            CommandContext<?> ctx, SuggestionsBuilder builder) {
        String typed = builder.getRemaining();
        SuggestionsBuilder word = builder.createOffset(builder.getStart() + typed.lastIndexOf(' ') + 1);
        boolean isAdmin = AdminPermission.isAdminSuggestionSource(ctx.getSource());
        for (String s : AdminCommands.suggestions(typed, isAdmin)) {
            word.suggest(s);
        }
        return word.buildFuture();
    }

    private static AdminCommands.Context context(CommandSourceStack source) {
        String language = ChatItemsServer.languageOf(McCompat.player(source));
        int active = ChatItemsServer.cache().activeCount(System.currentTimeMillis());
        return new AdminCommands.Context() {
            @Override
            public String language() {
                return language;
            }

            @Override
            public int activeSnapshots() {
                return active;
            }
        };
    }

    private static ChatFormatting color(Reply.Kind kind) {
        switch (kind) {
            case TITLE:
                return ChatFormatting.GOLD;
            case DONE:
                return ChatFormatting.GREEN;
            case ERROR:
                return ChatFormatting.RED;
            case HINT:
                return ChatFormatting.GRAY;
            default:
                return ChatFormatting.WHITE;
        }
    }
}
