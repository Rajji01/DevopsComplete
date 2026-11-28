# shopflow-search — inverted index (TF-IDF) + autocomplete (trie)

How a product-catalog search box actually works — the data structure behind Lucene, Elasticsearch and every
web search engine: the **inverted index** with boolean retrieval and **TF-IDF** ranking, plus a **trie-backed
autocomplete** for the search-as-you-type suggestions. Pure Java, fully unit-tested.

> Plain library like `shopflow-outbox` — never boots.

---

## Why "inverted"
A document naturally maps to its words. To answer "which products mention *shoes*?" with that you'd scan every
product — O(catalog) per query. Invert it: each **term** maps to a **postings list** of the documents that
contain it (with how many times). Now a query jumps straight to the handful of relevant docs.

```
forward:  p1 → {running, shoes}            inverted:  running → {p1:1, p2:1, p3:1}
          p2 → {running, shoes×3}                     shoes   → {p1:1, p2:3}
```

## Two kinds of query
- **Boolean AND** (`searchAll`) — products containing *every* term, by **intersecting** postings lists
  (starting from the shortest list, the standard optimisation). Exact filter: "running" AND "shoes".
- **Ranked** (`search`) — products containing *any* term, ordered by relevance with **TF-IDF**:
  ```
  tf·idf = tf(term, doc) · log( N / df(term) )          score(doc) = Σ over query terms
  ```
  - **TF** (term frequency) — a product that says "shoes" three times ranks above one that says it once.
  - **IDF** (inverse document frequency) — a word in *many* products carries little signal; a word in
    *every* product (df = N) gets `log(N/N) = 0` and can't rank at all. That's why "the" or "sale" doesn't
    help a search, automatically, with no stop-word list.

```
query "running shoes":
  p2 running(1)·idf + shoes(3)·idf   = 2.37   ← most relevant
  p1 running(1)·idf + shoes(1)·idf   = 0.98
  p3 running(1)·idf                  = 0.29
```

## Production note: BM25
Real engines rank with **BM25**, a tf·idf with two fixes: term-frequency *saturation* (the 10th "shoes"
shouldn't count as much as the 2nd) and document-*length* normalisation (a long description shouldn't win just
for being long), tuned with `k≈1.75, b=0.75`. Plain tf·idf is the `k=∞, b=0` special case — same idea, this
module keeps the simple form so the mechanism is clear.

## Use it
```java
var ix = new InvertedIndex();
ix.index("sku-1", "red running shoes for men");
ix.index("sku-2", "blue running shoes");
List<InvertedIndex.Result> ranked = ix.search("running shoes");   // best match first
Set<String> both = ix.searchAll("running shoes");                 // must contain both terms
ix.index("sku-1", "red hat");                                     // re-index = replace
ix.remove("sku-2");
```

## Autocomplete (typeahead) — a trie
The search box also needs to *suggest* as the shopper types: `Autocomplete` answers "all terms starting with
`pre`" on every keystroke. A hash map can't do prefixes and scanning the dictionary is O(terms) per key; a
**trie** (prefix tree) stores terms by shared character path, so walking to the prefix node is O(prefix) and
every completion hangs beneath it — independent of dictionary size.

```
add run, running, rug, red:          complete("ru") → walk r→u, collect {run, running, rug}
   r ─ u ─ n*(run) ─ n…g*(running)   ranked by weight (popularity), top-k returned
        └─ g*(rug)
   r ─ e ─ d*(red)
```
Each term carries a **weight** (popularity / sales / search volume) and `complete(prefix, k)` returns the
top-k by weight — "what people usually mean" beats alphabetical. This version collects the completions then
takes top-k; production precomputes the **top-k at each node** so a keystroke is O(prefix + k) with no subtree
walk.
```java
var ac = new Autocomplete();
ac.add("running shoes", 1200);   // weight = how often it's searched/bought
ac.add("running socks", 300);
ac.complete("run", 5);           // [running shoes(1200), running socks(300), …]
```

## Where it fits in shopflow
It's the product-search feature of an e-commerce catalog (`inventory`/catalog data) — the thing a shopper
types into. It also connects to the storage modules: a search index is itself stored as immutable **segments
that are merged** (`shopflow-lsm`'s compaction is Lucene's segment merge), and postings lists are kept sorted
for fast intersection (`shopflow-skiplist`). The ranking math (TF-IDF/BM25) is the same relevance scoring an
interviewer means by "how would you build search?".

## Tests
`InvertedIndexTest`: term frequency ranks a heavier mention higher (`shoes` → p2 before p1); multi-term score
sums tf·idf across terms (p2 > p1 > p3) and an unknown term returns nothing; boolean AND intersects postings
(and a missing term yields no match); a term in **every** document has **zero idf**; document frequency and
count are tracked; re-indexing replaces a document and `remove` deletes it; null args rejected. Mirrored by a
standalone JDK-17 harness (exact TF-IDF scores verified).
`AutocompleteTest`: completions ranked by weight; top-k limiting; a full word is a prefix of itself; unknown
prefix returns nothing; re-adding updates weight without growing size; ties break by term for stable order;
bad args rejected. Also harness-verified.
