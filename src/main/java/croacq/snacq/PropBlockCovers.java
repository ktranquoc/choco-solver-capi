package croacq.snacq;

import croacq.cover.Bits;
import croacq.cover.CoverData;
import org.chocosolver.solver.constraints.Propagator;
import org.chocosolver.solver.constraints.PropagatorPriority;
import org.chocosolver.solver.exception.ContradictionException;
import org.chocosolver.solver.variables.IntVar;
import org.chocosolver.util.ESat;

import java.util.ArrayList;
import java.util.List;

/**
 * The DNF given by {@code (theta, active)} covers a set of examples different from every blocked set (native
 * version of {@code pychoco_mining.snacq.committee.PropBlockCovers}).
 *
 * <p>Covers are monotone in the parameters: with Ker the union of the covers of the surely active rules at the lower
 * bounds of their parameters and Env the union of the covers of the possibly active rules at the upper bounds, every
 * completion covers a set S with Ker &sube; S &sube; Env. The propagator fails when Ker = Env is blocked and is
 * entailed when no blocked set B satisfies Ker &sube; B &sube; Env. With a mask, covers are compared on the masked
 * examples only (the blocked sets are projected on it).</p>
 */
public final class PropBlockCovers extends Propagator<IntVar> {

    private final CoverData data;
    private final IntVar[][] theta;
    private final IntVar[] active;
    private final long[][] blocked;
    private final long[] mask;
    private final int nbRules;
    private final int nbLits;
    private final long[] ker;
    private final long[] env;
    private final long[] tmp;
    private final int[] val;

    /**
     * @param active  activity of the rules, or null (every rule active)
     * @param blocked blocked covers (bitsets over the examples)
     * @param mask    examples on which covers are compared, or null for all
     */
    public PropBlockCovers(CoverData data, IntVar[][] theta, IntVar[] active, long[][] blocked, long[] mask) {
        super(scope(theta, active), PropagatorPriority.QUADRATIC, false);
        this.data = data;
        this.theta = theta;
        this.active = active;
        this.nbRules = theta.length;
        this.nbLits = data.nbLiterals();
        int w = data.nbWords();
        this.mask = mask;
        this.blocked = new long[blocked.length][w];
        for (int b = 0; b < blocked.length; b++) {
            Bits.copy(blocked[b], this.blocked[b]);
            if (mask != null) {
                Bits.and(this.blocked[b], mask);
            }
        }
        this.ker = new long[w];
        this.env = new long[w];
        this.tmp = new long[w];
        this.val = new int[nbLits];
    }

    private static IntVar[] scope(IntVar[][] theta, IntVar[] active) {
        List<IntVar> l = new ArrayList<>();
        for (IntVar[] row : theta) {
            for (IntVar v : row) {
                l.add(v);
            }
        }
        if (active != null) {
            for (IntVar v : active) {
                l.add(v);
            }
        }
        return l.toArray(new IntVar[0]);
    }

    private void bounds() {
        Bits.clearAll(ker);
        Bits.clearAll(env);
        for (int k = 0; k < nbRules; k++) {
            if (active != null && active[k].getUB() < 1) {
                continue;
            }
            for (int j = 0; j < nbLits; j++) {
                val[j] = theta[k][j].getUB();
            }
            Bits.or(env, data.conjunctionCover(val, tmp));
            if (active == null || active[k].getLB() >= 1) {
                for (int j = 0; j < nbLits; j++) {
                    val[j] = theta[k][j].getLB();
                }
                Bits.or(ker, data.conjunctionCover(val, tmp));
            }
        }
        if (mask != null) {
            Bits.and(ker, mask);
            Bits.and(env, mask);
        }
    }

    @Override
    public void propagate(int evtmask) throws ContradictionException {
        bounds();
        boolean fixed = java.util.Arrays.equals(ker, env);
        boolean entailed = true;
        for (long[] b : blocked) {
            if (Bits.subset(ker, b) && Bits.subset(b, env)) {
                if (fixed) {
                    fails();
                }
                entailed = false;
            }
        }
        if (entailed) {
            setPassive();
        }
    }

    @Override
    public ESat isEntailed() {
        bounds();
        boolean fixed = java.util.Arrays.equals(ker, env);
        boolean any = false;
        for (long[] b : blocked) {
            if (Bits.subset(ker, b) && Bits.subset(b, env)) {
                if (fixed) {
                    return ESat.FALSE;
                }
                any = true;
            }
        }
        return any ? ESat.UNDEFINED : ESat.TRUE;
    }
}
