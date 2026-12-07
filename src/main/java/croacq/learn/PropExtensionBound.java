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
 * Extension bound for one rule: a lower bound on the objective of {@link DNFLearner} with a single rule that is exact
 * in the choice and the threshold of one more literal (not part of the semantics of {@code DNFCover}).
 *
 * <p>The objective is {@code −fn·P + fp·N + lit·len + rule·active}. With {@code F} the surely used literals
 * ({@code ub Θ_j < top_j}, {@code f = |F|}), {@code O} the optional ones ({@code lb Θ_j < top_j = ub Θ_j}),
 * {@code E = ∩_{j∈F} cov_j(ub Θ_j)} and {@code K0 = ∩_{j∈F} cov_j(lb Θ_j)}, every completion of an active rule that
 * uses {@code t} literals of {@code O} has a cover {@code C} with {@code K0 ∩ X ⊆ C ⊆ E ∩ X}, {@code X} the cover of
 * those {@code t} literals. So its objective is at least
 * <pre>
 *   t = 0:  −fn·w⁺(E) + fp·w⁻(K0) + lit·f + rule
 *   t = 1:  min_{j∈O} min_{lb Θ_j ≤ v < top_j} −fn·w⁺(E ∩ cov_j(v)) + fp·w⁻(K0 ∩ cov_j(v)) + lit·(f + 1) + rule
 *   t ≥ 2:  −fn·w⁺(E) + min_{2 ≤ t ≤ T} fp·max(w⁻(Kn), w⁻(E) − Σ_{j∈F} cap_j − S_t) + lit·(f + t) + rule
 * </pre>
 * where the t ≥ 2 case is the exclusion bound of {@link PropExclusionBound} ({@code Kn} the full kernel,
 * {@code cap_j = w⁻(E \ cov_j(lb Θ_j))}, {@code S_t} the sum of the t largest capacities of {@code O},
 * {@code T = min(|O|, maxLen − f)}). The t = 1 case is computed for every optional literal by one sweep over its entry
 * indices (the positives of {@code E} and the negatives of {@code K0} bucketed by entry index, prefix sums), in
 * O(|O|·(m + d)); it is exact when the parameters of {@code F} are fixed and at most one more literal fits. The bound
 * is the minimum over the cases (and 0, the objective of the inactive rule, while the rule may be inactive, i.e. has
 * no surely used literal: {@link DNFLearner} posts "used ⇒ active"). The cheap
 * cases are computed first, and the sweeps are skipped as soon as the bound cannot exceed the current lower bound of the
 * objective.
 */
public final class PropExtensionBound extends Propagator<IntVar> {

    private final CoverData data;
    private final IntVar[] theta;
    private final IntVar active;
    private final IntVar objective;
    private final long fnWeight;
    private final long fpWeight;
    private final long literalWeight;
    private final long ruleWeight;
    private final int maxLen;
    private final int nbLits;
    private final int[] top;
    private final long[] envelope;
    private final long[] kernel0;
    private final long[] kernel;
    private final long[] caps;
    private final long[] bucketPos;
    private final long[] bucketNeg;

    /**
     * @param theta     parameters of the single rule
     * @param active    its activation variable (null: always active)
     * @param objective {@code −fn·P + fp·N + lit·len + rule·active}
     * @param maxLen    maximum number of literals, or {@code Integer.MAX_VALUE}
     */
    public PropExtensionBound(CoverData data, IntVar[] theta, IntVar active, IntVar objective, long fnWeight,
                              long fpWeight, long literalWeight, long ruleWeight, int maxLen) {
        super(vars(theta, active, objective), PropagatorPriority.QUADRATIC, false);
        if (data.nbBags() > 0) {
            throw new IllegalArgumentException("bags (multiple-instance positives) are not supported here");
        }
        this.data = data;
        this.theta = theta;
        this.active = active;
        this.objective = objective;
        this.fnWeight = fnWeight;
        this.fpWeight = fpWeight;
        this.literalWeight = literalWeight;
        this.ruleWeight = ruleWeight;
        this.maxLen = maxLen;
        this.nbLits = data.nbLiterals();
        this.top = new int[nbLits];
        int maxTop = 1;
        for (int j = 0; j < nbLits; j++) {
            top[j] = data.top(j);
            maxTop = Math.max(maxTop, top[j]);
        }
        int w = data.nbWords();
        this.envelope = new long[w];
        this.kernel0 = new long[w];
        this.kernel = new long[w];
        this.caps = new long[nbLits];
        this.bucketPos = new long[maxTop + 1];
        this.bucketNeg = new long[maxTop + 1];
    }

    private static IntVar[] vars(IntVar[] theta, IntVar active, IntVar objective) {
        IntVar[] v = new IntVar[theta.length + (active == null ? 0 : 1) + 1];
        System.arraycopy(theta, 0, v, 0, theta.length);
        int i = theta.length;
        if (active != null) {
            v[i++] = active;
        }
        v[i] = objective;
        return v;
    }

    /**
     * Lower bound on the objective; stops early (returning a value at most {@code floor}) once it cannot exceed
     * {@code floor}. {@code floor = Long.MIN_VALUE} computes the exact bound of the class comment.
     */
    long bound(long floor) {
        if (active != null && active.getUB() == 0) {
            return 0; // inactive: nothing covered, no literal
        }
        Bits.copy(data.allExamples(), envelope);
        Bits.copy(data.allExamples(), kernel0);
        int surely = 0;
        for (int j = 0; j < nbLits; j++) {
            int ub = theta[j].getUB();
            if (ub < top[j]) {
                Bits.and(envelope, data.cover(j, ub));
                Bits.and(kernel0, data.cover(j, theta[j].getLB()));
                surely++;
            }
        }
        // a used literal makes the rule active (canonical form of DNFLearner: used => active)
        long inactive = active != null && active.getLB() == 0 && surely == 0 ? 0 : Long.MAX_VALUE;
        Bits.copy(kernel0, kernel);
        for (int j = 0; j < nbLits; j++) {
            int lb = theta[j].getLB();
            if (lb < top[j] && theta[j].getUB() >= top[j]) {
                Bits.and(kernel, data.cover(j, lb));
            }
        }
        long posEnvelope = data.posWeight(envelope);
        long negEnvelope = data.negWeight(envelope);
        long base = -fnWeight * posEnvelope + ruleWeight;
        // t = 0
        long best = Math.min(inactive, base + fpWeight * data.negWeight(kernel0) + literalWeight * surely);
        int room = maxLen == Integer.MAX_VALUE ? Integer.MAX_VALUE : maxLen - surely;
        // t >= 2: exclusion capacities
        long capSurely = 0;
        int nbOptional = 0;
        for (int j = 0; j < nbLits; j++) {
            int lb = theta[j].getLB();
            if (lb >= top[j]) {
                continue;
            }
            int ub = theta[j].getUB();
            if (ub < top[j] && lb == ub) {
                continue;
            }
            long cap = negEnvelope - data.negWeightAnd(envelope, data.cover(j, lb));
            if (ub < top[j]) {
                capSurely += cap;
            } else {
                caps[nbOptional++] = cap;
            }
        }
        int maxT = Math.min(nbOptional, room);
        if (maxT >= 2) {
            Arrays.sort(caps, 0, nbOptional);
            long negKernel = data.negWeight(kernel);
            long excluded = capSurely + caps[nbOptional - 1];
            for (int t = 2; t <= maxT; t++) {
                excluded += caps[nbOptional - t];
                long remaining = Math.max(negKernel, negEnvelope - excluded);
                best = Math.min(best, base + fpWeight * remaining + literalWeight * (surely + t));
                if (remaining == negKernel) {
                    break;
                }
            }
        }
        if (best <= floor || room < 1) {
            return best;
        }
        // t = 1: one sweep per optional literal
        long cost1 = ruleWeight + literalWeight * (surely + 1L);
        if (cost1 - fnWeight * posEnvelope >= best) {
            return best; // even keeping every positive of E and no negative, one more literal does not beat best
        }
        for (int j = 0; j < nbLits; j++) {
            int lb = theta[j].getLB();
            if (lb >= top[j] || theta[j].getUB() < top[j]) {
                continue; // not optional
            }
            Arrays.fill(bucketPos, 0, top[j] + 1, 0);
            Arrays.fill(bucketNeg, 0, top[j] + 1, 0);
            for (int w = 0; w < envelope.length; w++) {
                long bits = envelope[w];
                while (bits != 0) {
                    int e = (w << 6) + Long.numberOfTrailingZeros(bits);
                    bucketPos[data.literal(j).entry(e)] += data.weightPos(e);
                    bits &= bits - 1;
                }
                bits = kernel0[w];
                while (bits != 0) {
                    int e = (w << 6) + Long.numberOfTrailingZeros(bits);
                    bucketNeg[data.literal(j).entry(e)] += data.weightNeg(e);
                    bits &= bits - 1;
                }
            }
            long p = 0;
            long q = 0;
            for (int v = 0; v < top[j]; v++) {
                p += bucketPos[v];
                q += bucketNeg[v];
                if (v >= lb) {
                    best = Math.min(best, cost1 - fnWeight * p + fpWeight * q);
                }
            }
            if (best <= floor) {
                return best;
            }
        }
        return best;
    }

    @Override
    public void propagate(int evtmask) throws ContradictionException {
        long b = bound(objective.getLB());
        if (b > objective.getLB()) {
            if (b > Integer.MAX_VALUE) {
                fails();
            }
            objective.updateLowerBound((int) b, this);
        }
    }

    @Override
    public ESat isEntailed() {
        if (!isCompletelyInstantiated()) {
            return ESat.UNDEFINED;
        }
        return objective.getValue() >= bound(Long.MIN_VALUE) ? ESat.TRUE : ESat.FALSE;
    }
}
