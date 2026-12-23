package qbm;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.util.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;

public class QuickBackupMod implements ModInitializer {
    public static final Logger LOGGER = LoggerFactory.getLogger("Worldkeep");

    private static volatile Config config;
    private static volatile BackupManager manager;
    private static volatile RegionManager regions;

    public static Config config() {
        return config;
    }

    public static BackupManager manager() {
        return manager;
    }

    public static RegionManager regions() {
        return regions;
    }

    /** (Re)loads config/QuickBackupM.json. */
    public static void reload() throws IOException {
        FabricLoader loader = FabricLoader.getInstance();
        Config cfg = Config.load(loader.getConfigDir().resolve("QuickBackupM.json"));
        config = cfg;
        manager = new BackupManager(cfg, loader.getGameDir());
        regions = new RegionManager(loader.getGameDir().resolve(cfg.backup_path).normalize());
        var extra = manager.orphanSlots();
        if (!extra.isEmpty()) {
            LOGGER.warn("Backups in slots {} are above max_slots={}: ignored but not deleted. Raise the limit to use them, "
                    + "or delete their folders under {} to free disk space.", extra, cfg.slotCount(), cfg.backup_path);
        }
    }

    @Override
    public void onInitialize() {
        // The vanilla console thread (started later, in setupServer) reads System.in: give it a view we can retire on an
        // inplace restart so old readers never compete for the same bytes (see ConsoleInput).
        System.setIn(ConsoleInput.rotate());
        try {
            reload();
        } catch (IOException | RuntimeException e) {
            // Defaults would silently drop the schedule, backup_path (crash recovery needs it) and permissions.
            throw new IllegalStateException("Could not load config/QuickBackupM.json: fix or delete it", e);
        }

        // Before the world loads (we run from Main.main): clean up and roll back after a killed restore.
        try {
            boolean interrupted = manager.swapInterrupted();
            manager.recoverFromCrash();
            if (interrupted) {
                LOGGER.error("A restore was interrupted between its renames: rolled back, the previous world is in place. "
                        + "Run /qb back again if you still want it.");
            }
        } catch (IOException | RuntimeException e) {
            LOGGER.error("Crash recovery failed", e);
            if (!manager.worldPresent()) {
                // Starting now would make vanilla generate a fresh world; the old one is in qb_multi/overwrite.
                throw new IllegalStateException("No world and an interrupted restore could not be rolled back: see qb_multi/overwrite", e);
            }
        }

        try {
            if (regions.recoverFromCrash()) {
                LOGGER.error("A region restore or removal was interrupted: rolled back, the previous files are in place. "
                        + "Run it again if you still want it.");
            }
        } catch (IOException | RuntimeException e) {
            // Starting now would make vanilla generate new terrain where the region is missing.
            throw new IllegalStateException("An interrupted region restore could not be rolled back: see "
                    + config.backup_path + "/regions/_swap", e);
        }

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            QbCommand.register(dispatcher);
            RegionCommand.register(dispatcher);
        });
        ServerLifecycleEvents.SERVER_STARTED.register(QbCommand::armSchedule);
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            QbCommand.awaitBackup(server);
            QbCommand.cancelSchedule();
        });
        // After every other mod's handler: one that saves here must still write to the old world.
        Identifier last = new Identifier("worldkeep", "last");
        ServerLifecycleEvents.SERVER_STOPPED.addPhaseOrdering(Event.DEFAULT_PHASE, last);
        ServerLifecycleEvents.SERVER_STOPPED.register(last, QbCommand::onServerStopped);
    }
}
