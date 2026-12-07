package croacq.cover;

import org.chocosolver.solver.constraints.Propagator;
import org.chocosolver.solver.constraints.PropagatorPriority;
import org.chocosolver.solver.exception.ContradictionException;
import org.chocosolver.solver.variables.IntVar;
import org.chocosolver.util.ESat;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * Propagator of the global constraint
 * <pre>
 *   DNFCover(Θ, A, D, P, N [, P_1..P_K, N_1..N_K])
 * </pre>
 * over {@code K} rules and the {@code n} monotone literals of a {@link CoverData} {@code D}:
 * <ul>
 *   <li>{@code Θ[k][j] ∈ [0, top_j]} is the parameter of literal {@code j} in rule {@code k}
 *       ({@code top_j} = literal unused);</li>
 *   <li>{@code A[k] ∈ {0,1}} tells whether rule {@code k} is part of the DNF (an inactive rule covers nothing);</li>
 *   <li>{@code cov(k) = {e : A[k] = 1 ∧ ∀j t_j(e) ≤ Θ[k][j]}} and {@code C = ∪_k cov(k)};</li>
 *   <li>{@code P = w⁺(C)}, {@code N = w⁻(C)}, and optionally {@code P_k = w⁺(cov(k))}, {@code N_k = w⁻(cov(k))}.</li>
 * </ul>
 *
 * <p><b>Filtering.</b> Because every literal is monotone in its parameter, the covers reachable from the current
 * domains are bracketed by a <em>kernel</em> (all parameters at their lower bound; surely active rules only) and
 * an <em>envelope</em> (all parameters at their upper bound; possibly active rules). The propagator
 * <ol>
 *   <li>bounds every count variable by the weight of the kernel and of the envelope (both bounds are reached by a
 *       completion, so they are tight);</li>
 *   <li>raises {@code lb(Θ[k][j])} to the smallest value {@code v} such that, with {@code Θ[k][j] = v} and every
 *       other parameter at its upper bound, the lower bounds of {@code P}, {@code N}, {@code P_k}, {@code N_k}
 *       can still be reached ("envelope rules");</li>
 *   <li>lowers {@code ub(Θ[k][j])} (rule {@code k} surely active) to the largest {@code v} such that, with
 *       {@code Θ[k][j] = v} and every other parameter at its lower bound, the upper bounds of the counts are
 *       not exceeded ("kernel rules");</li>
 *   <li>does the same for the activation variables, and iterates to a fixpoint.</li>
 * </ol>
 * The counts are monotone in each parameter, so the rules only move bounds, and each new bound is found by a
 * binary search. With {@code W = ⌈m/64⌉}, one pass costs {@code O(K·n·W + K·n·log(d)·W·b)} where {@code d} is the
 * largest literal domain and {@code b} the number of weight bit-slices (1 for unit weights).
 *
 * <p><b>Bags.</b> With multiple-instance positives ({@link CoverData#withBags}), {@code P} and {@code P_k} count a
 * bag once when one of its examples is covered. These counts are still monotone in the covered set, so the bounds,
 * the rules and the consistency below are unchanged; only the weight that a set adds to the other rules' kernel or
 * envelope is no longer additive over examples: it counts the bags that set meets among those the kernel or
 * envelope does not meet ({@link CoverData#posGainAnd}), at {@code O(size of the bags)} more per test.
 *
 * <p><b>Consistency.</b> At the fixpoint, each count variable is bounds consistent and every remaining value of
 * every parameter has a support for each of the one-sided constraints {@code P ≥ lb(P)}, {@code P ≤ ub(P)},
 * {@code N ≥ lb(N)}, {@code N ≤ ub(N)} (and per-rule ones) taken separately. Enforcing domain consistency on
 * the full constraint is NP-hard, already for {@code K = 1}, binary items, {@code P ≥ p} and {@code N ≤ 0}
 * (reduction from Vertex Cover; see {@code notes/en/proposal-dnfcover.md}).
 */
public final class PropDNFCover extends Propagator<IntVar> {

    /** Switches used for ablation studies; the default enables everything. */
    public static final class Options {
        /** Use the envelope rules (raise lower bounds of parameters, force rules active). */
        public boolean envelopeRules = true;
        /** Use the kernel rules (lower upper bounds of parameters, force rules inactive). */
        public boolean kernelRules = true;
        /** Iterate the pass until nothing changes (otherwise a single pass per call). */
        public boolean fixpoint = true;

        public static Options defaults() {
            return new Options();
        }

        /**
         * One filtering pass per call (plus a final update of the count bounds). In the ablation of the proposal it
         * explored at most 13 % more nodes than the fixpoint loop and saved 0–20 % of the time (one JVM per run,
         * results/paper; the 1.4–5× first reported came from JIT warm-up), because Choco calls the propagator again
         * whenever another constraint modifies its variables. Soundness is unaffected; Theorem 2's consistency
         * guarantee only holds for {@link #defaults()}.
         */
        public static Options singlePass() {
            Options o = new Options();
            o.fixpoint = false;
            return o;
        }
    }

    private final CoverData data;
    private final int nbRules;
    private final int nbLits;
    private final IntVar[][] theta;
    private final IntVar[] active;
    private final IntVar pos;
    private final IntVar neg;
    private final IntVar[] posRule;
    private final IntVar[] negRule;
    private final Options options;
    private final int[] top;

    // scratch buffers
    private final long[][] kr;
    private final long[][] ev;
    private final long[][] krCore;
    private final long[][] krOthers;
    private final long[][] evOthers;
    private final long[] krAll;
    private final long[] evAll;
    private final long[][] pre;
    private final long[][] suf;
    private final long[] loo;
    private final long[] diff;
    private final long[] tmp;
    private final int[] list;
    private final int[] posInList;
    private final int[] thetaLb;
    private final int[] thetaUb;
    private final int[] free;
    private int nFree;

    // statistics
    private long nbCalls;
    private long nbPasses;
    private long nbBoundUpdates;

    /**
     * @param data    literals and weights
     * @param theta   parameters, {@code theta[k][j]} for rule {@code k} and literal {@code j}
     * @param active  activation variables (0/1), or {@code null} if every rule is active
     * @param pos     total positive weight covered by the DNF
     * @param neg     total negative weight covered by the DNF
     * @param posRule positive weight covered by each rule, or {@code null}
     * @param negRule negative weight covered by each rule, or {@code null}
     * @param options filtering switches, or {@code null} for the defaults
     */
    public PropDNFCover(CoverData data, IntVar[][] theta, IntVar[] active, IntVar pos, IntVar neg,
                        IntVar[] posRule, IntVar[] negRule, Options options) {
        super(scope(theta, active, pos, neg, posRule, negRule), PropagatorPriority.CUBIC, false);
        this.data = data;
        this.nbRules = theta.length;
        this.nbLits = data.nbLiterals();
        if (nbRules == 0) {
            throw new IllegalArgumentException("DNFCover needs at least one rule");
        }
        for (IntVar[] row : theta) {
            if (row.length != nbLits) {
                throw new IllegalArgumentException("each rule needs " + nbLits + " parameter variables");
            }
        }
        if (active != null && active.length != nbRules) {
            throw new IllegalArgumentException("active must have one variable per rule");
        }
        if (posRule != null && posRule.length != nbRules || negRule != null && negRule.length != nbRules) {
            throw new IllegalArgumentException("per-rule count arrays must have one variable per rule");
        }
        this.theta = theta;
        this.active = active;
        this.pos = pos;
        this.neg = neg;
        this.posRule = posRule;
        this.negRule = negRule;
        this.options = options == null ? Options.defaults() : options;
        this.top = new int[nbLits];
        for (int j = 0; j < nbLits; j++) {
            top[j] = data.top(j);
        }
        int w = data.nbWords();
        this.kr = new long[nbRules][w];
        this.ev = new long[nbRules][w];
        this.krCore = new long[nbRules][w];
        this.krOthers = new long[nbRules][w];
        this.evOthers = new long[nbRules][w];
        this.krAll = new long[w];
        this.evAll = new long[w];
        this.pre = new long[nbLits + 1][w];
        this.suf = new long[nbLits + 1][w];
        this.loo = new long[w];
        this.diff = new long[w];
        this.tmp = new long[w];
        this.list = new int[nbLits];
        this.posInList = new int[nbLits];
        this.thetaLb = new int[nbLits];
        this.thetaUb = new int[nbLits];
        this.free = new int[data.nbBags()];
    }

    private static IntVar[] scope(IntVar[][] theta, IntVar[] active, IntVar pos, IntVar neg,
                                  IntVar[] posRule, IntVar[] negRule) {
        Set<IntVar> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        List<IntVar> vars = new ArrayList<>();
        for (IntVar[] row : theta) {
            for (IntVar v : row) {
                add(v, seen, vars);
            }
        }
        if (active != null) {
            for (IntVar v : active) {
                add(v, seen, vars);
            }
        }
        add(pos, seen, vars);
        add(neg, seen, vars);
        if (posRule != null) {
            for (IntVar v : posRule) {
                add(v, seen, vars);
            }
        }
        if (negRule != null) {
            for (IntVar v : negRule) {
                add(v, seen, vars);
            }
        }
        return vars.toArray(new IntVar[0]);
    }

    private static void add(IntVar v, Set<IntVar> seen, List<IntVar> vars) {
        if (v == null) {
            throw new IllegalArgumentException("null variable in DNFCover scope");
        }
        if (seen.add(v)) {
            vars.add(v);
        }
    }

    // ------------------------------------------------------------------ propagation

    @Override
    public void propagate(int evtmask) throws ContradictionException {
        nbCalls++;
        for (int k = 0; k < nbRules; k++) {
            for (int j = 0; j < nbLits; j++) {
                theta[k][j].updateBounds(0, top[j], this);
            }
            if (active != null) {
                active[k].updateBounds(0, 1, this);
            }
        }
        boolean changed;
        do {
            changed = pass();
        } while (changed && options.fixpoint);
        if (changed) {
            // single-pass mode: the pass may have changed parameter domains after the counts were bounded; Choco
            // does not re-run a propagator on its own events, so bring the counts up to date (no more filtering)
            countBounds();
        }
    }

    private boolean possiblyActive(int k) {
        return active == null || active[k].getUB() >= 1;
    }

    private boolean surelyActive(int k) {
        return active == null || active[k].getLB() >= 1;
    }

    /** One filtering pass; returns true iff some domain changed. */
    private boolean pass() throws ContradictionException {
        nbPasses++;
        boolean changed = countBounds();
        // activation and parameters
        for (int k = 0; k < nbRules; k++) {
            if (active != null && !active[k].isInstantiated()) {
                changed |= filterActivation(k);
            }
            if (possiblyActive(k)) {
                changed |= filterRule(k);
            }
        }
        return changed;
    }

    /**
     * Computes the kernels and envelopes of the rules and of the union from the current domains and bounds the
     * count variables; returns true iff a count domain changed.
     */
    private boolean countBounds() throws ContradictionException {
        boolean changed = false;
        for (int k = 0; k < nbRules; k++) {
            if (possiblyActive(k)) {
                conjunction(k, false, ev[k]);
            } else {
                Bits.clearAll(ev[k]);
            }
            conjunction(k, true, krCore[k]);
            if (surelyActive(k)) {
                Bits.copy(krCore[k], kr[k]);
            } else {
                Bits.clearAll(kr[k]);
            }
        }
        others(ev, evOthers, evAll);
        others(kr, krOthers, krAll);
        changed |= update(pos, data.posWeight(krAll), data.posWeight(evAll));
        changed |= update(neg, data.negWeight(krAll), data.negWeight(evAll));
        for (int k = 0; k < nbRules; k++) {
            if (posRule != null) {
                changed |= update(posRule[k], data.posWeight(kr[k]), data.posWeight(ev[k]));
            }
            if (negRule != null) {
                changed |= update(negRule[k], data.negWeight(kr[k]), data.negWeight(ev[k]));
            }
        }
        return changed;
    }

    private boolean update(IntVar x, int lb, int ub) throws ContradictionException {
        boolean c = x.updateBounds(lb, ub, this);
        if (c) {
            nbBoundUpdates++;
        }
        return c;
    }

    /** {@code dst} = conjunction of the literal covers of rule {@code k} at lower ({@code atLb}) or upper bounds. */
    private void conjunction(int k, boolean atLb, long[] dst) {
        Bits.copy(data.allExamples(), dst);
        for (int j = 0; j < nbLits; j++) {
            int v = atLb ? theta[k][j].getLB() : theta[k][j].getUB();
            if (v < top[j]) {
                Bits.and(dst, data.cover(j, v));
            }
        }
    }

    /** {@code others[k]} = union of {@code sets[k']} for {@code k' ≠ k}; {@code all} = union of every set. */
    private void others(long[][] sets, long[][] others, long[] all) {
        // prefix unions in others[k], then a running suffix union in 'tmp'
        Bits.clearAll(others[0]);
        for (int k = 1; k < nbRules; k++) {
            Bits.or(others[k - 1], sets[k - 1], others[k]);
        }
        Bits.or(others[nbRules - 1], sets[nbRules - 1], all);
        Bits.clearAll(tmp);
        for (int k = nbRules - 1; k >= 0; k--) {
            Bits.or(others[k], tmp);
            Bits.or(tmp, sets[k]);
        }
    }

    // ------------------------------------------------------------------ activation

    private boolean filterActivation(int k) throws ContradictionException {
        boolean mustBeActive = false;
        boolean mustBeInactive = false;
        if (options.envelopeRules) {
            // without rule k the counts can reach at most the weight of the other envelopes, and 0 for P_k, N_k
            if (pos.getLB() > data.posWeight(evOthers[k]) || neg.getLB() > data.negWeight(evOthers[k])) {
                mustBeActive = true;
            }
            if (posRule != null && posRule[k].getLB() > 0 || negRule != null && negRule[k].getLB() > 0) {
                mustBeActive = true;
            }
        }
        if (options.kernelRules) {
            // with rule k active the counts are at least the weight of its kernel joined with the other kernels
            Bits.or(krOthers[k], krCore[k], tmp);
            if (data.negWeight(tmp) > neg.getUB() || data.posWeight(tmp) > pos.getUB()) {
                mustBeInactive = true;
            }
            if (posRule != null && data.posWeight(krCore[k]) > posRule[k].getUB()
                    || negRule != null && data.negWeight(krCore[k]) > negRule[k].getUB()) {
                mustBeInactive = true;
            }
        }
        boolean c = false;
        if (mustBeActive) {
            c |= active[k].updateLowerBound(1, this);
        }
        if (mustBeInactive) {
            c |= active[k].updateUpperBound(0, this);
        }
        if (c) {
            nbBoundUpdates++;
        }
        return c;
    }

    // ------------------------------------------------------------------ parameters

    private boolean filterRule(int k) throws ContradictionException {
        boolean changed = false;
        boolean anyFree = false;
        for (int j = 0; j < nbLits; j++) {
            thetaLb[j] = theta[k][j].getLB();
            thetaUb[j] = theta[k][j].getUB();
            anyFree |= thetaLb[j] < thetaUb[j];
        }
        if (!anyFree) {
            return false;
        }
        if (options.envelopeRules) {
            changed |= envelopeRules(k);
        }
        if (options.kernelRules && surelyActive(k)) {
            for (int j = 0; j < nbLits; j++) {
                thetaLb[j] = theta[k][j].getLB();
                thetaUb[j] = theta[k][j].getUB();
            }
            changed |= kernelRules(k);
        }
        return changed;
    }

    /**
     * Prefix/suffix conjunctions over the literals of rule {@code k} whose chosen bound is not {@code top}.
     * Afterwards the conjunction of every literal except {@code j} is {@code pre[i] ∩ suf[i+1]} if
     * {@code posInList[j] = i ≥ 0}, and {@code pre[size]} otherwise. Returns the size of the list.
     */
    private int prefixSuffix(int[] bound) {
        int size = 0;
        for (int j = 0; j < nbLits; j++) {
            if (bound[j] < top[j]) {
                posInList[j] = size;
                list[size++] = j;
            } else {
                posInList[j] = -1;
            }
        }
        Bits.copy(data.allExamples(), pre[0]);
        for (int i = 0; i < size; i++) {
            Bits.and(pre[i], data.cover(list[i], bound[list[i]]), pre[i + 1]);
        }
        Bits.copy(data.allExamples(), suf[size]);
        for (int i = size - 1; i >= 0; i--) {
            Bits.and(suf[i + 1], data.cover(list[i], bound[list[i]]), suf[i]);
        }
        return size;
    }

    /** {@code loo} = conjunction of every literal of the rule except {@code j} (after {@link #prefixSuffix}). */
    private void leaveOneOut(int j, int size) {
        int i = posInList[j];
        if (i < 0) {
            Bits.copy(pre[size], loo);
        } else {
            Bits.and(pre[i], suf[i + 1], loo);
        }
    }

    /** Raises lower bounds: some completion with Θ[k][j] = v must still reach every count lower bound. */
    private boolean envelopeRules(int k) throws ContradictionException {
        int needPos = pos.getLB() - data.posWeight(evOthers[k]);
        int needNeg = neg.getLB() - data.negWeight(evOthers[k]);
        int needPosRule = posRule == null ? 0 : posRule[k].getLB();
        int needNegRule = negRule == null ? 0 : negRule[k].getLB();
        if (needPos <= 0 && needNeg <= 0 && needPosRule <= 0 && needNegRule <= 0) {
            return false;
        }
        // bags that the other rules' envelopes do not meet: only they can add positive weight (with bags)
        nFree = needPos > 0 ? data.freeBags(evOthers[k], free) : 0;
        // quick exact skip: the kernel of rule k is contained in every set tested at v = lb, so if it already
        // reaches every lower bound, no value can be removed (the conditions only get easier as v grows)
        Bits.andNot(krCore[k], evOthers[k], diff);
        if ((needPos <= 0 || data.posGain(diff, free, nFree) >= needPos)
                && (needNeg <= 0 || data.negWeight(diff) >= needNeg)
                && (needPosRule <= 0 || data.posWeight(krCore[k]) >= needPosRule)
                && (needNegRule <= 0 || data.negWeight(krCore[k]) >= needNegRule)) {
            return false;
        }
        int size = prefixSuffix(thetaUb);
        boolean changed = false;
        for (int j = 0; j < nbLits; j++) {
            int lb = thetaLb[j];
            int ub = thetaUb[j];
            if (lb == ub) {
                continue;
            }
            leaveOneOut(j, size);
            Bits.andNot(loo, evOthers[k], diff);
            // smallest v in [lb, ub] satisfying every envelope condition
            int lo = lb;
            int hi = ub + 1; // hi = candidate answer, ub + 1 means none
            if (envelopeOk(j, lb, needPos, needNeg, needPosRule, needNegRule)) {
                continue;
            }
            lo = lb + 1;
            while (lo < hi) {
                int mid = (lo + hi) >>> 1;
                if (envelopeOk(j, mid, needPos, needNeg, needPosRule, needNegRule)) {
                    hi = mid;
                } else {
                    lo = mid + 1;
                }
            }
            if (theta[k][j].updateLowerBound(hi, this)) {
                changed = true;
                nbBoundUpdates++;
            }
        }
        return changed;
    }

    private boolean envelopeOk(int j, int v, int needPos, int needNeg, int needPosRule, int needNegRule) {
        long[] c = data.cover(j, v);
        if (needPos > 0 && data.posGainAnd(diff, c, free, nFree) < needPos) {
            return false;
        }
        if (needNeg > 0 && data.negWeightAnd(diff, c) < needNeg) {
            return false;
        }
        if (needPosRule > 0 && data.posWeightAnd(loo, c) < needPosRule) {
            return false;
        }
        return needNegRule <= 0 || data.negWeightAnd(loo, c) >= needNegRule;
    }

    /** Lowers upper bounds: with Θ[k][j] = v and every other parameter at its lower bound, no count upper bound may
     * be exceeded. Only called when rule {@code k} is surely active. */
    private boolean kernelRules(int k) throws ContradictionException {
        int roomNeg = neg.getUB() - data.negWeight(krOthers[k]);
        int roomPos = pos.getUB() - data.posWeight(krOthers[k]);
        int roomNegRule = negRule == null ? Integer.MAX_VALUE : negRule[k].getUB();
        int roomPosRule = posRule == null ? Integer.MAX_VALUE : posRule[k].getUB();
        // a bound can only be exceeded if it is below the total weight
        boolean usefulNeg = neg.getUB() < data.totalNeg();
        boolean usefulPos = pos.getUB() < data.totalPos();
        boolean usefulNegRule = roomNegRule < data.totalNeg();
        boolean usefulPosRule = roomPosRule < data.totalPos();
        if (!usefulNeg && !usefulPos && !usefulNegRule && !usefulPosRule) {
            return false;
        }
        nFree = usefulPos ? data.freeBags(krOthers[k], free) : 0;
        // quick exact skip: every set tested at v = ub is contained in the envelope of rule k, so if the envelope
        // exceeds no upper bound, no value can be removed (the conditions only get easier as v decreases)
        Bits.andNot(ev[k], krOthers[k], diff);
        if ((!usefulNeg || data.negWeight(diff) <= roomNeg)
                && (!usefulPos || data.posGain(diff, free, nFree) <= roomPos)
                && (!usefulNegRule || data.negWeight(ev[k]) <= roomNegRule)
                && (!usefulPosRule || data.posWeight(ev[k]) <= roomPosRule)) {
            return false;
        }
        int size = prefixSuffix(thetaLb);
        boolean changed = false;
        for (int j = 0; j < nbLits; j++) {
            int lb = thetaLb[j];
            int ub = thetaUb[j];
            if (lb == ub) {
                continue;
            }
            leaveOneOut(j, size);
            Bits.andNot(loo, krOthers[k], diff);
            if (kernelOk(j, ub, roomNeg, roomPos, roomNegRule, roomPosRule, usefulNeg, usefulPos,
                    usefulNegRule, usefulPosRule)) {
                continue;
            }
            // largest v in [lb, ub - 1] satisfying every kernel condition, lb - 1 if none
            int lo = lb - 1;
            int hi = ub - 1;
            while (lo < hi) {
                int mid = (lo + hi + 1) >>> 1;
                if (kernelOk(j, mid, roomNeg, roomPos, roomNegRule, roomPosRule, usefulNeg, usefulPos,
                        usefulNegRule, usefulPosRule)) {
                    lo = mid;
                } else {
                    hi = mid - 1;
                }
            }
            if (theta[k][j].updateUpperBound(lo, this)) {
                changed = true;
                nbBoundUpdates++;
            }
        }
        return changed;
    }

    private boolean kernelOk(int j, int v, int roomNeg, int roomPos, int roomNegRule, int roomPosRule,
                             boolean usefulNeg, boolean usefulPos, boolean usefulNegRule, boolean usefulPosRule) {
        long[] c = data.cover(j, v);
        if (usefulNeg && data.negWeightAnd(diff, c) > roomNeg) {
            return false;
        }
        if (usefulPos && data.posGainAnd(diff, c, free, nFree) > roomPos) {
            return false;
        }
        if (usefulNegRule && data.negWeightAnd(loo, c) > roomNegRule) {
            return false;
        }
        return !usefulPosRule || data.posWeightAnd(loo, c) <= roomPosRule;
    }

    // ------------------------------------------------------------------ entailment

    @Override
    public ESat isEntailed() {
        for (int k = 0; k < nbRules; k++) {
            for (int j = 0; j < nbLits; j++) {
                if (theta[k][j].getLB() > top[j] || theta[k][j].getUB() < 0) {
                    return ESat.FALSE;
                }
            }
        }
        long[][] kSets = new long[nbRules][];
        long[][] eSets = new long[nbRules][];
        long[] kAll = new long[data.nbWords()];
        long[] eAll = new long[data.nbWords()];
        boolean fixed = true;
        for (int k = 0; k < nbRules; k++) {
            long[] a = new long[data.nbWords()];
            long[] b = new long[data.nbWords()];
            conjunction(k, true, a);
            conjunction(k, false, b);
            kSets[k] = surelyActive(k) ? a : new long[data.nbWords()];
            eSets[k] = possiblyActive(k) ? b : new long[data.nbWords()];
            Bits.or(kAll, kSets[k]);
            Bits.or(eAll, eSets[k]);
            fixed &= active == null || active[k].isInstantiated();
            for (int j = 0; j < nbLits; j++) {
                fixed &= theta[k][j].isInstantiated();
            }
        }
        ESat r = check(pos, data.posWeight(kAll), data.posWeight(eAll), fixed);
        r = and(r, check(neg, data.negWeight(kAll), data.negWeight(eAll), fixed));
        for (int k = 0; k < nbRules && r != ESat.FALSE; k++) {
            if (posRule != null) {
                r = and(r, check(posRule[k], data.posWeight(kSets[k]), data.posWeight(eSets[k]), fixed));
            }
            if (negRule != null) {
                r = and(r, check(negRule[k], data.negWeight(kSets[k]), data.negWeight(eSets[k]), fixed));
            }
        }
        return r;
    }

    private static ESat check(IntVar x, int min, int max, boolean fixed) {
        if (x.nextValue(min - 1) > max) {
            return ESat.FALSE;
        }
        if (fixed && x.isInstantiatedTo(min)) {
            return ESat.TRUE;
        }
        return ESat.UNDEFINED;
    }

    private static ESat and(ESat a, ESat b) {
        if (a == ESat.FALSE || b == ESat.FALSE) {
            return ESat.FALSE;
        }
        if (a == ESat.TRUE && b == ESat.TRUE) {
            return ESat.TRUE;
        }
        return ESat.UNDEFINED;
    }

    // ------------------------------------------------------------------ statistics

    /** Number of calls to {@link #propagate(int)}. */
    public long nbCalls() {
        return nbCalls;
    }

    /** Number of filtering passes (≥ number of calls when the fixpoint loop iterates). */
    public long nbPasses() {
        return nbPasses;
    }

    /** Number of bound updates that changed a domain. */
    public long nbBoundUpdates() {
        return nbBoundUpdates;
    }

    public CoverData data() {
        return data;
    }
}
