package qbm;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import net.minecraft.command.CommandSource;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.text.ClickEvent;
import net.minecraft.text.Style;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.WorldSavePath;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;

import static net.minecraft.server.command.CommandManager.argument;
import static net.minecraft.server.command.CommandManager.literal;

/** The /rfm commands: save, restore and remove single regions. Shares the busy state and the countdown of {@link QbCommand}. */
final class RegionCommand {
    private static final String KEPT = "previous files saved as " + RegionManager.REPLACED;

    private RegionCommand() {
    }

    static void register(CommandDispatcher<ServerCommandSource> dispatcher) {
        dispatcher.register(literal("rfm")
                .requires(QbCommand.perm("rfm"))
                .executes(ctx -> help(ctx.getSource()))
                .then(literal("save").then(coord("x").then(coord("z").then(dim()
                        .then(argument("name", StringArgumentType.word()).executes(RegionCommand::save))))))
                .then(literal("restore").then(savedName().executes(RegionCommand::restore)))
                .then(literal("remove").then(coord("x").then(coord("z").then(dim().executes(RegionCommand::remove)))))
                .then(literal("list").executes(ctx -> list(ctx.getSource())))
                .then(literal("del").then(savedName().executes(RegionCommand::del)))
                .then(literal("abort").executes(ctx -> QbCommand.abort(ctx.getSource()))));
    }

    private static RequiredArgumentBuilder<ServerCommandSource, Integer> coord(String name) {
        return argument(name, IntegerArgumentType.integer());
    }

    private static RequiredArgumentBuilder<ServerCommandSource, Integer> dim() {
        return argument("dim", IntegerArgumentType.integer(-1, 1));
    }

    private static RequiredArgumentBuilder<ServerCommandSource, String> savedName() {
        return argument("name", StringArgumentType.word()).suggests((ctx, builder) ->
                CommandSource.suggestMatching(QuickBackupMod.regions().list().keySet(), builder));
    }

    private static int num(CommandContext<ServerCommandSource> ctx, String name) {
        return IntegerArgumentType.getInteger(ctx, name);
    }

    private static Path world(MinecraftServer server) {
        return server.getSavePath(WorldSavePath.ROOT).normalize();
    }

    private static String describe(int x, int z, int dim) {
        return "region " + x + " " + z + " (dimension " + dim + ")";
    }

    private static boolean refusedWhileBusy(ServerCommandSource src) {
        if (QbCommand.idle()) return false;
        src.sendError(Text.literal("Another operation is in progress."));
        return true;
    }

    // -------------------------------------------------------------- commands

    private static int help(ServerCommandSource src) {
        String[] lines = {
                "/rfm save <x> <z> <dim> <name>  - save a region of the world",
                "/rfm restore <name>             - put a saved region back (stops the server)",
                "/rfm remove <x> <z> <dim>       - remove a region so it generates again (stops the server)",
                "/rfm list                       - list the saved regions",
                "/rfm del <name>                 - delete a saved region",
                "/rfm abort                      - cancel the countdown",
                "x z: region coordinates (block / 512, rounded down). dim: -1 Nether, 0 Overworld, 1 End",
        };
        src.sendFeedback(() -> QbCommand.prefix().append(Text.literal("Region files").formatted(Formatting.AQUA)), false);
        for (String l : lines) {
            src.sendFeedback(() -> Text.literal(l).formatted(Formatting.GRAY), false);
        }
        return 1;
    }

    private static int save(CommandContext<ServerCommandSource> ctx) {
        ServerCommandSource src = ctx.getSource();
        if (refusedWhileBusy(src)) return 0;
        MinecraftServer server = src.getServer();
        RegionManager mgr = QuickBackupMod.regions();
        int x = num(ctx, "x"), z = num(ctx, "z"), dim = num(ctx, "dim");
        String name = StringArgumentType.getString(ctx, "name");
        String creator = src.getName();
        Path world = world(server);
        QbCommand.broadcast(server, QbCommand.info("Saving " + describe(x, z, dim) + "..."));
        return QbCommand.copyWorld(server, src, () -> mgr.save(name, world, dim, x, z, creator), (info, error) -> {
            if (error != null) {
                QuickBackupMod.LOGGER.error("Region save failed", error);
                QbCommand.broadcast(server, QbCommand.err("Region save failed: " + error.getMessage()));
            } else {
                QbCommand.broadcast(server, QbCommand.ok("Region saved as " + name + " (" + QbCommand.formatSize(info.size) + ")"));
            }
        }) ? 1 : 0;
    }

    private static int restore(CommandContext<ServerCommandSource> ctx) {
        ServerCommandSource src = ctx.getSource();
        String name = StringArgumentType.getString(ctx, "name");
        RegionManager mgr = QuickBackupMod.regions();
        RegionInfo info = mgr.read(name);
        if (info == null) {
            src.sendError(Text.literal("No saved region called " + name + ". See /rfm list."));
            return 0;
        }
        if (refusedWhileBusy(src)) return 0;
        Path world = world(src.getServer());
        QbCommand.startCountdown(src.getServer(), new QbCommand.Swap("Restoring", "restore", "Restore",
                "saved region " + name + " over " + describe(info.x, info.z, info.dim), KEPT,
                () -> mgr.stage(name), staged -> mgr.swap(staged, world, info.dim, info.x, info.z)));
        return 1;
    }

    private static int remove(CommandContext<ServerCommandSource> ctx) {
        ServerCommandSource src = ctx.getSource();
        int x = num(ctx, "x"), z = num(ctx, "z"), dim = num(ctx, "dim");
        Path world = world(src.getServer());
        if (!RegionManager.exists(world, dim, x, z)) {
            src.sendError(Text.literal("The world has no saved file for " + describe(x, z, dim) + "."));
            return 0;
        }
        if (refusedWhileBusy(src)) return 0;
        RegionManager mgr = QuickBackupMod.regions();
        QbCommand.startCountdown(src.getServer(), new QbCommand.Swap("Removing", "remove", "Removal", describe(x, z, dim), KEPT,
                () -> null, staged -> mgr.swap(null, world, dim, x, z)));
        return 1;
    }

    private static int list(ServerCommandSource src) {
        Map<String, RegionInfo> saved = QuickBackupMod.regions().list();
        src.sendFeedback(() -> QbCommand.prefix().append(Text.literal(saved.isEmpty() ? "No saved regions." : "Saved regions:")
                .formatted(Formatting.AQUA)), false);
        saved.forEach((name, i) -> {
            Text row = Text.literal("  " + name + " | " + describe(i.x, i.z, i.dim) + " | " + QbCommand.formatTime(i.time)
                    + " | " + QbCommand.formatSize(i.size)).setStyle(Style.EMPTY.withColor(Formatting.WHITE)
                    .withClickEvent(new ClickEvent(ClickEvent.Action.SUGGEST_COMMAND, "/rfm restore " + name)));
            src.sendFeedback(() -> row, false);
        });
        return 1;
    }

    private static int del(CommandContext<ServerCommandSource> ctx) {
        ServerCommandSource src = ctx.getSource();
        if (refusedWhileBusy(src)) return 0; // it may be the one being restored
        String name = StringArgumentType.getString(ctx, "name");
        try {
            QuickBackupMod.regions().delete(name);
        } catch (IOException e) {
            src.sendError(Text.literal("Could not delete: " + e.getMessage()));
            return 0;
        }
        src.sendFeedback(() -> QbCommand.ok("Saved region " + name + " deleted."), true);
        return 1;
    }
}
