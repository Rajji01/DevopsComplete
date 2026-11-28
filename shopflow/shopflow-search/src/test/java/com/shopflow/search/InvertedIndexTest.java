package com.shopflow.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;

class InvertedIndexTest {

    private InvertedIndex catalog() {
        var ix = new InvertedIndex();
        ix.index("p1", "running shoes");
        ix.index("p2", "running shoes shoes shoes");   // mentions shoes more -> higher tf
        ix.index("p3", "running");
        ix.index("p4", "hat");
        return ix;
    }

    private static List<String> ids(List<InvertedIndex.Result> rs) {
        return rs.stream().map(InvertedIndex.Result::docId).toList();
    }

    @Test
    void termFrequencyRanksAHeavierMentionHigher() {
        assertThat(ids(catalog().search("shoes"))).containsExactly("p2", "p1");  // p2 says "shoes" 3x
    }

    @Test
    void multiTermScoreSumsTfIdfAcrossQueryTerms() {
        // p2: running(1)+shoes(3) dominates; p1: running(1)+shoes(1); p3: running(1) only
        assertThat(ids(catalog().search("running shoes"))).containsExactly("p2", "p1", "p3");
        assertThat(catalog().search("hat")).singleElement()
                .extracting(InvertedIndex.Result::docId).isEqualTo("p4");
        assertThat(catalog().search("umbrella")).isEmpty();                      // unknown term
    }

    @Test
    void booleanAndIntersectsPostingsLists() {
        assertThat(catalog().searchAll("running shoes")).containsExactlyInAnyOrder("p1", "p2");
        assertThat(catalog().searchAll("running hat")).isEmpty();                // no doc has both
        assertThat(catalog().searchAll("running umbrella")).isEmpty();           // a missing term -> none
    }

    @Test
    void aTermInEveryDocumentHasZeroIdf() {
        var ix = new InvertedIndex();
        ix.index("a", "cheap sale");
        ix.index("b", "premium sale");
        assertThat(ix.docFrequency("sale")).isEqualTo(2);                        // in every doc
        // "sale" discriminates nothing: idf = log(N/df) = log(1) = 0 -> every hit scores 0
        assertThat(ix.search("sale")).isNotEmpty().allSatisfy(r -> assertThat(r.score()).isZero());
    }

    @Test
    void docFrequencyIsTracked() {
        var ix = catalog();
        assertThat(ix.documentCount()).isEqualTo(4);
        assertThat(ix.docFrequency("running")).isEqualTo(3);
        assertThat(ix.docFrequency("shoes")).isEqualTo(2);
        assertThat(ix.docFrequency("hat")).isEqualTo(1);
    }

    @Test
    void reindexingReplacesAndRemoveDeletes() {
        var ix = catalog();
        ix.index("p1", "hat");                       // p1 no longer about shoes
        assertThat(ids(ix.search("shoes"))).containsExactly("p2");   // only p2 now
        assertThat(ix.docFrequency("shoes")).isEqualTo(1);
        ix.remove("p4");
        assertThat(ix.search("hat").stream().map(InvertedIndex.Result::docId)).containsExactly("p1");
        assertThat(ix.documentCount()).isEqualTo(3);
    }

    @Test
    void rejectsNullArgs() {
        var ix = new InvertedIndex();
        assertThatThrownBy(() -> ix.index(null, "x")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ix.index("d", null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ix.search(null)).isInstanceOf(IllegalArgumentException.class);
    }
}
