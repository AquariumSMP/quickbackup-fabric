package qbm;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.datafixers.util.Pair;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.entity.boss.CommandBossBar;
import net.minecraft.nbt.NbtOps;
import net.minecraft.network.ClientConnection;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.registry.RegistryOps;
import net.minecraft.scoreboard.Scoreboard;
import net.minecraft.scoreboard.ScoreboardObjective;
import net.minecraft.scoreboard.Team;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.dedicated.MinecraftDedicatedServer;
import net.minecraft.text.ClickEvent;
import net.minecraft.text.HoverEvent;
import net.minecraft.text.MutableText;
import net.minecraft.text.Style;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.Util;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.path.SymlinkValidationException;
import net.minecraft.world.SaveProperties;
import net.minecraft.world.dimension.DimensionOptionsRegistryHolder;
import net.minecraft.world.level.storage.LevelStorage;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Predicate;

import static net.minecraft.server.command.CommandManager.argument;
import static net.minecraft.server.command.CommandManager.literal;

/**
 * The /qb commands. State is touched from the main server thread; during shutdown a backup's completion callback
 * runs inline on the IO thread (server.execute() runs inline once the server is stopped), see awaitBackup.
 */
public final class QbCommand {
    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final long CONFIRM_WINDOW_MS = 60_000;
    private static final int COUNTDOWN_SECONDS = 10;

    private static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "Worldkeep-IO");
        t.setDaemon(true);
        return t;
    });
    private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "Worldkeep-Timer");
        t.setDaemon(true);
        return t;
    });

    private static boolean busy = false;
    private static int pendingSlot = -1;
    private static long pendingExpiresAt = 0;
    private static ScheduledFuture<?> countdown = null;
    /** The swap of the running countdown; kept until the server has stopped. */
    private static Swap swap = null;
    private static int secondsLeft = 0;
    private static boolean stopping = false;
    private static ScheduledFuture<?> schedule = null;
    // Last backup or region save (the whole chain, including its callback), waited for by awaitBackup at SERVER_STOPPING.
    private static CompletableFuture<?> backup = null;
    // Staging started when the countdown ended, consumed by swapFiles.
    private static final AtomicReference<CompletableFuture<Path>> staging = new AtomicReference<>();
    private static boolean restartInPlace = false;

    /**
     * World files to replace once the server is down. Used by /qb confirm, /rfm restore and /rfm remove, which only
     * differ in the wording and in these two steps.
     */
    record Swap(String doing, String verb, String noun, String what, String kept, Stage stage, Apply apply) {
        /** Runs while the server is stopping: returns a temp dir (deleted afterwards), or null if none is needed. */
        interface Stage {
            Path run() throws IOException;
        }

        /** Runs once the server has fully stopped. Must leave the world as it was if it throws. */
        interface Apply {
            void run(Path staged) throws IOException;
        }

        String name() {
            return noun + " of " + what;
        }
    }

    private QbCommand() {
    }

    // --------------------------------------------------------------- registration

    static Predicate<ServerCommandSource> perm(String key) {
        return src -> src.hasPermissionLevel(QuickBackupMod.config().permission(key));
    }

    public static void register(CommandDispatcher<ServerCommandSource> dispatcher) {
        dispatcher.register(literal("qb")
                .requires(perm("list"))
                .executes(ctx -> help(ctx.getSource()))
                .then(literal("make")
                        .requires(perm("make"))
                        .executes(ctx -> make(ctx.getSource(), ""))
                        .then(argument("comment", StringArgumentType.greedyString())
                                .executes(ctx -> make(ctx.getSource(), StringArgumentType.getString(ctx, "comment")))))
                .then(literal("upload")
                        .requires(perm("upload"))
                        .executes(ctx -> upload(ctx.getSource().getServer(), ctx.getSource(), 1))
                        .then(argument("slot", IntegerArgumentType.integer(1))
                                .executes(ctx -> upload(ctx.getSource().getServer(), ctx.getSource(),
                                        IntegerArgumentType.getInteger(ctx, "slot")))))
                .then(literal("back")
                        .requires(perm("back"))
                        .executes(ctx -> back(ctx.getSource(), 1))
                        .then(argument("slot", IntegerArgumentType.integer(1))
                                .executes(ctx -> back(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "slot")))))
                .then(literal("del")
                        .requires(perm("del"))
                        .executes(ctx -> del(ctx.getSource(), 1))
                        .then(argument("slot", IntegerArgumentType.integer(1))
                                .executes(ctx -> del(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "slot")))))
                .then(literal("rename")
                        .requires(perm("rename"))
                        .then(argument("slot", IntegerArgumentType.integer(1))
                                .then(argument("comment", StringArgumentType.greedyString())
                                        .executes(ctx -> rename(ctx.getSource(),
                                                IntegerArgumentType.getInteger(ctx, "slot"),
                                                StringArgumentType.getString(ctx, "comment"))))))
                .then(literal("confirm").requires(perm("confirm")).executes(ctx -> confirm(ctx.getSource())))
                .then(literal("abort").requires(perm("abort")).executes(ctx -> abort(ctx.getSource())))
                .then(literal("list").requires(perm("list")).executes(ctx -> list(ctx.getSource())))
                .then(literal("reload").requires(perm("reload")).executes(ctx -> reload(ctx.getSource()))));
    }

    // -------------------------------------------------------------- messages

    static MutableText prefix() {
        return Text.literal("[Worldkeep] ").formatted(Formatting.GOLD);
    }

    static MutableText info(String s) {
        return prefix().append(Text.literal(s).formatted(Formatting.YELLOW));
    }

    static Text ok(String s) {
        return prefix().append(Text.literal(s).formatted(Formatting.GREEN));
    }

    static Text err(String s) {
        return prefix().append(Text.literal(s).formatted(Formatting.RED));
    }

    static void broadcast(MinecraftServer server, Text t) {
        server.getPlayerManager().broadcast(t, false);
    }

    private static boolean validSlot(ServerCommandSource src, int slot) {
        int n = QuickBackupMod.manager().slotCount();
        if (slot < 1 || slot > n) {
            src.sendError(Text.literal("Invalid slot: must be between 1 and " + n));
            return false;
        }
        return true;
    }

    static String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        String[] units = {"KB", "MB", "GB", "TB"};
        double v = bytes;
        int i = -1;
        while (v >= 1024 && i < units.length - 1) {
            v /= 1024;
            i++;
        }
        return String.format(Locale.ROOT, "%.2f %s", v, units[i]);
    }

    static String formatTime(long epochSeconds) {
        if (epochSeconds <= 0) return "unknown date";
        return DATE_FMT.format(Instant.ofEpochSecond(epochSeconds).atZone(ZoneId.systemDefault()));
    }

    /** Runs a vanilla command as the console. false if it failed (e.g. save-off when already off). */
    private static boolean run(MinecraftServer server, String command) {
        try {
            server.getCommandManager().getDispatcher().execute(command, server.getCommandSource());
            return true;
        } catch (CommandSyntaxException e) {
            return false;
        } catch (RuntimeException e) {
            // For example a mod that crashes while saving: report a failure, or save-off and busy would stay set.
            QuickBackupMod.LOGGER.error("Command {} failed", command, e);
            return false;
        }
    }

    // -------------------------------------------------------------- commands

    private static int help(ServerCommandSource src) {
        String[] lines = {
                "/qb make [comment]     - create a backup in slot 1 (the others shift)",
                "/qb back [slot]        - restore a slot (asks for /qb confirm)",
                "/qb confirm / abort    - confirm or cancel the restore",
                "/qb del [slot]         - delete a slot",
                "/qb rename <slot> <comment>",
                "/qb list               - list the slots",
                "/qb upload [slot]      - upload slot to Cloudflare R2",
                "/qb reload             - reload the configuration",
        };
        src.sendFeedback(() -> prefix().append(Text.literal("Backups").formatted(Formatting.AQUA)), false);
        for (String l : lines) {
            src.sendFeedback(() -> Text.literal(l).formatted(Formatting.GRAY), false);
        }
        return 1;
    }

    /** Replies to the command source, or just logs when there is none (scheduler / auto upload). */
    private static void fail(@Nullable ServerCommandSource src, String msg) {
        if (src != null) {
            src.sendError(Text.literal(msg));
        } else {
            QuickBackupMod.LOGGER.warn(msg);
        }
    }

    /** Drops the pending restore (its slot number may now mean another backup) and tells players if it was still valid. */
    private static void cancelPending(MinecraftServer server, String why) {
        if (pendingSlot < 0) return;
        if (System.currentTimeMillis() <= pendingExpiresAt) {
            broadcast(server, info("Pending restore of slot " + pendingSlot + " cancelled because " + why
                    + ". Check /qb list and run /qb back again."));
        }
        pendingSlot = -1;
    }

    static boolean idle() {
        return !busy && countdown == null && !stopping;
    }

    private static int make(ServerCommandSource src, String comment) {
        return make(src.getServer(), src, comment, src.getName());
    }

    /** src is null for scheduled backups. */
    static int make(MinecraftServer server, @Nullable ServerCommandSource src, String comment, String creator) {
        if (!idle()) {
            fail(src, "Another operation is in progress.");
            return 0;
        }
        BackupManager mgr = QuickBackupMod.manager();
        broadcast(server, info("Creating backup..."));
        long start = System.currentTimeMillis();
        boolean started = copyWorld(server, src, () -> mgr.makeBackup(comment, creator), (result, error) -> {
            if (error != null) {
                QuickBackupMod.LOGGER.error("Backup failed", error);
                broadcast(server, err("Backup failed: " + error.getMessage()));
            } else {
                double secs = (System.currentTimeMillis() - start) / 1000.0;
                broadcast(server, ok(String.format(Locale.ROOT, "Backup created in slot 1 (%s, %.1f s)",
                        formatSize(result.size), secs)));
                boolean active = server.isRunning() && !server.isStopped();
                if (src != null && active) {
                    armSchedule(server); // manual backup restarts the schedule countdown; not during shutdown
                }
                if (QuickBackupMod.config().r2.auto_upload) {
                    if (active) {
                        upload(server, null, 1);
                    } else {
                        // IO is a daemon thread: JVM exit would kill the upload and leave a temp zip behind.
                        QuickBackupMod.LOGGER.warn("Automatic R2 upload skipped: the server is stopping; run /qb upload 1 after restart");
                    }
                }
            }
        });
        if (!started) return 0;
        cancelPending(server, "a new backup was started"); // the rotation shifts slot numbers
        return 1;
    }

    /**
     * Same as the MCDR plugins: save-off + save-all flush, copy (on IO), save-on. {@code done} runs on the server thread
     * with the result or the error. Returns false, after telling src, if the world could not be saved.
     */
    static <T> boolean copyWorld(MinecraftServer server, @Nullable ServerCommandSource src, Callable<T> copy,
                                 BiConsumer<T, Throwable> done) {
        busy = true;
        boolean disabledByUs = run(server, "save-off");
        if (!run(server, "save-all flush")) {
            if (disabledByUs) run(server, "save-on");
            busy = false;
            fail(src, "Could not save the world before the backup.");
            return false;
        }
        backup = CompletableFuture.supplyAsync(() -> {
            try {
                return copy.call();
            } catch (Exception e) {
                throw new CompletionException(e);
            }
        }, IO).whenComplete((result, error) -> server.execute(() -> {
            if (disabledByUs) run(server, "save-on");
            busy = false;
            done.accept(result, error instanceof CompletionException && error.getCause() != null ? error.getCause() : error);
        }));
        return true;
    }

    /** src is null for the automatic upload after a backup. */
    static int upload(MinecraftServer server, @Nullable ServerCommandSource src, int slot) {
        if (src != null && !validSlot(src, slot)) return 0;
        if (!idle()) {
            fail(src, "Another operation is in progress.");
            return 0;
        }
        BackupManager mgr = QuickBackupMod.manager();
        if (mgr.readInfo(slot) == null) {
            fail(src, "Slot " + slot + " is empty.");
            return 0;
        }
        Config.R2 r2 = QuickBackupMod.config().r2;
        if (!r2.configured()) {
            fail(src, "R2 is not configured (config r2.*)");
            return 0;
        }
        busy = true;
        broadcast(server, info("Uploading slot " + slot + " to R2..."));

        long start = System.currentTimeMillis();
        CompletableFuture.supplyAsync(() -> {
            try {
                Path f = mgr.zipForUpload(slot);
                try {
                    new R2Uploader(r2.endpoint_url, r2.access_key_id, r2.secret_access_key)
                            .put(r2.bucket_name, r2.key_prefix + r2.object_name, f);
                    return Files.size(f);
                } finally {
                    if (!f.startsWith(mgr.slotDir(slot))) Files.deleteIfExists(f);
                }
            } catch (IOException | InterruptedException e) {
                throw new CompletionException(e);
            }
        }, IO).whenComplete((size, error) -> server.execute(() -> {
            busy = false;
            if (error != null) {
                Throwable cause = (error instanceof CompletionException && error.getCause() != null) ? error.getCause() : error;
                // Only the message is logged: never the config or request headers (secrets).
                String why = cause.getMessage() != null ? cause.getMessage() : cause.toString();
                QuickBackupMod.LOGGER.error("R2 upload failed: {}", why);
                broadcast(server, err("R2 upload failed: " + why));
            } else {
                double secs = (System.currentTimeMillis() - start) / 1000.0;
                broadcast(server, ok(String.format(Locale.ROOT, "Uploaded slot %d to R2 (%s, %.1f s)",
                        slot, formatSize(size), secs)));
            }
        }));
        return 1;
    }

    // ------------------------------------------------------------- scheduler

    /** (Re)arms the scheduled backup from the current config. Call on server start and on /qb reload. */
    static void armSchedule(MinecraftServer server) {
        cancelSchedule();
        Config cfg = QuickBackupMod.config();
        if (!cfg.schedule_enabled) return;
        long m = cfg.schedule_interval_minutes;
        // ponytail: fixed interval; cron expressions if ever needed.
        schedule = TIMER.scheduleAtFixedRate(() -> server.execute(() -> scheduledMake(server)), m, m, TimeUnit.MINUTES);
        QuickBackupMod.LOGGER.info("Scheduled backups every {} min", m);
    }

    /** SERVER_STOPPING: finish the copy before vanilla writes the world, without preventing the final save. */
    static void awaitBackup(MinecraftServer server) {
        if (backup == null || backup.isDone()) return; // its result was already reported
        QuickBackupMod.LOGGER.info("Waiting for the backup to finish before shutdown");
        while (true) {
            try {
                // whenComplete's future covers an inline callback but does not wait for a queued one to run.
                backup.get(1, TimeUnit.SECONDS);
                return;
            } catch (TimeoutException e) {
                // After a crash running stays true, so the watchdog still checks this during the wait.
                server.timeReference = Util.getMeasuringTimeMs();
            } catch (InterruptedException e) {
                // Keep waiting and leave the flag cleared: if set, FileChannel I/O in vanilla's final save would fail.
                QuickBackupMod.LOGGER.warn("Interrupted while waiting for the backup; still waiting");
            } catch (ExecutionException | RuntimeException e) {
                QuickBackupMod.LOGGER.warn("Backup did not finish cleanly during shutdown; continuing with the world save", e);
                return;
            }
        }
    }

    static void cancelSchedule() {
        if (schedule != null) {
            schedule.cancel(false);
            schedule = null;
        }
    }

    private static void scheduledMake(MinecraftServer server) {
        if (!idle()) {
            QuickBackupMod.LOGGER.info("Scheduled backup skipped: another operation is in progress");
            return;
        }
        make(server, null, "Scheduled backup", "Scheduler");
    }

    private static int back(ServerCommandSource src, int slot) {
        if (!validSlot(src, slot)) return 0;
        if (!idle()) {
            src.sendError(Text.literal("Another operation is in progress."));
            return 0;
        }
        SlotInfo si = QuickBackupMod.manager().readInfo(slot);
        if (si == null) {
            src.sendError(Text.literal("Slot " + slot + " is empty."));
            return 0;
        }
        pendingSlot = slot;
        pendingExpiresAt = System.currentTimeMillis() + CONFIRM_WINDOW_MS;

        MutableText msg = info("You are about to restore slot " + slot + " (" + formatTime(si.time)
                + (si.comment.isEmpty() ? "" : ", " + si.comment)
                + (QuickBackupMod.config().inplace()
                ? "). The server will stop, restore and come back by itself. "
                : "). The server will stop, restore and exit (an external restarter must start it again). "));
        msg.append(Text.literal("[Confirm]").setStyle(Style.EMPTY.withColor(Formatting.GREEN)
                .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/qb confirm"))
                .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, Text.literal("Start the restore")))));
        msg.append(Text.literal(" "));
        msg.append(Text.literal("[Cancel]").setStyle(Style.EMPTY.withColor(Formatting.RED)
                .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/qb abort"))
                .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, Text.literal("Cancel the restore")))));
        src.sendFeedback(() -> msg, true);
        return 1;
    }

    private static int confirm(ServerCommandSource src) {
        if (pendingSlot < 0 || System.currentTimeMillis() > pendingExpiresAt) {
            pendingSlot = -1;
            src.sendError(Text.literal("No restore is waiting for confirmation. Use /qb back first."));
            return 0;
        }
        if (!idle()) {
            src.sendError(Text.literal("Another operation is in progress."));
            return 0;
        }
        int slot = pendingSlot;
        pendingSlot = -1;
        if (QuickBackupMod.manager().readInfo(slot) == null) {
            src.sendError(Text.literal("Slot " + slot + " no longer exists."));
            return 0;
        }

        BackupManager mgr = QuickBackupMod.manager();
        startCountdown(src.getServer(), new Swap("Restoring", "restore", "Restore", "slot " + slot,
                "previous world in qb_multi/overwrite", () -> mgr.stage(slot), staged -> mgr.swapIn(staged, slot)));
        return 1;
    }

    /** Counts down, stops the server and swaps the files. Call only when idle(). */
    static void startCountdown(MinecraftServer server, Swap what) {
        swap = what;
        secondsLeft = COUNTDOWN_SECONDS;
        countdown = TIMER.scheduleAtFixedRate(() -> server.execute(() -> tick(server)), 0, 1, TimeUnit.SECONDS);
    }

    private static void tick(MinecraftServer server) {
        if (countdown == null || stopping) {
            return;
        }
        // After `stop`, server.execute() runs inline on TIMER, so the countdown keeps ticking: never restore then.
        if (!server.isRunning() || server.isStopped()) {
            countdown.cancel(false);
            countdown = null;
            QuickBackupMod.LOGGER.warn("{} cancelled: the server is stopping", swap.name());
            return;
        }
        if (secondsLeft <= 0) {
            stopping = true;
            countdown.cancel(false);
            cancelSchedule();
            Swap job = swap;
            restartInPlace = QuickBackupMod.config().inplace();
            broadcast(server, info("Stopping the server to " + job.verb() + " " + job.what() + "; " + (restartInPlace
                    ? "it will come back by itself..." : "an external restarter must start it again...")));
            // Staging overlaps the shutdown; onServerStopped waits for it and swaps.
            staging.set(CompletableFuture.supplyAsync(() -> {
                try {
                    return job.stage().run();
                } catch (IOException e) {
                    throw new CompletionException(e);
                }
            }, IO));
            if (!restartInPlace) {
                // SERVER_STOPPED is not fired if the final save crashes: swap anyway, the world may be broken.
                Thread serverThread = Thread.currentThread();
                Thread t = new Thread(() -> {
                    try {
                        serverThread.join();
                    } catch (InterruptedException e) {
                        return;
                    }
                    swapFiles();
                }, "Worldkeep-Restore");
                t.setDaemon(false);
                t.start();
            }
            server.stop(false);
            return;
        }
        MutableText msg = info(swap.doing() + " " + swap.what() + " in " + secondsLeft + " s... ");
        msg.append(Text.literal("[Abort]").setStyle(Style.EMPTY.withColor(Formatting.RED)
                .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/qb abort"))
                .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, Text.literal("Cancel it")))));
        QuickBackupMod.LOGGER.debug("countdown json: {}", Text.Serializer.toJson(msg));
        broadcast(server, msg);
        secondsLeft--;
    }

    /** Waits for the staging and swaps the files, once. Call only when the server has saved and closed the world. */
    private static boolean swapFiles() {
        CompletableFuture<Path> stage = staging.getAndSet(null);
        if (stage == null) {
            return false;
        }
        Swap job = swap;
        Path staged = null;
        try {
            staged = stage.join();
            job.apply().run(staged);
            QuickBackupMod.LOGGER.info("{} complete; {}", job.name(), job.kept());
        } catch (IOException | RuntimeException e) {
            QuickBackupMod.LOGGER.error(job.name() + " failed (original world kept or rolled back)", e);
        } finally {
            deleteStaged(staged);
        }
        return true;
    }

    private static void deleteStaged(@Nullable Path staged) {
        if (staged == null) return;
        try {
            BackupManager.deleteRecursively(staged);
        } catch (IOException e) {
            QuickBackupMod.LOGGER.warn("Could not delete {}: {}", staged, e.getMessage());
        }
    }

    /**
     * SERVER_STOPPED handler (server thread, nested inside shutdown()). Swaps the files here, not after the thread ends,
     * because some mods (C2ME) call System.exit as soon as the server is done. In inplace mode it then starts this same
     * MinecraftServer again, with the old world if anything failed.
     */
    static void onServerStopped(MinecraftServer server) {
        if (!swapFiles() || !restartInPlace) {
            return;
        }
        busy = false;
        stopping = false;
        countdown = null;
        pendingSlot = -1;
        if (!Files.isDirectory(server.session.getDirectory(WorldSavePath.ROOT)) || QuickBackupMod.regions().swapInterrupted()) {
            // Never start without the world or a region: vanilla would generate new terrain there.
            QuickBackupMod.LOGGER.error("The world is missing or incomplete after the restore; NOT restarting. "
                    + "The old files should be in qb_multi/overwrite or qb_multi/regions/_swap");
            return;
        }
        try {
            rerun(server);
        } catch (Throwable t) {
            QuickBackupMod.LOGGER.error("Could not restart the server in place", t);
        }
    }

    /**
     * Starts the stopped server again. runServer() redoes setupServer() (properties, network bind, world load), but
     * the objects that were closed or consumed by the first run must be replaced first.
     * ponytail: runServer() nests inside the previous shutdown(), so the stack grows a few frames per restore.
     */
    private static void rerun(MinecraftServer server) throws IOException, SymlinkValidationException {
        // shutdown() closed the session (lock invalid: the next save would throw) and saveHandler derives from it.
        Path root = server.session.getDirectory(WorldSavePath.ROOT).toAbsolutePath().normalize().getParent();
        LevelStorage.Session session = LevelStorage.create(root).createSession(server.session.getDirectoryName());
        server.session = session;
        server.saveHandler = session.createSaveHandler();

        // level.dat (time, weather, gamerules, spawn, border, boss events, scheduled events...) was loaded once at boot
        // and would overwrite the restored one on the next save: read it again.
        Pair<SaveProperties, DimensionOptionsRegistryHolder.DimensionsConfig> fresh = session.readLevelProperties(
                RegistryOps.of(NbtOps.INSTANCE, server.getRegistryManager()), server.saveProperties.getDataConfiguration(),
                server.getRegistryManager().get(RegistryKeys.DIMENSION), server.getRegistryManager().getRegistryLifecycle());
        if (fresh != null) {
            server.saveProperties = fresh.getFirst();
        } else {
            QuickBackupMod.LOGGER.warn("Could not re-read level.dat; the in-memory level data (time, weather...) is the old one");
        }

        // setupServer() loads scoreboard.dat / boss events into these long-lived objects; existing names would throw.
        Scoreboard sb = server.getScoreboard();
        for (ScoreboardObjective o : new ArrayList<>(sb.getObjectives())) sb.removeObjective(o);
        for (Team t : new ArrayList<>(sb.getTeams())) sb.removeTeam(t);
        for (CommandBossBar b : new ArrayList<>(server.getBossBarManager().getAll())) server.getBossBarManager().remove(b);

        // setupServer() starts another "Server console handler" while the old one is still blocked in readLine().
        // Readers competing for fd 0 lose and mangle input, so the new thread gets a fresh view of stdin and the old
        // view sees EOF (see ConsoleInput). ponytail: one idle daemon watchdog thread is left behind per restore.
        System.setIn(ConsoleInput.rotate());
        resetCarpetFixes();
        // Vanilla stops these in exit(), which has not run: they would keep their ports, and the JVM alive after /stop.
        if (server instanceof MinecraftDedicatedServer dedicated) {
            if (dedicated.rconServer != null) dedicated.rconServer.stop();
            if (dedicated.queryResponseHandler != null) dedicated.queryResponseHandler.stop();
        }
        // The old players' connections are still listed: the first tick would save their pre-restore data over the
        // restored playerdata/, or hang ticking a still open one in the closed world.
        List<ClientConnection> connections = server.getNetworkIo().getConnections();
        for (ClientConnection c : List.copyOf(connections)) {
            c.disconnect(Text.translatable("multiplayer.disconnect.server_shutdown"));
        }
        connections.clear();
        server.getNetworkIo().active = true;
        server.timeReference = Util.getMeasuringTimeMs(); // stale value + the old watchdog thread = false "tick took too long"
        // As in a new server. Carpet's mobcap display crashes if the first tick is a multiple of 20 and a bot is online.
        server.ticks = 0;
        server.stopped = false;
        server.running = true;
        server.runServer();
    }

    /**
     * carpet-fixes never clears this flag, so on a second start it applies its onlineMode default (true) over
     * server.properties, and nobody can log in to an offline-mode server (for example behind a proxy).
     */
    private static void resetCarpetFixes() {
        if (!FabricLoader.getInstance().isModLoaded("carpet-fixes")) return;
        try {
            Class.forName("carpetfixes.CarpetFixesServer").getField("areWorldsLoaded").setBoolean(null, false);
        } catch (ReflectiveOperationException | LinkageError e) {
            QuickBackupMod.LOGGER.warn("Could not reset carpet-fixes: online-mode may be wrong until a full restart ({})", e.toString());
        }
    }

    static int abort(ServerCommandSource src) {
        MinecraftServer server = src.getServer();
        if (stopping) {
            src.sendError(Text.literal("Too late: the server is already stopping."));
            return 0;
        }
        if (countdown != null) {
            countdown.cancel(false);
            countdown = null;
            broadcast(server, ok(swap.noun() + " cancelled."));
            return 1;
        }
        if (pendingSlot >= 0) {
            pendingSlot = -1;
            broadcast(server, ok("Restore cancelled."));
            return 1;
        }
        src.sendError(Text.literal("Nothing to cancel."));
        return 0;
    }

    private static int del(ServerCommandSource src, int slot) {
        if (!validSlot(src, slot)) return 0;
        BackupManager mgr = QuickBackupMod.manager();
        if (mgr.readInfo(slot) == null) {
            src.sendError(Text.literal("Slot " + slot + " is empty."));
            return 0;
        }
        if (!idle()) {
            src.sendError(Text.literal("Another operation is in progress."));
            return 0;
        }
        try {
            mgr.delete(slot);
        } catch (IOException e) {
            QuickBackupMod.LOGGER.error("Could not delete slot " + slot, e);
            src.sendError(Text.literal("Could not delete: " + e.getMessage()));
            return 0;
        }
        src.sendFeedback(() -> ok("Slot " + slot + " deleted."), true);
        return 1;
    }

    private static int rename(ServerCommandSource src, int slot, String comment) {
        if (!validSlot(src, slot)) return 0;
        // rename and makeBackup share the manager's lock: without this the main thread would wait out the whole copy.
        if (!idle()) {
            src.sendError(Text.literal("Another operation is in progress."));
            return 0;
        }
        try {
            QuickBackupMod.manager().rename(slot, comment);
        } catch (IOException e) {
            src.sendError(Text.literal("Could not rename: " + e.getMessage()));
            return 0;
        }
        src.sendFeedback(() -> ok("Slot " + slot + " renamed."), true);
        return 1;
    }

    private static int list(ServerCommandSource src) {
        BackupManager mgr = QuickBackupMod.manager();
        src.sendFeedback(() -> prefix().append(Text.literal("Backups:").formatted(Formatting.AQUA)), false);
        for (int i = 1; i <= mgr.slotCount(); i++) {
            SlotInfo si = mgr.readInfo(i);
            if (si == null) {
                Text empty = Text.literal("  [" + i + "] empty").formatted(Formatting.DARK_GRAY);
                src.sendFeedback(() -> empty, false);
                continue;
            }
            String line = "  [" + i + "] " + formatTime(si.time) + " | " + formatSize(si.size) + " | " + si.format
                    + (si.comment.isEmpty() ? "" : " | " + si.comment);
            Text row = Text.literal(line).setStyle(Style.EMPTY.withColor(Formatting.WHITE)
                    .withClickEvent(new ClickEvent(ClickEvent.Action.SUGGEST_COMMAND, "/qb back " + i)));
            src.sendFeedback(() -> row, false);
        }
        var extra = mgr.orphanSlots();
        if (!extra.isEmpty()) {
            src.sendFeedback(() -> Text.literal("  Slots " + extra + " are above max_slots: ignored, not deleted.")
                    .formatted(Formatting.YELLOW), false);
        }
        return 1;
    }

    private static int reload(ServerCommandSource src) {
        // Not during the countdown: tick() reads the manager (backup_path) when it ends.
        if (!idle()) {
            src.sendError(Text.literal("Another operation is in progress."));
            return 0;
        }
        try {
            QuickBackupMod.reload();
        } catch (IOException | RuntimeException e) {
            src.sendError(Text.literal("Error reloading the configuration: " + e.getMessage()));
            return 0;
        }
        cancelPending(src.getServer(), "the configuration was reloaded");
        armSchedule(src.getServer());
        src.sendFeedback(() -> ok("Configuration reloaded."), true);
        return 1;
    }
}
