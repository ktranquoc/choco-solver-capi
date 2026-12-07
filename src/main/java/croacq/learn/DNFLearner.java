package croacq.learn;

import croacq.cover.CoverData;
import croacq.cover.DNFCover;
import croacq.cover.PropDNFCover;
import org.chocosolver.solver.Model;
import org.chocosolver.solver.Solver;
import org.chocosolver.solver.search.SearchState;
import org.chocosolver.solver.search.limits.FailCounter;
import org.chocosolver.solver.variables.BoolVar;
import org.chocosolver.solver.variables.IntVar;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Exact learning of a DNF over monotone literals (Challenge 2.2): items, set conditions, numerical thresholds
 * with unknown values and arithmetic relations, combined into at most {@code K} rules.
 *
 * <p>Model: one {@code DNFCover} constraint over {@code K} rule slots; {@code used[k][j] ⇔ Θ[k][j] < top_j};
 * literals of inactive rules are unused; objective
 * <pre>
 *   minimise  α_FN·FN + α_FP·FP + β·#literals + γ·#rules
 * </pre>
 * with {@code FN = totalPos − P} and {@code FP = N} (0/1 loss: a negative example counts once) or, with
 * {@link Config#hammingLoss}, {@code FP = Σ_k N_k} (a negative counts once per rule that covers it, as in BRCG and in
 * column-generation / branch-and-price rule-set learners); optional hard bounds on FP, FN, per-rule support,
 * per-rule negatives and rule length, and symmetry breaking (active rules first, rules in lexicographic order).
 * With {@code α = 1} and {@code β = γ = 0} this is exact training-error minimisation; with a hard
 * {@code FP ≤ 0} it is the "semi-perfect" regime (no wrong positive), useful for learning constraint
 * specifications.
 */
public final class DNFLearner {

    /** Learning parameters. */
    public static final class Config {
        /** Number of rule slots {@code K}. */
        public int maxRules = 3;
        /** Cost of one false negative (unit of positive weight). */
        public int fnWeight = 10;
        /** Cost of one false positive (unit of negative weight). */
        public int fpWeight = 10;
        /** Cost of one literal. */
        public int literalWeight = 1;
        /** Cost of one active rule. */
        public int ruleWeight = 1;
        /**
         * Count false positives with the Hamming loss {@code Σ_k N_k} (a negative example covered by two rules costs
         * twice) instead of the 0/1 loss {@code N}. The objective of BRCG (Dash et al., NeurIPS 2018) and of
         * branch-and-price over rules; the hard bound {@link #maxFalsePositives} still applies to {@code N}.
         */
        public boolean hammingLoss = false;
        /** Hard bound on false positives, or null. */
        public Integer maxFalsePositives;
        /** Hard bound on false negatives, or null. */
        public Integer maxFalseNegatives;
        /** Hard bound on the literals of each rule, or null. */
        public Integer maxLiteralsPerRule;
        /**
         * Hard bound on the size of the DNF (literals + active rules), or null: the epsilon-constraint of the
         * regularisation path ({@link RegularizationPath}).
         */
        public Integer maxSize;
        /**
         * Minimum number of literals of each active rule, or null. It turns the dominance rules off: they may drop
         * a literal (see {@link PropDominance}), which such a bound does not survive.
         */
        public Integer minLiteralsPerRule;
        /**
         * Minimum positive weight covered by each active rule. The default 1 is a dominance rule: an active rule
         * covering no positive example can be deactivated without increasing the objective.
         */
        public Integer minRulePositives = 1;
        /** Maximum negative weight covered by each rule, or null. */
        public Integer maxRuleNegatives;
        /** Global constraint or decomposition. */
        public DNFCover.Encoding encoding = DNFCover.Encoding.GLOBAL;
        /** Filtering switches of the global constraint, or null for {@link PropDNFCover.Options#singlePass()}. */
        public PropDNFCover.Options filtering;
        /** Symmetry breaking between rules. */
        public boolean symmetryBreaking = true;
        /** Post the dominance rules (D) "loosest useful threshold" and (R) "private positive" ({@link PropDominance}). */
        public boolean dominance = true;
        /**
         * Post the exclusion bound ({@link PropExclusionBound}): a lower bound on the objective that charges the
         * literals needed to exclude the negatives of each rule's envelope. Used with the Hamming loss or one rule.
         */
        public boolean exclusionBound = false;
        /**
         * Post the extension bound ({@link PropExtensionBound}): exact in the choice and threshold of one more literal.
         * One rule only.
         */
        public boolean extensionBound = false;
        /** Called on the model of the complete search once it is built (e.g. to plug monitors), or null. */
        public java.util.function.Consumer<Built> onBuild;
        /**
         * With {@link #dominance}, also post (R) "each active rule has a private positive". Sound, but it brought no
         * measurable gain in the preliminary runs (results/e1r, results/e2), so it is off by default.
         */
        public boolean privatePositive = false;
        public SearchKind search = SearchKind.GREEDY;
        public long seed = 0;
        /** Time limit in milliseconds (0 = none). */
        public long timeLimitMs = 10_000;
        /**
         * Fraction of the time limit spent in a first large-neighbourhood-search phase ({@link RuleNeighborhood})
         * before the complete branch and bound; 0 disables it. Ignored without a time limit.
         */
        public double lnsFraction = 0.0;
        /** Fail limit of each LNS neighbourhood. */
        public long lnsFailLimit = 2_000;
        /**
         * Number of parallel workers, one thread each; 1 = sequential. How they share the work is {@link #parallel}:
         * embarrassingly parallel search ({@link Eps}: the search tree is split into subproblems solved in parallel,
         * which speeds up proofs) or a portfolio (one complete worker and rule-wise LNS workers). Workers share every
         * improving solution as a bound. {@link #lnsFraction} is ignored when {@code threads > 1}. Use at most one
         * worker per physical core.
         */
        public int threads = 1;
        /** How the {@link #threads} workers share the work (when {@code threads > 1}). */
        public Parallel parallel = Parallel.EPS_LNS;
        /** Embarrassingly parallel search: number of subproblems per worker aimed at by the decomposition. */
        public int epsSubproblemsPerWorker = 30;
        /**
         * Embarrassingly parallel search: a subproblem running for at least this long is split when a worker is idle
         * and the queue is empty (splitting on demand, see {@link Eps}).
         */
        public long epsSplitAfterMs = 100;
        /** Parallel search only: search solutions of objective strictly below this bound (null: none). */
        Long strictUpperBound;
        /** Parallel search only: stop at the first solution (then no optimality claim). */
        boolean stopAtFirstSolution;

        public Config copy() {
            Config c = new Config();
            c.maxRules = maxRules;
            c.fnWeight = fnWeight;
            c.fpWeight = fpWeight;
            c.literalWeight = literalWeight;
            c.ruleWeight = ruleWeight;
            c.hammingLoss = hammingLoss;
            c.maxFalsePositives = maxFalsePositives;
            c.maxFalseNegatives = maxFalseNegatives;
            c.maxLiteralsPerRule = maxLiteralsPerRule;
            c.maxSize = maxSize;
            c.minLiteralsPerRule = minLiteralsPerRule;
            c.minRulePositives = minRulePositives;
            c.maxRuleNegatives = maxRuleNegatives;
            c.encoding = encoding;
            c.filtering = filtering;
            c.symmetryBreaking = symmetryBreaking;
            c.dominance = dominance;
            c.exclusionBound = exclusionBound;
            c.extensionBound = extensionBound;
            c.onBuild = onBuild;
            c.privatePositive = privatePositive;
            c.search = search;
            c.seed = seed;
            c.timeLimitMs = timeLimitMs;
            c.lnsFraction = lnsFraction;
            c.lnsFailLimit = lnsFailLimit;
            c.threads = threads;
            c.parallel = parallel;
            c.epsSubproblemsPerWorker = epsSubproblemsPerWorker;
            c.epsSplitAfterMs = epsSplitAfterMs;
            c.strictUpperBound = strictUpperBound;
            c.stopAtFirstSolution = stopAtFirstSolution;
            return c;
        }
    }

    /** Parallel modes of {@link Config#threads}. */
    public enum Parallel {
        /**
         * One complete worker and {@code threads − 1} rule-wise LNS workers sharing bounds: better incumbents,
         * proofs not faster (only the complete worker proves).
         */
        PORTFOLIO,
        /** Embarrassingly parallel search ({@link Eps}) on every thread: faster proofs. */
        EPS,
        /** Embarrassingly parallel search on {@code threads − 1} threads and one LNS worker feeding bounds. */
        EPS_LNS
    }

    /** The Choco model of a learning problem, exposed for experiments and tests. */
    public static final class Built {
        public final Model model;
        public final DNFCover.Vars x;
        public final BoolVar[][] used;
        public final IntVar nbLiterals;
        public final IntVar nbRules;
        public final IntVar objective;

        Built(Model model, DNFCover.Vars x, BoolVar[][] used, IntVar nbLiterals, IntVar nbRules, IntVar objective) {
            this.model = model;
            this.x = x;
            this.used = used;
            this.nbLiterals = nbLiterals;
            this.nbRules = nbRules;
            this.objective = objective;
        }
    }

    private DNFLearner() {
    }

    /** Builds the model without solving it. */
    public static Built build(CoverData data, Config cfg) {
        return build(data, cfg, null, false);
    }

    /**
     * Builds the model.
     *
     * @param strictUpperBound if not null, only solutions of objective strictly smaller are searched
     * @param lnsPhase         model for the LNS phase: no symmetry breaking (it would constrain the neighbourhoods)
     *                         and rule-level dominance (valid when the other rules are frozen)
     */
    static Built build(CoverData data, Config cfg, Long strictUpperBound, boolean lnsPhase) {
        int nbRules = cfg.maxRules;
        int n = data.nbLiterals();
        Model model = new Model("DNFLearner");
        boolean ruleCounts = cfg.minRulePositives != null || cfg.maxRuleNegatives != null || cfg.hammingLoss;
        DNFCover.Vars x = DNFCover.vars(model, data, nbRules, true, ruleCounts);
        DNFCover.post(model, data, x, cfg.encoding,
                cfg.filtering != null ? cfg.filtering : PropDNFCover.Options.singlePass());
        BoolVar[][] used = new BoolVar[nbRules][n];
        IntVar[] len = new IntVar[nbRules];
        for (int k = 0; k < nbRules; k++) {
            for (int j = 0; j < n; j++) {
                used[k][j] = model.isLeq(x.theta()[k][j], data.top(j) - 1);
                // literals of an inactive rule are unused (canonical form)
                model.addClausesBoolLe(used[k][j], x.active()[k]);
            }
            len[k] = model.intVar("len_" + k, 0, n);
            model.sum(used[k], "=", len[k]).post();
            if (cfg.maxLiteralsPerRule != null) {
                model.arithm(len[k], "<=", cfg.maxLiteralsPerRule).post();
            }
            if (cfg.minLiteralsPerRule != null) {
                // active[k] => len_k >= min
                model.scalar(new IntVar[]{len[k], x.active()[k]}, new int[]{1, -cfg.minLiteralsPerRule}, ">=", 0).post();
            }
            if (cfg.minRulePositives != null) {
                // active[k] => P_k >= s
                model.scalar(new IntVar[]{x.posRule()[k], x.active()[k]}, new int[]{1, -cfg.minRulePositives}, ">=", 0).post();
            }
            if (cfg.maxRuleNegatives != null) {
                model.arithm(x.negRule()[k], "<=", cfg.maxRuleNegatives).post();
            }
        }
        IntVar nbLits = model.intVar("literals", 0, nbRules * n);
        model.sum(len, "=", nbLits).post();
        IntVar nbAct = model.intVar("rules", 0, nbRules);
        model.sum(x.active(), "=", nbAct).post();
        if (cfg.maxFalsePositives != null) {
            model.arithm(x.neg(), "<=", cfg.maxFalsePositives).post();
        }
        if (cfg.maxSize != null) {
            model.arithm(nbLits, "+", nbAct, "<=", cfg.maxSize).post();
        }
        if (cfg.maxFalseNegatives != null) {
            model.arithm(x.pos(), ">=", data.totalPos() - cfg.maxFalseNegatives).post();
        }
        if (cfg.dominance && cfg.minLiteralsPerRule == null) {
            // with the Hamming loss a negative already covered by another rule still costs: rule-level (D)
            boolean ruleLevel = cfg.maxRuleNegatives != null || lnsPhase || cfg.hammingLoss;
            // (R) is not valid when other rules are frozen (LNS): a frozen redundant rule cannot be removed
            new org.chocosolver.solver.constraints.Constraint("Dominance",
                    new PropDominance(data, x.theta(), x.active(), ruleLevel, cfg.privatePositive && !lnsPhase)).post();
        }
        if (cfg.symmetryBreaking && nbRules > 1 && !lnsPhase) {
            for (int k = 0; k + 1 < nbRules; k++) {
                model.arithm(x.active()[k], ">=", x.active()[k + 1]).post();
            }
            model.lexChainLessEq(x.theta()).post();
        }
        // objective + fnWeight * totalPos = fnWeight*FN + fpWeight*FP + literalWeight*L + ruleWeight*R
        IntVar fp = x.neg();
        long maxFp = data.totalNeg();
        if (cfg.hammingLoss) {
            maxFp = (long) data.totalNeg() * nbRules;
            if (maxFp > Integer.MAX_VALUE / 2) {
                throw new IllegalArgumentException("negative weight too large");
            }
            fp = model.intVar("FP_hamming", 0, (int) maxFp, true);
            model.sum(x.negRule(), "=", fp).post();
        }
        long lo = -(long) cfg.fnWeight * data.totalPos();
        // literals per rule: at most n, and at most maxLiteralsPerRule when given (posted above): a tighter objective
        // domain, which keeps large vocabularies within the integer range
        long perRule = cfg.maxLiteralsPerRule != null ? Math.min(n, Math.max(0, cfg.maxLiteralsPerRule)) : n;
        long hi = cfg.fpWeight * maxFp + (long) cfg.literalWeight * nbRules * perRule + (long) cfg.ruleWeight * nbRules;
        if (lo < Integer.MIN_VALUE / 2 || hi > Integer.MAX_VALUE / 2) {
            throw new IllegalArgumentException("objective weights too large");
        }
        IntVar obj = model.intVar("objective", (int) lo, (int) hi, true);
        model.scalar(new IntVar[]{x.pos(), fp, nbLits, nbAct},
                new int[]{-cfg.fnWeight, cfg.fpWeight, cfg.literalWeight, cfg.ruleWeight}, "=", obj).post();
        if (cfg.exclusionBound && (cfg.hammingLoss || nbRules == 1) && cfg.fpWeight > 0 && cfg.literalWeight > 0) {
            new org.chocosolver.solver.constraints.Constraint("ExclusionBound", new PropExclusionBound(data,
                    x.theta(), x.active(), x.pos(), obj, cfg.fnWeight, cfg.fpWeight, cfg.literalWeight, cfg.ruleWeight,
                    cfg.maxLiteralsPerRule != null ? cfg.maxLiteralsPerRule : Integer.MAX_VALUE)).post();
        }
        if (cfg.extensionBound && nbRules == 1) {
            new org.chocosolver.solver.constraints.Constraint("ExtensionBound", new PropExtensionBound(data,
                    x.theta()[0], x.active() == null ? null : x.active()[0], obj, cfg.fnWeight, cfg.fpWeight,
                    cfg.literalWeight, cfg.ruleWeight,
                    cfg.maxLiteralsPerRule != null ? cfg.maxLiteralsPerRule : Integer.MAX_VALUE)).post();
        }
        if (strictUpperBound != null) {
            long ub = strictUpperBound - (long) cfg.fnWeight * data.totalPos() - 1;
            model.arithm(obj, "<=", (int) Math.max(lo - 1, Math.min(hi, ub))).post();
        }
        model.setObjective(Model.MINIMIZE, obj);
        cfg.search.install(model, x, cfg.seed, data, cfg.fnWeight, cfg.fpWeight, cfg.literalWeight);
        return new Built(model, x, used, nbLits, nbAct, obj);
    }

    /** Mutable best solution of a run. */
    static final class Incumbent {
        int[][] theta;
        boolean[] active;
        int pos;
        int neg;
        int lits;
        long objective = Long.MAX_VALUE;
        long solutions;

        void record(Built b, CoverData data, Config cfg) {
            int nbRules = cfg.maxRules;
            int n = data.nbLiterals();
            theta = new int[nbRules][n];
            active = new boolean[nbRules];
            for (int k = 0; k < nbRules; k++) {
                active[k] = b.x.active()[k].getValue() == 1;
                for (int j = 0; j < n; j++) {
                    theta[k][j] = b.x.theta()[k][j].getValue();
                }
            }
            pos = b.x.pos().getValue();
            neg = b.x.neg().getValue();
            lits = b.nbLiterals.getValue();
            objective = b.objective.getValue() + (long) cfg.fnWeight * data.totalPos();
            solutions++;
        }
    }

    /**
     * The first DNF (for the configured search) whose objective is strictly below {@code strictUpperBound}, e.g. an
     * improving column in column generation, where any improving column will do and only its absence must be
     * proved. {@code solved()} tells whether one was found; when none was, {@code optimal()} tells whether the
     * search was exhausted (i.e. none exists) rather than stopped by the time limit. With {@code threads > 1} the
     * search is embarrassingly parallel ({@link Eps}, stopping every worker at the first solution).
     */
    public static LearnedDNF firstBelow(CoverData data, Config cfg, long strictUpperBound) {
        if (cfg.threads > 1 && cfg.parallel != Parallel.PORTFOLIO) {
            Config c = cfg.copy();
            c.strictUpperBound = strictUpperBound;
            c.stopAtFirstSolution = true;
            LearnedDNF r = Eps.learn(data, c);
            return !r.solved() ? r : new LearnedDNF(r.theta(), r.active(), r.pos(), r.neg(), r.totalPos(),
                    r.totalNeg(), r.nbLiterals(), r.objective(), true, false, r.timeSec(), r.nodes(), r.fails(),
                    r.solutions());
        }
        long start = System.nanoTime();
        Built b = build(data, cfg, strictUpperBound, false);
        if (cfg.onBuild != null) {
            cfg.onBuild.accept(b);
        }
        Solver solver = b.model.getSolver();
        if (cfg.timeLimitMs > 0) {
            solver.limitTime(cfg.timeLimitMs);
        }
        Incumbent inc = new Incumbent();
        boolean found = solver.solve();
        if (found) {
            inc.record(b, data, cfg);
        }
        double time = (System.nanoTime() - start) / 1e9;
        if (!found) {
            boolean exhausted = solver.getSearchState() == SearchState.TERMINATED;
            int[][] theta = new int[cfg.maxRules][data.nbLiterals()];
            return new LearnedDNF(theta, new boolean[cfg.maxRules], 0, 0, data.totalPos(), data.totalNeg(), 0,
                    Long.MIN_VALUE, false, exhausted, time, solver.getNodeCount(), solver.getFailCount(), 0);
        }
        return new LearnedDNF(inc.theta, inc.active, inc.pos, inc.neg, data.totalPos(), data.totalNeg(), inc.lits,
                inc.objective, true, false, time, solver.getNodeCount(), solver.getFailCount(), 1);
    }

    /**
     * Several DNFs below {@code strictUpperBound}, e.g. several improving columns per pricing call: the first one the
     * search finds, then the successively better ones that branch and bound finds within {@code extraMs} more
     * milliseconds (at most {@code max} in all, best last). Empty when none exists or none was found in time;
     * {@code exhausted[0]} tells whether the search tree was exhausted (with no solution: none exists; with
     * solutions: the last one is optimal). Sequential.
     */
    public static List<LearnedDNF> improvingBelow(CoverData data, Config cfg, long strictUpperBound, int max,
                                                  long extraMs, boolean[] exhausted) {
        long start = System.nanoTime();
        Built b = build(data, cfg, strictUpperBound, false);
        if (cfg.onBuild != null) {
            cfg.onBuild.accept(b);
        }
        Solver solver = b.model.getSolver();
        long[] firstAt = {-1};
        if (cfg.timeLimitMs > 0) {
            solver.limitTime(cfg.timeLimitMs);
        }
        // after the first solution, extraMs more (or the time limit, if sooner)
        solver.addStopCriterion(() -> firstAt[0] >= 0 && System.nanoTime() - firstAt[0] > extraMs * 1_000_000L);
        List<LearnedDNF> found = new ArrayList<>();
        while (found.size() < max && solver.solve()) {
            if (firstAt[0] < 0) {
                firstAt[0] = System.nanoTime();
            }
            Incumbent inc = new Incumbent();
            inc.record(b, data, cfg);
            found.add(new LearnedDNF(inc.theta, inc.active, inc.pos, inc.neg, data.totalPos(), data.totalNeg(),
                    inc.lits, inc.objective, true, false, (System.nanoTime() - start) / 1e9, solver.getNodeCount(),
                    solver.getFailCount(), found.size() + 1));
        }
        exhausted[0] = solver.getSearchState() == SearchState.TERMINATED && found.size() < max;
        return found;
    }

    /**
     * Every DNF whose objective is {@code objective} (the units of {@link LearnedDNF#objective()}), e.g. every optimal
     * DNF, at most {@code max} of them: the model without the dominance rules (they keep one DNF among DNFs that
     * cover the same examples), with the symmetry breaking (one rule order per DNF), and the objective fixed instead
     * of minimised; sequential. {@code complete[0]} tells whether the enumeration is exhaustive (neither {@code max}
     * nor the time limit stopped it).
     */
    public static List<LearnedDNF> enumerate(CoverData data, Config cfg, long objective, int max, boolean[] complete) {
        long start = System.nanoTime();
        Config c = cfg.copy();
        c.dominance = false;
        Built b = build(data, c, null, false);
        b.model.clearObjective();
        if (c.search == SearchKind.CHOCO_DEFAULT) {
            // Choco's default search was built with objective-guided value selection, which needs the objective
            org.chocosolver.solver.search.strategy.Search.defaultSearch(b.model);
        }
        b.model.arithm(b.objective, "=", (int) (objective - (long) c.fnWeight * data.totalPos())).post();
        Solver solver = b.model.getSolver();
        if (c.timeLimitMs > 0) {
            solver.limitTime(c.timeLimitMs);
        }
        List<LearnedDNF> found = new ArrayList<>();
        while (found.size() < max && solver.solve()) {
            Incumbent inc = new Incumbent();
            inc.record(b, data, c);
            found.add(new LearnedDNF(inc.theta, inc.active, inc.pos, inc.neg, data.totalPos(), data.totalNeg(),
                    inc.lits, inc.objective, true, false, (System.nanoTime() - start) / 1e9, solver.getNodeCount(),
                    solver.getFailCount(), found.size() + 1));
        }
        complete[0] = solver.getSearchState() == SearchState.TERMINATED && found.size() < max;
        return found;
    }

    /**
     * Learns a DNF: optional LNS phase (anytime quality), then complete branch and bound restricted to strictly
     * better solutions. The result is optimal when the complete phase finishes within the time limit.
     */
    public static LearnedDNF learn(CoverData data, Config cfg) {
        if (cfg.threads > 1) {
            return cfg.parallel == Parallel.PORTFOLIO ? learnParallel(data, cfg) : Eps.learn(data, cfg);
        }
        long start = System.nanoTime();
        Incumbent inc = new Incumbent();
        long nodes = 0;
        long fails = 0;
        if (cfg.lnsFraction > 0 && cfg.timeLimitMs > 0) {
            Built b = build(data, cfg, null, true);
            Solver solver = b.model.getSolver();
            solver.setLNS(new RuleNeighborhood(SearchKind.decisionVars(b.x), cfg.maxRules, cfg.seed),
                    new org.chocosolver.solver.search.limits.FailCounter(b.model, cfg.lnsFailLimit));
            solver.limitTime(Math.max(1, (long) (cfg.lnsFraction * cfg.timeLimitMs)));
            while (solver.solve()) {
                inc.record(b, data, cfg);
            }
            nodes += solver.getNodeCount();
            fails += solver.getFailCount();
        }
        Built b = build(data, cfg, inc.solutions > 0 ? inc.objective : null, false);
        if (cfg.onBuild != null) {
            cfg.onBuild.accept(b);
        }
        Solver solver = b.model.getSolver();
        if (cfg.timeLimitMs > 0) {
            long elapsedMs = (System.nanoTime() - start) / 1_000_000;
            solver.limitTime(Math.max(1, cfg.timeLimitMs - elapsedMs));
        }
        while (solver.solve()) {
            inc.record(b, data, cfg);
        }
        nodes += solver.getNodeCount();
        fails += solver.getFailCount();
        boolean solved = inc.solutions > 0;
        boolean complete = !solver.isStopCriterionMet();
        double time = (System.nanoTime() - start) / 1e9;
        if (!solved) {
            int[][] theta = new int[cfg.maxRules][data.nbLiterals()];
            return new LearnedDNF(theta, new boolean[cfg.maxRules], 0, 0, data.totalPos(), data.totalNeg(), 0,
                    Long.MIN_VALUE, false, false, time, nodes, fails, 0);
        }
        return new LearnedDNF(inc.theta, inc.active, inc.pos, inc.neg, data.totalPos(), data.totalNeg(), inc.lits,
                inc.objective, true, complete, time, nodes, fails, inc.solutions);
    }

    /**
     * Parallel portfolio (see {@link Config#threads}): one complete worker and {@code threads − 1} LNS workers, one
     * thread each. Every improving solution is recorded once and becomes the bound of the other workers
     * ({@link Eps#shareBounds}); the LNS workers stop when the complete worker stops. The result is optimal iff the complete worker exhausted its search tree.
     * (Choco 6.0.1's {@code ParallelPortfolio} is not used: when an unreliable model returns, its
     * {@code solve()} resets the shared "terminated" flag, so with three or more models the LNS workers may keep
     * running after the proof.)
     */
    static LearnedDNF learnParallel(CoverData data, Config cfg) {
        long start = System.nanoTime();
        int nbWorkers = cfg.threads;
        long shift = (long) cfg.fnWeight * data.totalPos();
        Built[] workers = new Built[nbWorkers];
        AtomicBoolean stopAll = new AtomicBoolean(false);
        Incumbent inc = new Incumbent();
        for (int w = 0; w < nbWorkers; w++) {
            Config c = cfg.copy();
            c.seed = cfg.seed + w;
            boolean lns = w > 0;
            Built b = build(data, c, null, lns);
            Solver solver = b.model.getSolver();
            if (lns) {
                solver.setLNS(new RuleNeighborhood(SearchKind.decisionVars(b.x), cfg.maxRules, c.seed),
                        new FailCounter(b.model, cfg.lnsFailLimit));
                solver.addStopCriterion(stopAll::get);
            }
            if (cfg.timeLimitMs > 0) {
                solver.limitTime(cfg.timeLimitMs);
            }
            workers[w] = b;
        }
        AtomicLong best = new AtomicLong(Long.MAX_VALUE);
        for (Built b : workers) {
            Eps.shareBounds(b, data, cfg, shift, inc, best, null);
        }
        ExecutorService pool = Executors.newFixedThreadPool(nbWorkers);
        List<Future<?>> runs = new ArrayList<>();
        for (int w = 0; w < nbWorkers; w++) {
            Solver solver = workers[w].model.getSolver();
            boolean complete = w == 0;
            runs.add(pool.submit(() -> {
                try {
                    while (solver.solve()) {
                        // solutions are recorded and shared by the monitor
                    }
                } finally {
                    if (complete) {
                        stopAll.set(true);
                    }
                }
            }));
        }
        try {
            for (Future<?> f : runs) {
                f.get();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (ExecutionException e) {
            throw new IllegalStateException(e.getCause());
        } finally {
            stopAll.set(true);
            pool.shutdownNow();
        }
        long nodes = 0;
        long fails = 0;
        for (Built b : workers) {
            nodes += b.model.getSolver().getNodeCount();
            fails += b.model.getSolver().getFailCount();
        }
        boolean complete = workers[0].model.getSolver().getSearchState() == SearchState.TERMINATED;
        double time = (System.nanoTime() - start) / 1e9;
        if (inc.solutions == 0) {
            int[][] theta = new int[cfg.maxRules][data.nbLiterals()];
            return new LearnedDNF(theta, new boolean[cfg.maxRules], 0, 0, data.totalPos(), data.totalNeg(), 0,
                    Long.MIN_VALUE, false, false, time, nodes, fails, 0);
        }
        return new LearnedDNF(inc.theta, inc.active, inc.pos, inc.neg, data.totalPos(), data.totalNeg(), inc.lits,
                inc.objective, true, complete, time, nodes, fails, inc.solutions);
    }
}
