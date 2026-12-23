package qbm;

/** Contents of info.json inside each slot. */
public class SlotInfo {
    /** Creation time in epoch seconds. 0 = unknown. */
    public long time = 0;
    public String comment = "";
    /** "plain" or "zip". Each slot remembers its format, so they can be mixed. */
    public String format = "plain";
    /** Size in bytes (0 = legacy/unknown, skips restore verification). */
    public long size = 0;
    /** {@link TreeHash} of the files, checked before restoring. null = made before 1.2.0. */
    public String hash = null;
    /** Who created it (player, "Server" or "Scheduler"). */
    public String creator = "";
}
