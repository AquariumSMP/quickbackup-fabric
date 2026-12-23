package qbm;

import java.util.List;

/** Contents of info.json inside each saved region. */
public class RegionInfo {
    /** Creation time in epoch seconds. */
    public long time = 0;
    /** -1 = Nether, 0 = Overworld, 1 = End. */
    public int dim = 0;
    public int x = 0;
    public int z = 0;
    /** Size in bytes, checked before restoring. */
    public long size = 0;
    /** {@link TreeHash} of the files, checked before restoring. null = made before 1.2.0. */
    public String hash = null;
    /** Who saved it. */
    public String creator = "";
    /** Only for a swap: the world folder and the region files it had before, to roll back after a crash. */
    public String world = null;
    public List<String> files = null;
}
