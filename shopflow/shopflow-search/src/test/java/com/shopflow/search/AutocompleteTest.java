package com.shopflow.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;

class AutocompleteTest {

    private Autocomplete catalog() {
        var ac = new Autocomplete();
        ac.add("running", 100);
        ac.add("run", 50);
        ac.add("rug", 70);
        ac.add("red", 30);
        return ac;
    }

    private static List<String> terms(List<Autocomplete.Suggestion> s) {
        return s.stream().map(Autocomplete.Suggestion::term).toList();
    }

    @Test
    void completionsAreRankedByWeight() {
        assertThat(terms(catalog().complete("ru", 10))).containsExactly("running", "rug", "run");
        assertThat(terms(catalog().complete("r", 10))).containsExactly("running", "rug", "run", "red");
    }

    @Test
    void topKLimitsTheResults() {
        assertThat(terms(catalog().complete("ru", 2))).containsExactly("running", "rug");
        assertThat(terms(catalog().complete("r", 1))).containsExactly("running");
    }

    @Test
    void aFullWordIsAlsoAPrefixOfItself() {
        assertThat(terms(catalog().complete("run", 10))).containsExactly("running", "run");
    }

    @Test
    void unknownPrefixReturnsNothing() {
        assertThat(catalog().complete("xyz", 5)).isEmpty();
        assertThat(catalog().complete("rz", 5)).isEmpty();
    }

    @Test
    void readdingUpdatesWeightWithoutGrowingSize() {
        var ac = catalog();
        assertThat(ac.size()).isEqualTo(4);
        ac.add("run", 200);                       // now the most popular
        assertThat(ac.size()).isEqualTo(4);       // still the same term, just a new weight
        assertThat(terms(ac.complete("ru", 1))).containsExactly("run");
    }

    @Test
    void tiesBreakByTermForStableOrder() {
        var ac = new Autocomplete();
        ac.add("cat", 10);
        ac.add("cap", 10);
        assertThat(terms(ac.complete("ca", 10))).containsExactly("cap", "cat");   // equal weight -> alphabetical
    }

    @Test
    void rejectsBadArgs() {
        var ac = catalog();
        assertThatThrownBy(() -> ac.add("", 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ac.add("x", -1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ac.complete(null, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ac.complete("r", 0)).isInstanceOf(IllegalArgumentException.class);
    }
}
