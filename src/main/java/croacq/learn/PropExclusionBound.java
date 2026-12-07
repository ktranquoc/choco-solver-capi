package croacq.learn;

import croacq.cover.Bits;
import croacq.cover.CoverData;
import org.chocosolver.solver.constraints.Propagator;
import org.chocosolver.solver.constraints.PropagatorPriority;
import org.chocosolver.solver.exception.ContradictionException;
import org.chocosolver.solver.variables.IntVar;
import org.chocosolver.util.ESat;

import java.util.Arrays;

/**
 * Exclusion bound: a lower bound on the objective of {@link DNFLearner} that couples the negatives a rule still
 * covers with the literals it needs to exclude them (not part of the semantics of {@code DNFCover}).
 *
 * <p>The objective is {@code −fn·P + fp·FP + lit·L + rule·R}. The bounds that {@link croacq.cover.PropDNFCover} and the
 * literal counts give it are optimistic twice over for a literal whose use is not decided: the kernel assumes that
 * the literal is used at its tightest threshold (it excludes negatives) while the literal count assumes that it is
 * not used (it costs nothing). For a surely active rule {@code k}, let {@code E} be its envelope (every parameter at
 * its upper bound), {@code Kn} its kernel (every parameter at its lower bound), {@code F} its surely used literals
 * ({@code ub Θ_j < top_j}), {@code O} its optional literals ({@code lb Θ_j < top_j = ub Θ_j}), and
 * {@code cap_j = w⁻(E \ cov_j(lb Θ_j))} the exclusion capacity of a literal {@code j ∈ F ∪ O}. A completion that uses
 * {@code t} literals of {@code O} has a cover {@code C} with {@code Kn ⊆ C ⊆ E}, and every negative of {@code E \ C}
 * is excluded by one of its used literals {@code j}, at a threshold at least {@code lb Θ_j}, hence lies in
 * {@code E \ cov_j(lb Θ_j)}. So
 * <pre>
 *   w⁻(C) ≥ max( w⁻(Kn), w⁻(E) − Σ_{j∈F} cap_j − S_t ),   len_k = |F| + t,
 *   fp·N_k + lit·len_k ≥ min_{0 ≤ t ≤ T} fp·max( w⁻(Kn), w⁻(E) − Σ_{j∈F} cap_j − S_t ) + lit·(|F| + t)   =: bound_k
 * </pre>
 * where {@code S_t} is the sum of the {@code t} largest capacities of {@code O} and {@code T = |O|} (at most
 * {@code maxLen − |F|}). Under the Hamming loss ({@code FP = Σ_k N_k}), and under any loss with a single rule, the
 * rules' terms add up, and the propagator raises the lower bound of the objective to
 * {@code −fn·ub(P) + Σ_{k surely active} bound_k + rule·lb(R)} (a rule that may be inactive contributes 0). The
 * bound is at least the one of the separate counts (the term {@code t = 0} is at least {@code fp·w⁻(Kn) + lit·|F|}),
 * and higher by up to {@code lit} per rule when excluding the negatives of the envelope needs an optional literal.
 * One call costs {@code O(K·n·W·b + K·n·log n)} ({@code b} weight bit-slices).
 */
public final class PropExclusionBound extends Propagator<IntVar> {

    private final CoverData data;
    private final IntVar[][] theta;
    private final IntVar[] active;
    private final IntVar pos;
    private final IntVar objective;
    private final long fnWeight;
    private final long fpWeight;
    private final long literalWeight;
    private final long ruleWeight;
    private final int maxLen;
    private final int nbRules;
    private final int nbLits;
    private final int[] top;
    private final long[] envelope;
    private final long[] kernel;
    private final long[] caps;

    /**
     * @param theta     parameters {@code theta[k][j]}
     * @param active    activation variables, or null if every rule is active
     * @param pos       covered positive weight of the DNF ({@code P})
     * @param objective {@code −fn·P + fp·FP + lit·L + rule·R}
     * @param maxLen    maximum number of literals per rule, or {@code Integer.MAX_VALUE}
     */
    public PropExclusionBound(CoverData data, IntVar[][] theta, IntVar[] active, IntVar pos, IntVar objective,
                              long fnWeight, long fpWeight, long literalWeight, long ruleWeight, int maxLen) {
        super(vars(theta, active, pos, objective), PropagatorPriority.QUADRATIC, false);
        if (data.nbBags() > 0) {
            throw new IllegalArgumentException("bags (multiple-instance positives) are not supported here");
        }
        this.data = data;
        this.theta = theta;
        this.active = active;
        this.pos = pos;
        this.objective = objective;
        this.fnWeight = fnWeight;
        this.fpWeight = fpWeight;
        this.literalWeight = literalWeight;
        this.ruleWeight = ruleWeight;
        this.maxLen = maxLen;
        this.nbRules = theta.length;
        this.nbLits = data.nbLiterals();
        this.top = new int[nbLits];
        for (int j = 0; j < nbLits; j++) {
            top[j] = data.top(j);
        }
        this.envelope = new long[data.nbWords()];
        this.kernel = new long[data.nbWords()];
        this.caps = new long[nbLits];
    }

    private static IntVar[] vars(IntVar[][] theta, IntVar[] active, IntVar pos, IntVar objective) {
        int n = theta.length == 0 ? 0 : theta[0].length;
        IntVar[] v = new IntVar[theta.length * n + (active == null ? 0 : active.length) + 2];
        int i = 0;
        for (IntVar[] row : theta) {
            for (IntVar t : row) {
                v[i++] = t;
            }
        }
        if (active != null) {
            for (IntVar a : active) {
                v[i++] = a;
            }
        }
        v[i++] = pos;
        v[i] = objective;
        return v;
    }

    /** Lower bound on the objective from the current domains. */
    long bound() {
        long total = -fnWeight * pos.getUB();
        for (int k = 0; k < nbRules; k++) {
            if (active != null && active[k].getLB() == 0) {
                continue;
            }
            total += ruleWeight + ruleBound(k);
        }
        return total;
    }

    /** {@code bound_k} of the class comment for a surely active rule. */
    private long ruleBound(int k) {
        IntVar[] th = theta[k];
        Bits.copy(data.allExamples(), envelope);
        Bits.copy(data.allExamples(), kernel);
        int surely = 0;
        for (int j = 0; j < nbLits; j++) {
            int lb = th[j].getLB();
            int ub = th[j].getUB();
            if (ub < top[j]) {
                Bits.and(envelope, data.cover(j, ub));
                surely++;
            }
            if (lb < top[j]) {
                Bits.and(kernel, data.cover(j, lb));
            }
        }
        long negEnvelope = data.negWeight(envelope);
        long negKernel = data.negWeight(kernel);
        long capSurely = 0;
        int nbOptional = 0;
        for (int j = 0; j < nbLits; j++) {
            int lb = th[j].getLB();
            if (lb >= top[j]) {
                continue;
            }
            int ub = th[j].getUB();
            if (ub < top[j] && lb == ub) {
                continue; // fixed: excludes nothing more
            }
            long cap = negEnvelope - data.negWeightAnd(envelope, data.cover(j, lb));
            if (ub < top[j]) {
                capSurely += cap;
            } else {
                caps[nbOptional++] = cap;
            }
        }
        Arrays.sort(caps, 0, nbOptional);
        int maxT = Math.max(0, Math.min(nbOptional, maxLen == Integer.MAX_VALUE ? nbOptional : maxLen - surely));
        long best = Long.MAX_VALUE;
        long excluded = capSurely;
        for (int t = 0; ; t++) {
            long remaining = Math.max(negKernel, negEnvelope - excluded);
            best = Math.min(best, fpWeight * remaining + literalWeight * (surely + t));
            if (t == maxT || remaining == negKernel) {
                break; // more literals only add cost
            }
            excluded += caps[nbOptional - 1 - t]; // the (t+1)-th largest capacity
        }
        return best;
    }

    @Override
    public void propagate(int evtmask) throws ContradictionException {
        long b = bound();
        if (b > Integer.MAX_VALUE) {
            fails();
        }
        if (b > Integer.MIN_VALUE) {
            objective.updateLowerBound((int) b, this);
        }
    }

    @Override
    public ESat isEntailed() {
        if (!isCompletelyInstantiated()) {
            return ESat.UNDEFINED;
        }
        return objective.getValue() >= bound() ? ESat.TRUE : ESat.FALSE;
    }
}
