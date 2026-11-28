package com.shopflow.search;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Prefix autocomplete (typeahead) — the search-as-you-type box that suggests completions as a shopper types.
 * The companion to {@link InvertedIndex}: the inverted index answers "which products match these words?",
 * this answers "what might the shopper be about to type?". Built on a <b>trie</b> (prefix tree).
 *
 * <p><b>Why a trie.</b> Autocomplete must answer "all terms starting with {@code pre}" on every keystroke. A
 * hash map can't do prefixes; scanning every term is O(dictionary) per key. A trie stores terms by shared
 * character path, so walking to the prefix node is O(prefix length) and every completion hangs beneath it —
 * independent of how large the dictionary is.
 *
 * <pre>
 *   add "run", "running", "rug", "red":
 *        (root)
 *        ├─ r ─ u ─ n*("run") ─ n ─ i ─ n ─ g*("running")
 *        │      └─ g*("rug")
 *        └─ r ─ e ─ d*("red")
 *   complete("ru") → walk r→u, collect {run, running, rug}
 * </pre>
 *
 * <p><b>Ranking.</b> Each term carries a <b>weight</b> (popularity / search volume / sales), and
 * {@link #complete} returns the top-k by weight — because "what people usually mean" beats alphabetical order.
 * This implementation collects the completions under the prefix then selects the top-k; a production system
 * precomputes and caches the top-k <i>at each node</i> so a keystroke is O(prefix + k) with no subtree walk
 * (the standard optimisation). Re-adding a term updates its weight.
 *
 * <p>Deterministic: ties in weight break by the term string, so results are stable. Not thread-safe.
 */
public final class Autocomplete {

    private static final class Node {
        final Map<Character, Node> children = new HashMap<>();
        boolean terminal;       // a term ends here
        long weight;            // the term's weight (only meaningful when terminal)
    }

    /** A suggested completion and its weight. */
    public static final class Suggestion {
        private final String term;
        private final long weight;
        Suggestion(String term, long weight) {
            this.term = term;
            this.weight = weight;
        }
        public String term() {
            return term;
        }
        public long weight() {
            return weight;
        }
        @Override
        public String toString() {
            return term + "(" + weight + ")";
        }
    }

    private final Node root = new Node();
    private int size;

    /** Add a term with a popularity weight (re-adding updates the weight). Case-insensitive. */
    public void add(String term, long weight) {
        if (term == null || term.isEmpty()) {
            throw new IllegalArgumentException("term must be non-empty");
        }
        if (weight < 0) {
            throw new IllegalArgumentException("weight must be >= 0");
        }
        Node node = root;
        for (char c : term.toLowerCase().toCharArray()) {
            node = node.children.computeIfAbsent(c, k -> new Node());
        }
        if (!node.terminal) {
            node.terminal = true;
            size++;
        }
        node.weight = weight;
    }

    public int size() {
        return size;
    }

    /** Top-{@code k} completions of {@code prefix}, by descending weight (ties by term). */
    public List<Suggestion> complete(String prefix, int k) {
        if (prefix == null) {
            throw new IllegalArgumentException("prefix must be non-null");
        }
        if (k < 1) {
            throw new IllegalArgumentException("k must be >= 1");
        }
        Node node = root;
        for (char c : prefix.toLowerCase().toCharArray()) {
            node = node.children.get(c);
            if (node == null) {
                return List.of();        // no term has this prefix
            }
        }
        List<Suggestion> found = new ArrayList<>();
        collect(node, new StringBuilder(prefix.toLowerCase()), found);
        found.sort(Comparator.comparingLong(Suggestion::weight).reversed().thenComparing(Suggestion::term));
        return found.size() > k ? new ArrayList<>(found.subList(0, k)) : found;
    }

    private void collect(Node node, StringBuilder path, List<Suggestion> out) {
        if (node.terminal) {
            out.add(new Suggestion(path.toString(), node.weight));
        }
        for (Map.Entry<Character, Node> e : node.children.entrySet()) {
            path.append(e.getKey());
            collect(e.getValue(), path, out);
            path.deleteCharAt(path.length() - 1);
        }
    }
}
