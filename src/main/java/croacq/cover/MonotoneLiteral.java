package croacq.cover;

import java.util.Arrays;
import java.util.Objects;

/**
 * A monotone parameterised literal over a fixed set of examples.
 *
 * <p>The literal has an integer parameter {@code v} in {@code [0, top]} and, for every example {@code e}, an
 * <em>entry index</em> {@code t(e)} in {@code [0, top]}. The literal with parameter {@code v} is satisfied by
 * {@code e} iff {@code t(e) <= v}. Hence the cover {@code cov(v) = {e : t(e) <= v}} grows with {@code v}, and the
 * value {@code v = top} (satisfied by every example) means "the literal is not used".
 *
 * <p>This single abstraction covers the literal kinds of the thesis' Challenge 2.2:
 * <ul>
 *   <li>an item {@code i} (top = 1, t(e) = 0 iff e contains i) and its negation;</li>
 *   <li>a set condition {@code a ∈ S}, as a conjunction of negated items {@code a ≠ v} for v ∉ S;</li>
 *   <li>a numerical threshold {@code x ≤ θ} or {@code x ≥ θ} whose threshold θ is unknown (one value per cut
 *       point, ordered from the tightest to the loosest);</li>
 *   <li>an arithmetic relation between attributes, e.g. {@code x_a − c·x_b ≤ θ}, i.e. a threshold on a derived
 *       feature;</li>
 *   <li>a chain of nested binary items (the threshold items of CP4IM data).</li>
 * </ul>
 */
public final class MonotoneLiteral {

    /** Kind of literal; only used for display and statistics, the semantics is always {@code t(e) <= v}. */
    public enum Kind { ITEM, NOT_ITEM, LEQ, GEQ, REL_LEQ, REL_GEQ, CHAIN, CUSTOM }

    private final String name;
    private final Kind kind;
    private final int top;
    private final int[] entry;
    private final String[] labels;

    /**
     * @param name   display name of the literal family (e.g. {@code "age"})
     * @param kind   kind of literal
     * @param top    largest parameter value, meaning "unused"; must be at least 1
     * @param entry  entry index of every example, each in {@code [0, top]}
     * @param labels human-readable condition for each parameter value {@code v < top} (length {@code top})
     */
    public MonotoneLiteral(String name, Kind kind, int top, int[] entry, String[] labels) {
        if (top < 1) {
            throw new IllegalArgumentException("top must be >= 1, got " + top);
        }
        if (labels.length != top) {
            throw new IllegalArgumentException("expected " + top + " labels, got " + labels.length);
        }
        for (int e = 0; e < entry.length; e++) {
            if (entry[e] < 0 || entry[e] > top) {
                throw new IllegalArgumentException("entry[" + e + "] = " + entry[e] + " not in [0," + top + "]");
            }
        }
        this.name = Objects.requireNonNull(name);
        this.kind = Objects.requireNonNull(kind);
        this.top = top;
        this.entry = entry.clone();
        this.labels = labels.clone();
    }

    /** Binary item: {@code present[e]} tells whether example {@code e} has the item. */
    public static MonotoneLiteral item(String name, boolean[] present) {
        int[] t = new int[present.length];
        for (int e = 0; e < t.length; e++) {
            t[e] = present[e] ? 0 : 1;
        }
        return new MonotoneLiteral(name, Kind.ITEM, 1, t, new String[]{name});
    }

    /** Negated binary item: satisfied by the examples that do not have the item. */
    public static MonotoneLiteral notItem(String name, boolean[] present) {
        int[] t = new int[present.length];
        for (int e = 0; e < t.length; e++) {
            t[e] = present[e] ? 1 : 0;
        }
        return new MonotoneLiteral(name, Kind.NOT_ITEM, 1, t, new String[]{"not(" + name + ")"});
    }

    /**
     * Threshold literal {@code x ≤ θ} with θ among {@code cuts} (sorted increasingly; parameter v means
     * {@code x ≤ cuts[v]}). Missing values ({@code NaN}) satisfy no threshold.
     */
    public static MonotoneLiteral leq(String name, double[] x, double[] cuts) {
        return threshold(name, Kind.LEQ, x, cuts, true);
    }

    /**
     * Threshold literal {@code x ≥ θ} with θ among {@code cuts} (sorted decreasingly; parameter v means
     * {@code x ≥ cuts[v]}, so v = 0 is the tightest). Missing values satisfy no threshold.
     */
    public static MonotoneLiteral geq(String name, double[] x, double[] cuts) {
        return threshold(name, Kind.GEQ, x, cuts, false);
    }

    /**
     * Shared code of {@link #leq} and {@link #geq}; {@code kind} lets callers tag relation literals.
     *
     * @param leq true for {@code x ≤ θ} (cuts increasing), false for {@code x ≥ θ} (cuts decreasing)
     */
    public static MonotoneLiteral threshold(String name, Kind kind, double[] x, double[] cuts, boolean leq) {
        if (cuts.length == 0) {
            throw new IllegalArgumentException("no cut point for " + name);
        }
        for (int v = 1; v < cuts.length; v++) {
            if (leq ? !(cuts[v - 1] < cuts[v]) : !(cuts[v - 1] > cuts[v])) {
                throw new IllegalArgumentException("cuts of " + name + " not strictly "
                        + (leq ? "increasing" : "decreasing") + ": " + Arrays.toString(cuts));
            }
        }
        int top = cuts.length;
        int[] t = new int[x.length];
        for (int e = 0; e < x.length; e++) {
            t[e] = Double.isNaN(x[e]) ? top : firstSatisfied(x[e], cuts, leq);
        }
        String[] labels = new String[top];
        for (int v = 0; v < top; v++) {
            labels[v] = name + (leq ? " <= " : " >= ") + fmt(cuts[v]);
        }
        return new MonotoneLiteral(name, kind, top, t, labels);
    }

    /** Smallest v with {@code x ≤ cuts[v]} (resp. {@code x ≥ cuts[v]}), or {@code cuts.length} if none. */
    static int firstSatisfied(double x, double[] cuts, boolean leq) {
        int lo = 0;
        int hi = cuts.length;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            boolean ok = leq ? x <= cuts[mid] : x >= cuts[mid];
            if (ok) {
                hi = mid;
            } else {
                lo = mid + 1;
            }
        }
        return lo;
    }

    /** Formats a threshold without useless trailing zeros. */
    public static String fmt(double c) {
        if (c == Math.rint(c) && Math.abs(c) < 1e15) {
            return Long.toString((long) c);
        }
        String s = String.format(java.util.Locale.ROOT, "%.6g", c);
        if (s.contains("e") || s.contains("E")) {
            return s;
        }
        s = s.replaceAll("0+$", "");
        return s.endsWith(".") ? s.substring(0, s.length() - 1) : s;
    }

    /** Generic factory. */
    public static MonotoneLiteral of(String name, Kind kind, int top, int[] entry, String[] labels) {
        return new MonotoneLiteral(name, kind, top, entry, labels);
    }

    /** Restriction of this literal to the given examples (same parameter meaning). */
    public MonotoneLiteral restrict(int[] examples) {
        int[] t = new int[examples.length];
        for (int i = 0; i < examples.length; i++) {
            t[i] = entry[examples[i]];
        }
        return new MonotoneLiteral(name, kind, top, t, labels);
    }

    public String name() {
        return name;
    }

    public Kind kind() {
        return kind;
    }

    /** Parameter value meaning "unused". */
    public int top() {
        return top;
    }

    /** Number of examples. */
    public int size() {
        return entry.length;
    }

    public int entry(int e) {
        return entry[e];
    }

    /** Copy of the entry vector. */
    public int[] entries() {
        return entry.clone();
    }

    /** True iff example {@code e} satisfies the literal with parameter {@code v}. */
    public boolean covers(int e, int v) {
        return entry[e] <= v;
    }

    /** Readable condition for parameter {@code v} ({@code "true"} for {@code v >= top}). */
    public String describe(int v) {
        return v >= top ? "true" : labels[v];
    }

    @Override
    public String toString() {
        return name + "[" + kind + ", top=" + top + "]";
    }
}
