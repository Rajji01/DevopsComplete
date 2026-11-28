package com.shopflow.mvcc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class MvccStoreTest {

    @Test
    void aTransactionReadsAConsistentSnapshotAsOfItsStart() {
        var db = new MvccStore<String, String>();
        var setup = db.begin();
        setup.put("x", "1");
        assertThat(setup.commit()).isTrue();

        var reader = db.begin();                 // snapshot includes x=1
        assertThat(reader.get("x")).contains("1");

        var writer = db.begin();                 // commits x=2 AFTER reader started
        writer.put("x", "2");
        assertThat(writer.commit()).isTrue();

        assertThat(reader.get("x")).contains("1"); // reader still sees its snapshot, not x=2
        assertThat(db.begin().get("x")).contains("2"); // a fresh transaction sees the new value
    }

    @Test
    void readYourOwnUncommittedWrites() {
        var db = new MvccStore<String, String>();
        var tx = db.begin();
        tx.put("k", "v");
        assertThat(tx.get("k")).contains("v");   // sees its own buffered write
        var other = db.begin();
        assertThat(other.get("k")).isEmpty();    // but nobody else does until commit
    }

    @Test
    void firstCommitterWins_concurrentWriteToTheSameKeyAborts() {
        var db = new MvccStore<String, String>();
        var seed = db.begin();
        seed.put("x", "0");
        seed.commit();

        var t1 = db.begin();                     // both start from the same snapshot
        var t2 = db.begin();
        t1.put("x", "1");
        t2.put("x", "2");
        assertThat(t1.commit()).isTrue();        // first committer wins
        assertThat(t2.commit()).isFalse();       // x changed since t2 started -> abort (lost update prevented)
        assertThat(db.begin().get("x")).contains("1");
    }

    @Test
    void concurrentWritesToDifferentKeysBothCommit() {
        var db = new MvccStore<String, String>();
        var t1 = db.begin();
        var t2 = db.begin();
        t1.put("a", "1");
        t2.put("b", "2");
        assertThat(t1.commit()).isTrue();
        assertThat(t2.commit()).isTrue();        // disjoint write-sets -> no conflict
        var r = db.begin();
        assertThat(r.get("a")).contains("1");
        assertThat(r.get("b")).contains("2");
    }

    @Test
    void snapshotIsolationPermitsWriteSkew() {
        // Invariant: at least one of {onCallA, onCallB} must stay "on". Two transactions each read both,
        // see the other is on, and take themselves off — writing DISJOINT keys. SI lets both commit, so the
        // invariant is violated: a state no serial order could produce. This is write skew.
        var db = new MvccStore<String, Boolean>();
        var seed = db.begin();
        seed.put("onCallA", true);
        seed.put("onCallB", true);
        seed.commit();

        var ta = db.begin();
        var tb = db.begin();
        boolean aSafe = ta.get("onCallB").orElse(false);  // A sees B is on -> safe to go off
        boolean bSafe = tb.get("onCallA").orElse(false);  // B sees A is on -> safe to go off
        assertThat(aSafe).isTrue();
        assertThat(bSafe).isTrue();
        ta.put("onCallA", false);
        tb.put("onCallB", false);
        assertThat(ta.commit()).isTrue();         // disjoint write-sets...
        assertThat(tb.commit()).isTrue();         // ...so first-committer-wins does NOT catch it

        var check = db.begin();
        assertThat(check.get("onCallA")).contains(false);
        assertThat(check.get("onCallB")).contains(false);  // invariant broken -> SI is not serializable
    }

    @Test
    void deleteIsASnapshotTombstone_andRollbackDiscards() {
        var db = new MvccStore<String, String>();
        var t1 = db.begin();
        t1.put("k", "v");
        t1.commit();

        var old = db.begin();                     // snapshot sees k=v
        var del = db.begin();
        del.delete("k");
        del.commit();
        assertThat(db.begin().get("k")).isEmpty();   // deleted for new transactions
        assertThat(old.get("k")).contains("v");      // old snapshot still sees it

        var rb = db.begin();
        rb.put("k", "zzz");
        rb.rollback();
        assertThat(db.begin().get("k")).isEmpty();   // rollback discarded the write
        assertThatThrownBy(() -> rb.get("k")).isInstanceOf(IllegalStateException.class);
    }
}
