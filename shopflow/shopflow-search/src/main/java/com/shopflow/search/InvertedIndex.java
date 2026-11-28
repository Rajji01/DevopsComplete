package com.shopflow.search;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A full-text search index — the data structure behind product-catalog search, Lucene, Elasticsearch and
 * every web search engine: the <b>inverted index</b>, plus boolean retrieval and TF-IDF ranking.
 *
 * <p><b>Why "inverted".</b> A document maps to its words (the natural, "forward" direction). To answer "which
 * documents contain <i>shoes</i>?" you'd scan every document — O(corpus) per query. An inverted index flips
 * it: each <b>term</b> maps to a <b>postings list</b> of the documents that contain it (with the term
 * frequency). Now a query jumps straight to the few relevant documents.
 *
 * <pre>
 *   forward:  d1 → {running, shoes}        inverted:  running → {d1:1, d2:1, d3:1}
 *             d2 → {running, shoes, shoes}            shoes   → {d1:1, d2:3}
 * </pre>
 *
 * <p><b>Boolean retrieval.</b> {@link #searchAll} returns documents containing <i>all</i> query terms by
 * intersecting their postings lists (start from the shortest list — the classic optimisation).
 *
 * <p><b>Ranked retrieval (TF-IDF).</b> {@link #search} returns documents containing <i>any</i> term, ordered
 * by relevance. A term's weight in a document is
 * <pre>
 *   tf·idf = tf(term, doc) · log( N / df(term) )
 * </pre>
 * <b>TF</b> (term frequency) rewards a document that uses the word a lot; <b>IDF</b> (inverse document
 * frequency) discounts words that are common across the whole corpus — a word in <i>every</i> document
 * (df = N) gets idf = log(1) = 0 and can't discriminate (this is why "the" doesn't help a search). A
 * document's score is the sum of tf·idf over the query terms. Production engines use <b>BM25</b>, a tf·idf
 * with term-frequency saturation and document-length normalisation (k≈1.75, b=0.75); plain tf·idf is the
 * k=∞, b=0 special case.
 *
 * <p>Tokenisation here is deliberately simple (lowercase, split on non-alphanumerics) so behaviour is
 * deterministic; real engines add stemming, stop-words and synonyms. Not thread-safe.
 */
public final class InvertedIndex {

    /** A ranked search hit. */
    public static final class Result {
        private final String docId;
        private final double score;
        Result(String docId, double score) {
            this.docId = docId;
            this.score = score;
        }
        public String docId() {
            return docId;
        }
        public double score() {
            return score;
        }
        @Override
        public String toString() {
            return docId + "=" + String.format("%.4f", score);
        }
    }

    // term -> (docId -> term frequency in that doc)
    private final Map<String, Map<String, Integer>> postings = new HashMap<>();
    // docId -> its set of terms, so a re-index can cleanly remove the old entries
    private final Map<String, Set<String>> docTerms = new HashMap<>();

    /** Add or replace a document. Re-indexing the same id overwrites its previous terms. */
    public void index(String docId, String text) {
        if (docId == null || text == null) {
            throw new IllegalArgumentException("docId and text must be non-null");
        }
        remove(docId);                              // replace semantics
        Map<String, Integer> tf = new HashMap<>();
        for (String tok : tokenize(text)) {
            tf.merge(tok, 1, Integer::sum);
        }
        if (tf.isEmpty()) {
            return;
        }
        docTerms.put(docId, new HashSet<>(tf.keySet()));
        for (Map.Entry<String, Integer> e : tf.entrySet()) {
            postings.computeIfAbsent(e.getKey(), t -> new HashMap<>()).put(docId, e.getValue());
        }
    }

    /** Remove a document from the index (no-op if absent). */
    public void remove(String docId) {
        Set<String> terms = docTerms.remove(docId);
        if (terms == null) {
            return;
        }
        for (String term : terms) {
            Map<String, Integer> p = postings.get(term);
            if (p != null) {
                p.remove(docId);
                if (p.isEmpty()) {
                    postings.remove(term);
                }
            }
        }
    }

    public int documentCount() {
        return docTerms.size();
    }

    /** How many documents contain {@code term} (its document frequency). */
    public int docFrequency(String term) {
        Map<String, Integer> p = postings.get(term.toLowerCase());
        return p == null ? 0 : p.size();
    }

    /** Ranked retrieval: documents containing ANY query term, ordered by descending TF-IDF (ties by docId). */
    public List<Result> search(String query) {
        if (query == null) {
            throw new IllegalArgumentException("query must be non-null");
        }
        List<String> terms = tokenize(query);
        Map<String, Double> scores = new HashMap<>();
        int n = documentCount();
        for (String term : terms) {
            Map<String, Integer> p = postings.get(term);
            if (p == null || p.isEmpty()) {
                continue;
            }
            double idf = Math.log((double) n / p.size());   // 0 when the term is in every document
            for (Map.Entry<String, Integer> post : p.entrySet()) {
                scores.merge(post.getKey(), post.getValue() * idf, Double::sum);
            }
        }
        List<Result> results = new ArrayList<>();
        for (Map.Entry<String, Double> e : scores.entrySet()) {
            results.add(new Result(e.getKey(), e.getValue()));
        }
        results.sort(Comparator.comparingDouble(Result::score).reversed().thenComparing(Result::docId));
        return results;
    }

    /** Boolean AND: documents containing EVERY query term, via postings-list intersection. */
    public Set<String> searchAll(String query) {
        if (query == null) {
            throw new IllegalArgumentException("query must be non-null");
        }
        List<String> terms = tokenize(query);
        if (terms.isEmpty()) {
            return Set.of();
        }
        // intersect, cheapest-first: start from the term with the shortest postings list
        List<Map<String, Integer>> lists = new ArrayList<>();
        for (String term : terms) {
            Map<String, Integer> p = postings.get(term);
            if (p == null) {
                return Set.of();                    // a missing term -> no document can match
            }
            lists.add(p);
        }
        lists.sort(Comparator.comparingInt(Map::size));
        Set<String> result = new LinkedHashSet<>(lists.get(0).keySet());
        for (int i = 1; i < lists.size(); i++) {
            result.retainAll(lists.get(i).keySet());
            if (result.isEmpty()) {
                break;
            }
        }
        return result;
    }

    // --- internals ---------------------------------------------------------

    private static List<String> tokenize(String text) {
        List<String> out = new ArrayList<>();
        for (String tok : text.toLowerCase().split("[^a-z0-9]+")) {
            if (!tok.isEmpty()) {
                out.add(tok);
            }
        }
        return out;
    }
}
