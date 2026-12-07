package croacq.learn;

import croacq.cover.CoverData;
import croacq.cover.DNFCover;
import croacq.cover.PropDNFCover;
import croacq.data.Dataset;
import croacq.data.Vocabulary;
import org.chocosolver.solver.Model;
import org.chocosolver.solver.Solver;
import org.chocosolver.solver.variables.BoolVar;
import org.chocosolver.solver.variables.IntVar;

import java.util.List;

/**
 * Mining a concise, representative set of discriminative patterns (Challenge 1): at most {@code K} conjunctions
 * of monotone literals (items, set conditions, thresholds, relations) such that
 * <ul>
 *   <li>each pattern covers at least {@code minSupport} positive weight and has precision at least
 *       {@code minPrecision} (per-pattern counts of {@code DNFCover});</li>
 *   <li>together they cover as much positive weight as possible (union count of {@code DNFCover});</li>
 *   <li>among those, the total number of literals and patterns is minimal (lexicographic objective).</li>
 * </ul>
 * The patterns are then used as Boolean features ({@link #features}) for a downstream learner, e.g. as the
 * candidate literals of a constraint learner.
 */
public final class PatternSetMiner {

    /** Mining parameters. */
    public static final class Config {
        public int nbPatterns = 3;
        /** Minimum positive weight of each active pattern. */
        public int minSupport = 1;
        /** Minimum precision of each pattern, in [0, 1]. */
        public double minPrecision = 0.9;
        /** Bound on the literals of each pattern, or null. */
        public Integer maxLiteralsPerPattern;
        public DNFCover.Encoding encoding = DNFCover.Encoding.GLOBAL;
        /** Filtering switches of the global constraint, or null for {@link PropDNFCover.Options#singlePass()}. */
        public PropDNFCover.Options filtering;
        public SearchKind search = SearchKind.GREEDY;
        public long seed = 0;
        public long timeLimitMs = 10_000;
        /** Post the dominance rules: rule-level (D) and (R) ({@link PropDominance}). */
        public boolean dominance = true;
    }

    private PatternSetMiner() {
    }

    /**
     * Mines the pattern set. The returned {@link LearnedDNF#objective()} is the covered positive weight; the
     * statistics {@code pos}/{@code neg} are those of the union.
     */
    public static LearnedDNF mine(CoverData data, Config cfg) {
        if (data.nbBags() > 0) {
            throw new IllegalArgumentException("bags (multiple-instance positives) are not supported here");
        }
        int k = cfg.nbPatterns;
        int n = data.nbLiterals();
        Model model = new Model("PatternSetMiner");
        DNFCover.Vars x = DNFCover.vars(model, data, k, true, true);
        DNFCover.post(model, data, x, cfg.encoding,
                cfg.filtering != null ? cfg.filtering : PropDNFCover.Options.singlePass());
        int scale = 1000;
        int a = (int) Math.round(cfg.minPrecision * scale);
        IntVar[] len = new IntVar[k];
        for (int r = 0; r < k; r++) {
            BoolVar[] used = new BoolVar[n];
            for (int j = 0; j < n; j++) {
                used[j] = model.isLeq(x.theta()[r][j], data.top(j) - 1);
                model.addClausesBoolLe(used[j], x.active()[r]);
            }
            len[r] = model.intVar("len_" + r, 0, n);
            model.sum(used, "=", len[r]).post();
            if (cfg.maxLiteralsPerPattern != null) {
                model.arithm(len[r], "<=", cfg.maxLiteralsPerPattern).post();
            }
            // support: active => P_r >= minSupport
            model.scalar(new IntVar[]{x.posRule()[r], x.active()[r]}, new int[]{1, -cfg.minSupport}, ">=", 0).post();
            // precision: P_r / (P_r + N_r) >= a/scale  <=>  (scale - a) * P_r - a * N_r >= 0
            model.scalar(new IntVar[]{x.posRule()[r], x.negRule()[r]}, new int[]{scale - a, -a}, ">=", 0).post();
        }
        if (cfg.dominance) {
            // rule level (D): raising a threshold never adds a negative to the pattern, so precision is preserved;
            // (R): a pattern whose positives are all covered by other patterns can be dropped
            new org.chocosolver.solver.constraints.Constraint("Dominance",
                    new PropDominance(data, x.theta(), x.active(), true, true)).post();
        }
        for (int r = 0; r + 1 < k; r++) {
            model.arithm(x.active()[r], ">=", x.active()[r + 1]).post();
        }
        if (k > 1) {
            model.lexChainLessEq(x.theta()).post();
        }
        IntVar lits = model.intVar("literals", 0, k * n);
        model.sum(len, "=", lits).post();
        IntVar rules = model.intVar("patterns", 0, k);
        model.sum(x.active(), "=", rules).post();
        // lexicographic: maximise P, then minimise literals + patterns
        int m = k * n + k + 1;
        long hi = (long) m * data.totalPos();
        if (hi > Integer.MAX_VALUE / 2) {
            throw new IllegalArgumentException("positive weight too large for the lexicographic objective");
        }
        IntVar obj = model.intVar("objective", -(k * n + k), (int) hi, true);
        model.scalar(new IntVar[]{x.pos(), lits, rules}, new int[]{m, -1, -1}, "=", obj).post();
        model.setObjective(Model.MAXIMIZE, obj);
        // greedy weights approximating "precision >= pi": one covered negative costs pi/(1-pi) positives
        int fpW = cfg.minPrecision >= 1 ? 1000 * data.totalPos() + 1
                : (int) Math.min(1000L * data.totalPos() + 1, Math.round(1000 * cfg.minPrecision / (1 - cfg.minPrecision)));
        cfg.search.install(model, x, cfg.seed, data, 1000, Math.max(1, fpW), 1);
        Solver solver = model.getSolver();
        if (cfg.timeLimitMs > 0) {
            solver.limitTime(cfg.timeLimitMs);
        }
        int[][] theta = new int[k][n];
        boolean[] active = new boolean[k];
        int pos = 0;
        int neg = 0;
        int nbLits = 0;
        long solutions = 0;
        while (solver.solve()) {
            solutions++;
            for (int r = 0; r < k; r++) {
                active[r] = x.active()[r].getValue() == 1;
                for (int j = 0; j < n; j++) {
                    theta[r][j] = x.theta()[r][j].getValue();
                }
            }
            pos = x.pos().getValue();
            neg = x.neg().getValue();
            nbLits = lits.getValue();
        }
        boolean solved = solutions > 0;
        return new LearnedDNF(theta, active, pos, neg, data.totalPos(), data.totalNeg(), nbLits, pos, solved,
                solved && !solver.isStopCriterionMet(), solver.getTimeCount(), solver.getNodeCount(),
                solver.getFailCount(), solutions);
    }

    /**
     * Boolean feature matrix {@code f[i][p]}: row {@code rows[i]} satisfies pattern {@code p}.
     */
    public static boolean[][] features(Vocabulary voc, Dataset d, int[] rows, LearnedDNF patterns) {
        List<int[]> ps = patterns.rules();
        boolean[][] f = new boolean[rows.length][ps.size()];
        for (int i = 0; i < rows.length; i++) {
            for (int p = 0; p < ps.size(); p++) {
                f[i][p] = voc.satisfies(d, rows[i], ps.get(p));
            }
        }
        return f;
    }
}
