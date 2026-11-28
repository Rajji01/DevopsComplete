package com.shopflow.quorum;

/**
 * Dynamo-style <b>tunable quorum</b> replication — how Cassandra, Riak and DynamoDB let you dial consistency
 * per operation. A value is replicated to {@code N} nodes; a write waits for {@code W} acknowledgements and a
 * read gathers {@code R} responses. It sits in the <i>middle</i> of the consistency spectrum this repo now
 * covers: strong single-leader consensus ({@code shopflow-raft}) on one end, always-converge eventual
 * consistency ({@code shopflow-crdt}) on the other, and tunable quorums in between.
 *
 * <p><b>The one rule: R + W &gt; N.</b> If the read quorum and the write quorum must overlap, then every read
 * is guaranteed to touch at least one replica that saw the latest acknowledged write — so it can return it
 * (pick the highest version among the R responses). Overlap happens exactly when {@code R + W > N}:
 *
 * <pre>
 *   N=3 replicas:   write hits ⟨0,1⟩ (W=2)      read hits ⟨1,2⟩ (R=2)   overlap = {1}  ✓  sees latest
 *                   write hits ⟨0,1⟩ (W=2)      read hits ⟨2⟩   (R=1)   overlap = {}   ✗  may miss it
 *                                                                        R+W = 3, not > 3
 * </pre>
 *
 * <p>Tuning the split trades latency for guarantees: {@code (N,R,W) = (3,2,2)} is Dynamo's balanced default;
 * {@code W=1} is a fast write with weak durability; {@code R=1,W=N} is fast reads / slow durable writes. A
 * separate rule, {@code W > N/2}, stops two concurrent write quorums from both succeeding. Dynamo's "sloppy
 * quorum" (first N <i>reachable</i> nodes) relaxes the overlap for availability, giving up the guarantee.
 *
 * <p><b>Read-repair.</b> When a read sees replicas at different versions, it writes the newest value back to
 * the stale replicas in the read set — so reads gradually heal divergence (Cassandra does this).
 *
 * <p>This model fixes the quorum membership deterministically — writes go to the first {@code W} replicas, a
 * read to the last {@code R} — so a prefix of size W and a suffix of size R overlap <i>iff</i> {@code W+R>N},
 * making the rule directly observable. The point is the <i>consistency semantics</i>, not a real network.
 */
public final class QuorumStore {

    private final int n;
    private final int r;
    private final int w;

    private final String[] values;   // per replica; null = never written
    private final long[] versions;   // per replica; 0 = none
    private long clock;              // global write-version counter

    /**
     * @param n total replicas
     * @param r read quorum (replicas consulted per read), 1..n
     * @param w write quorum (replicas a write is applied to), 1..n
     */
    public QuorumStore(int n, int r, int w) {
        if (n < 1) {
            throw new IllegalArgumentException("n must be >= 1");
        }
        if (r < 1 || r > n || w < 1 || w > n) {
            throw new IllegalArgumentException("r and w must be in 1..n");
        }
        this.n = n;
        this.r = r;
        this.w = w;
        this.values = new String[n];
        this.versions = new long[n];
    }

    /** True iff this configuration guarantees a read sees the latest acknowledged write (R + W &gt; N). */
    public boolean isStronglyConsistent() {
        return r + w > n;
    }

    /** Write a value to the write quorum (the first W replicas). Returns the new version. */
    public long write(String value) {
        if (value == null) {
            throw new IllegalArgumentException("value must be non-null");
        }
        long version = ++clock;
        for (int i = 0; i < w; i++) {
            values[i] = value;
            versions[i] = version;
        }
        return version;
    }

    /**
     * Read from the read quorum (the last R replicas), returning the value with the highest version seen, or
     * null if none of them has a value. Performs read-repair on stale replicas in the read set.
     */
    public String read() {
        long maxVersion = 0;
        String freshest = null;
        for (int i = n - r; i < n; i++) {
            if (versions[i] > maxVersion) {
                maxVersion = versions[i];
                freshest = values[i];
            }
        }
        if (maxVersion > 0) {
            for (int i = n - r; i < n; i++) {   // read-repair: heal stale replicas in the read set
                if (versions[i] < maxVersion) {
                    values[i] = freshest;
                    versions[i] = maxVersion;
                }
            }
        }
        return freshest;
    }

    public int n() {
        return n;
    }

    public String replicaValue(int i) {
        return values[i];
    }

    public long replicaVersion(int i) {
        return versions[i];
    }
}
