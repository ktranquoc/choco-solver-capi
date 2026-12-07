package croacq.cover;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Immutable, pre-computed data of a {@link PropDNFCover} constraint: a vocabulary of {@link MonotoneLiteral}s over
 * {@code m} examples, and two non-negative integer weights per example (its weight among the positive examples and
 * among the negative examples).
 *
 * <p>With unit weights, an example is either positive ({@code w+ = 1, w- = 0}) or negative ({@code w+ = 0, w- = 1}).
 * Weights allow exact duplicate merging ({@link #mergeDuplicates()}), including duplicates with conflicting
 * labels, and integer dual weights for column-generation pricing.
 *
 * <p>For each literal {@code j} and each parameter value {@code v < top_j} the cover
 * {@code {e : t_j(e) <= v}} is stored as a bitset; {@code v = top_j} is the full set and is not stored.
 * Weighted counts use bit-slices: {@code w(S) = Σ_b 2^b · |S ∩ W_b|} where {@code W_b} holds the examples whose
 * weight has bit {@code b} set, so unit weights cost a single popcount.
 *
 * <p><b>Bags (multiple-instance positives).</b> Positive weight can also come from <em>bags</em>: a bag is a set of
 * at least two examples with a weight, and it counts as covered as soon as one of its examples is covered (an object
 * described by several rows, e.g. a candidate constraint of GenCon with several symbolic readings of its numbers,
 * of which one is enough). The positive weight of a set is then
 * {@code w⁺(S) = Σ_e w⁺_e·[e ∈ S] + Σ_b w_b·[S ∩ b ≠ ∅]}; it is still monotone in {@code S}, which is all the
 * kernel/envelope reasoning of {@link PropDNFCover} needs. Bags are built with {@link #withBags(int[])}; the
 * negative weights stay per example.
 */
public final class CoverData {

    private final MonotoneLiteral[] lits;
    private final int m;
    private final int nWords;
    private final long[][][] covers;
    private final long[] all;
    private final int[] wPos;
    private final int[] wNeg;
    private final long[][] posSlices;
    private final long[][] negSlices;
    private final int totalPos;
    private final int totalNeg;
    /** Bags: {@code bags[b]} = its examples (sorted, at least two), {@code wBag[b] > 0} its weight. */
    private final int[][] bags;
    private final int[] wBag;
    /** Examples that belong to some bag. */
    private final long[] bagExamples;

    private CoverData(MonotoneLiteral[] lits, int m, int[] wPos, int[] wNeg) {
        this(lits, m, wPos, wNeg, new int[0][], new int[0]);
    }

    private CoverData(MonotoneLiteral[] lits, int m, int[] wPos, int[] wNeg, int[][] bags, int[] wBag) {
        this.lits = lits.clone();
        this.m = m;
        this.nWords = Bits.words(m);
        this.all = Bits.full(m);
        this.wPos = wPos.clone();
        this.wNeg = wNeg.clone();
        this.bags = new int[bags.length][];
        this.wBag = wBag.clone();
        this.bagExamples = new long[nWords];
        long tp = 0;
        long tn = 0;
        for (int e = 0; e < m; e++) {
            if (wPos[e] < 0 || wNeg[e] < 0) {
                throw new IllegalArgumentException("negative weight for example " + e);
            }
            tp += wPos[e];
            tn += wNeg[e];
        }
        for (int b = 0; b < bags.length; b++) {
            int[] members = bags[b].clone();
            Arrays.sort(members);
            if (members.length < 2 || wBag[b] <= 0) {
                throw new IllegalArgumentException("a bag needs two examples and a positive weight: bag " + b);
            }
            for (int i = 0; i < members.length; i++) {
                if (members[i] < 0 || members[i] >= m || i > 0 && members[i] == members[i - 1]) {
                    throw new IllegalArgumentException("bag " + b + " has an invalid or repeated example");
                }
                Bits.set(bagExamples, members[i]);
            }
            this.bags[b] = members;
            tp += wBag[b];
        }
        if (tp > Integer.MAX_VALUE / 4 || tn > Integer.MAX_VALUE / 4) {
            throw new IllegalArgumentException("total weight too large for integer count variables");
        }
        this.totalPos = (int) tp;
        this.totalNeg = (int) tn;
        this.posSlices = slices(wPos, m);
        this.negSlices = slices(wNeg, m);
        this.covers = new long[lits.length][][];
        for (int j = 0; j < lits.length; j++) {
            MonotoneLiteral l = lits[j];
            if (l.size() != m) {
                throw new IllegalArgumentException("literal " + l.name() + " has " + l.size() + " examples, expected " + m);
            }
            long[][] c = new long[l.top()][nWords];
            for (int e = 0; e < m; e++) {
                int t = l.entry(e);
                if (t < l.top()) {
                    Bits.set(c[t], e);
                }
            }
            for (int v = 1; v < l.top(); v++) {
                Bits.or(c[v], c[v - 1]);
            }
            covers[j] = c;
        }
    }

    /** Data with explicit weights ({@code wPos[e]}, {@code wNeg[e]} ≥ 0). */
    public static CoverData of(MonotoneLiteral[] lits, int[] wPos, int[] wNeg) {
        if (wPos.length != wNeg.length) {
            throw new IllegalArgumentException("weight vectors of different lengths");
        }
        return new CoverData(lits, wPos.length, wPos, wNeg);
    }

    /**
     * Data with explicit weights and bags: {@code bags[b]} lists the examples of bag {@code b} (at least two) and
     * {@code wBag[b] > 0} is its weight.
     */
    public static CoverData of(MonotoneLiteral[] lits, int[] wPos, int[] wNeg, int[][] bags, int[] wBag) {
        if (wPos.length != wNeg.length || bags.length != wBag.length) {
            throw new IllegalArgumentException("weight vectors of different lengths");
        }
        return new CoverData(lits, wPos.length, wPos, wNeg, bags, wBag);
    }

    /** Data with unit weights: example {@code e} is positive iff {@code positive[e]}. */
    public static CoverData ofLabels(MonotoneLiteral[] lits, boolean[] positive) {
        int[] p = new int[positive.length];
        int[] n = new int[positive.length];
        for (int e = 0; e < positive.length; e++) {
            if (positive[e]) {
                p[e] = 1;
            } else {
                n[e] = 1;
            }
        }
        return new CoverData(lits, positive.length, p, n);
    }

    private static long[][] slices(int[] w, int m) {
        int max = 0;
        for (int x : w) {
            max = Math.max(max, x);
        }
        int nb = 32 - Integer.numberOfLeadingZeros(max);
        long[][] s = new long[nb][Bits.words(m)];
        for (int e = 0; e < m; e++) {
            for (int b = 0; b < nb; b++) {
                if ((w[e] >>> b & 1) != 0) {
                    Bits.set(s[b], e);
                }
            }
        }
        return s;
    }

    /**
     * The same data where the positive examples ({@code w⁺_e > 0}) with the same {@code bag[e] ≥ 0} form a bag
     * ({@code bag[e] < 0}: none; examples without positive weight are left alone): a group of two or more examples
     * becomes one bag whose weight is their common positive weight (they must all have the same) and their own
     * positive weights become 0; a group of one example stays an ordinary example. Negative weights are unchanged.
     * Only for data without bags.
     */
    public CoverData withBags(int[] bag) {
        if (bag.length != m) {
            throw new IllegalArgumentException(bag.length + " bag ids for " + m + " examples");
        }
        if (bags.length > 0) {
            throw new IllegalStateException("the data already has bags");
        }
        Map<Integer, List<Integer>> groups = new java.util.TreeMap<>();
        for (int e = 0; e < m; e++) {
            if (bag[e] >= 0 && wPos[e] > 0) {
                groups.computeIfAbsent(bag[e], key -> new ArrayList<>()).add(e);
            }
        }
        int[] p = wPos.clone();
        List<int[]> nb = new ArrayList<>();
        List<Integer> nw = new ArrayList<>();
        for (List<Integer> g : groups.values()) {
            if (g.size() < 2) {
                continue;
            }
            int w = wPos[g.get(0)];
            for (int e : g) {
                if (wPos[e] != w) {
                    throw new IllegalArgumentException("the examples of a bag need the same positive weight: " + g);
                }
                p[e] = 0;
            }
            nb.add(g.stream().mapToInt(Integer::intValue).toArray());
            nw.add(w);
        }
        return new CoverData(lits, m, p, wNeg, nb.toArray(new int[0][]),
                nw.stream().mapToInt(Integer::intValue).toArray());
    }

    /**
     * Merges examples with identical entry vectors into one example whose weights are the sums of the merged
     * ones, and bags with the same examples into one bag (a bag left with one example becomes positive weight of
     * that example). Every cover count of every assignment is unchanged, so {@code DNFCover} has the same
     * solutions.
     */
    public CoverData mergeDuplicates() {
        Map<Key, Integer> index = new HashMap<>();
        List<int[]> rows = new ArrayList<>();
        List<int[]> weights = new ArrayList<>();
        int[] newIndex = new int[m];
        for (int e = 0; e < m; e++) {
            int[] row = new int[lits.length];
            for (int j = 0; j < lits.length; j++) {
                row[j] = lits[j].entry(e);
            }
            Key k = new Key(row);
            Integer id = index.get(k);
            if (id == null) {
                id = rows.size();
                index.put(k, id);
                rows.add(row);
                weights.add(new int[]{wPos[e], wNeg[e]});
            } else {
                int[] w = weights.get(id);
                w[0] += wPos[e];
                w[1] += wNeg[e];
            }
            newIndex[e] = id;
        }
        Map<Key, Integer> bagIndex = new HashMap<>();
        List<int[]> nb = new ArrayList<>();
        List<Integer> nw = new ArrayList<>();
        for (int b = 0; b < bags.length; b++) {
            int[] members = Arrays.stream(bags[b]).map(e -> newIndex[e]).distinct().sorted().toArray();
            if (members.length == 1) {
                weights.get(members[0])[0] += wBag[b];
                continue;
            }
            Key k = new Key(members);
            Integer id = bagIndex.get(k);
            if (id == null) {
                bagIndex.put(k, nb.size());
                nb.add(members);
                nw.add(wBag[b]);
            } else {
                nw.set(id, nw.get(id) + wBag[b]);
            }
        }
        int mm = rows.size();
        MonotoneLiteral[] nl = new MonotoneLiteral[lits.length];
        for (int j = 0; j < lits.length; j++) {
            int[] t = new int[mm];
            for (int e = 0; e < mm; e++) {
                t[e] = rows.get(e)[j];
            }
            MonotoneLiteral l = lits[j];
            String[] labels = new String[l.top()];
            for (int v = 0; v < l.top(); v++) {
                labels[v] = l.describe(v);
            }
            nl[j] = new MonotoneLiteral(l.name(), l.kind(), l.top(), t, labels);
        }
        int[] p = new int[mm];
        int[] n = new int[mm];
        for (int e = 0; e < mm; e++) {
            p[e] = weights.get(e)[0];
            n[e] = weights.get(e)[1];
        }
        return new CoverData(nl, mm, p, n, nb.toArray(new int[0][]), nw.stream().mapToInt(Integer::intValue).toArray());
    }

    private record Key(int[] row) {
        @Override
        public boolean equals(Object o) {
            return o instanceof Key k && Arrays.equals(row, k.row);
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(row);
        }
    }

    // ------------------------------------------------------------------ accessors

    /** Number of examples. */
    public int nbExamples() {
        return m;
    }

    /** Number of literals. */
    public int nbLiterals() {
        return lits.length;
    }

    public int nbWords() {
        return nWords;
    }

    public MonotoneLiteral literal(int j) {
        return lits[j];
    }

    public MonotoneLiteral[] literals() {
        return lits.clone();
    }

    /** Parameter value meaning "unused" for literal {@code j}. */
    public int top(int j) {
        return lits[j].top();
    }

    /** Cover of literal {@code j} with parameter {@code v} (shared array, do not modify). */
    public long[] cover(int j, int v) {
        return v >= lits[j].top() ? all : covers[j][Math.max(v, 0)];
    }

    /** The full example set (shared array, do not modify). */
    public long[] allExamples() {
        return all;
    }

    public int weightPos(int e) {
        return wPos[e];
    }

    public int weightNeg(int e) {
        return wNeg[e];
    }

    public int[] weightsPos() {
        return wPos.clone();
    }

    public int[] weightsNeg() {
        return wNeg.clone();
    }

    /** Number of bags (0 without multiple-instance positives). */
    public int nbBags() {
        return bags.length;
    }

    /** The examples of bag {@code b} (sorted; shared array, do not modify). */
    public int[] bag(int b) {
        return bags[b];
    }

    /** Weight of bag {@code b}. */
    public int bagWeight(int b) {
        return wBag[b];
    }

    /** Whether example {@code e} is positive: positive weight of its own or member of a bag. */
    public boolean isPositive(int e) {
        return wPos[e] > 0 || Bits.get(bagExamples, e);
    }

    /**
     * Positive weight of example {@code e} for heuristics: its own weight plus the weights of the bags it belongs to
     * (an over-estimate of what covering it adds once a bag has another covered example).
     */
    public int weightPosHeuristic(int e) {
        if (!Bits.get(bagExamples, e)) {
            return wPos[e];
        }
        int w = wPos[e];
        for (int b = 0; b < bags.length; b++) {
            if (Arrays.binarySearch(bags[b], e) >= 0) {
                w += wBag[b];
            }
        }
        return w;
    }

    /** Sum of the positive weights (examples and bags). */
    public int totalPos() {
        return totalPos;
    }

    /** Sum of the negative weights. */
    public int totalNeg() {
        return totalNeg;
    }

    /** Positive weight of a set of examples (with the bags it meets). */
    public int posWeight(long[] set) {
        return (int) (weighted(set, posSlices) + bagsMet(set));
    }

    /** Negative weight of a set of examples. */
    public int negWeight(long[] set) {
        return (int) weighted(set, negSlices);
    }

    /** Positive weight of {@code a ∩ b}. */
    public int posWeightAnd(long[] a, long[] b) {
        return (int) (weightedAnd(a, b, posSlices) + bagsMetAnd(a, b));
    }

    /**
     * The bags with no example in {@code base}, written to {@code dst} (length ≥ {@link #nbBags()}); returns their
     * number. With {@link #posGain} and {@link #posGainAnd} it gives the positive weight that a set adds to
     * {@code base}.
     */
    public int freeBags(long[] base, int[] dst) {
        int n = 0;
        for (int b = 0; b < bags.length; b++) {
            if (!meets(base, bags[b])) {
                dst[n++] = b;
            }
        }
        return n;
    }

    /**
     * Positive weight that {@code diff} adds to a set {@code base} disjoint from it ({@code diff ∩ base = ∅}) whose
     * free bags (see {@link #freeBags}) are {@code free[0..nFree)}: {@code w⁺(base ∪ diff) − w⁺(base)}.
     */
    public int posGain(long[] diff, int[] free, int nFree) {
        long s = weighted(diff, posSlices);
        for (int i = 0; i < nFree; i++) {
            if (meets(diff, bags[free[i]])) {
                s += wBag[free[i]];
            }
        }
        return (int) s;
    }

    /** {@link #posGain} of {@code diff ∩ c}. */
    public int posGainAnd(long[] diff, long[] c, int[] free, int nFree) {
        long s = weightedAnd(diff, c, posSlices);
        for (int i = 0; i < nFree; i++) {
            if (meetsAnd(diff, c, bags[free[i]])) {
                s += wBag[free[i]];
            }
        }
        return (int) s;
    }

    private long bagsMet(long[] set) {
        long s = 0;
        for (int b = 0; b < bags.length; b++) {
            if (meets(set, bags[b])) {
                s += wBag[b];
            }
        }
        return s;
    }

    private long bagsMetAnd(long[] a, long[] c) {
        long s = 0;
        for (int b = 0; b < bags.length; b++) {
            if (meetsAnd(a, c, bags[b])) {
                s += wBag[b];
            }
        }
        return s;
    }

    private static boolean meets(long[] set, int[] members) {
        for (int e : members) {
            if ((set[e >>> 6] & 1L << e) != 0) {
                return true;
            }
        }
        return false;
    }

    private static boolean meetsAnd(long[] a, long[] c, int[] members) {
        for (int e : members) {
            if ((a[e >>> 6] & c[e >>> 6] & 1L << e) != 0) {
                return true;
            }
        }
        return false;
    }

    /** Negative weight of {@code a ∩ b}. */
    public int negWeightAnd(long[] a, long[] b) {
        return (int) weightedAnd(a, b, negSlices);
    }

    private static long weighted(long[] set, long[][] slices) {
        long s = 0;
        for (int b = 0; b < slices.length; b++) {
            long[] sl = slices[b];
            int c = 0;
            for (int i = 0; i < set.length; i++) {
                c += Long.bitCount(set[i] & sl[i]);
            }
            s += ((long) c) << b;
        }
        return s;
    }

    private static long weightedAnd(long[] a, long[] b, long[][] slices) {
        long s = 0;
        for (int k = 0; k < slices.length; k++) {
            long[] sl = slices[k];
            int c = 0;
            for (int i = 0; i < a.length; i++) {
                c += Long.bitCount(a[i] & b[i] & sl[i]);
            }
            s += ((long) c) << k;
        }
        return s;
    }

    /**
     * Examples satisfying the conjunction given by parameter values {@code theta[j]} (one per literal).
     * Written into {@code dst}, which is returned.
     */
    public long[] conjunctionCover(int[] theta, long[] dst) {
        Bits.copy(all, dst);
        for (int j = 0; j < lits.length; j++) {
            if (theta[j] < lits[j].top()) {
                Bits.and(dst, covers[j][Math.max(theta[j], 0)]);
            }
        }
        return dst;
    }

    /** Human-readable conjunction for parameter values {@code theta} ({@code "true"} if every literal is unused). */
    public String describe(int[] theta) {
        StringBuilder sb = new StringBuilder();
        for (int j = 0; j < lits.length; j++) {
            if (theta[j] < lits[j].top()) {
                if (sb.length() > 0) {
                    sb.append(" AND ");
                }
                sb.append(lits[j].describe(theta[j]));
            }
        }
        return sb.length() == 0 ? "true" : sb.toString();
    }
}
