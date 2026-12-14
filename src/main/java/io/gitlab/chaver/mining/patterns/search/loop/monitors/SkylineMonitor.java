package io.gitlab.chaver.mining.patterns.search.loop.monitors;

import org.chocosolver.solver.constraints.Propagator;
import org.chocosolver.solver.constraints.PropagatorPriority;
import org.chocosolver.solver.exception.ContradictionException;
import org.chocosolver.solver.search.loop.monitors.IMonitorSolution;
import org.chocosolver.solver.variables.BoolVar;
import org.chocosolver.solver.variables.IntVar;
import org.chocosolver.util.ESat;

import java.util.ArrayList;
import java.util.List;

/**
 * Native skypattern monitor of the Python port of Choco-Mining (pychoco_mining.patterns): a Pareto maximizer of the
 * objectives with its archive, with the semantics of the port's SkypatternMonitor (itself that of chocotools'
 * IntParetoMaximizer). The propagator raises the lower bound of each objective so that no archived point dominates
 * the current solution; on every solution, the archived points it dominates are removed and it is added. Each archived
 * point keeps its objective values, the values of the recorded measure variables and the indices of the items set to
 * 1, which Python reads back to build its Pattern objects.
 */
public class SkylineMonitor extends Propagator<IntVar> implements IMonitorSolution {

    /** An archived solution. */
    public static final class Point {
        public final int[] obj;
        public final int[] record;
        public final int[] items;

        Point(int[] obj, int[] record, int[] items) {
            this.obj = obj;
            this.record = record;
            this.items = items;
        }
    }

    private final IntVar[] objectives;
    private final IntVar[] record;
    private final BoolVar[] items;
    private final boolean strict;
    private final List<Point> archive = new ArrayList<>();

    public SkylineMonitor(IntVar[] objectives, IntVar[] record, BoolVar[] items, boolean strict) {
        super(objectives, PropagatorPriority.QUADRATIC, false);
        this.objectives = objectives;
        this.record = record;
        this.items = items;
        this.strict = strict;
    }

    public List<Point> getArchive() {
        return archive;
    }

    /** 0: v1 does not dominate v2; 1: v1 is larger only on objective idx; 2: v1 is larger on another objective. */
    private int dominates(int[] v1, int[] v2, int idx) {
        int res = 0;
        for (int k = 0; k < objectives.length; k++) {
            if (v1[k] < v2[k]) {
                return 0;
            }
            if (v1[k] > v2[k]) {
                if (res == 0) {
                    res = 1;
                }
                if (k != idx) {
                    res = 2;
                }
            }
        }
        return res;
    }

    private void tightest(int idx) throws ContradictionException {
        int[] dp = new int[objectives.length];
        for (int k = 0; k < objectives.length; k++) {
            dp[k] = k == idx ? objectives[k].getLB() : objectives[k].getUB();
        }
        int best = Integer.MIN_VALUE;
        for (Point p : archive) {
            int dom = dominates(p.obj, dp, idx);
            if (dom > 0) {
                int candidate = (dom == 1 && !strict) ? p.obj[idx] : p.obj[idx] + 1;
                best = Math.max(best, candidate);
            }
        }
        if (best > Integer.MIN_VALUE) {
            objectives[idx].updateLowerBound(best, this);
        }
    }

    @Override
    public void propagate(int evtmask) throws ContradictionException {
        for (int i = 0; i < objectives.length; i++) {
            tightest(i);
        }
    }

    @Override
    public ESat isEntailed() {
        return ESat.UNDEFINED;
    }

    @Override
    public void onSolution() {
        int[] obj = new int[objectives.length];
        for (int k = 0; k < obj.length; k++) {
            obj[k] = objectives[k].getValue();
        }
        int[] rec = new int[record.length];
        for (int k = 0; k < rec.length; k++) {
            rec[k] = record[k].getValue();
        }
        int n = 0;
        for (BoolVar b : items) {
            if (b.getValue() == 1) {
                n++;
            }
        }
        int[] it = new int[n];
        n = 0;
        for (int i = 0; i < items.length; i++) {
            if (items[i].getValue() == 1) {
                it[n++] = i;
            }
        }
        archive.removeIf(p -> dominates(obj, p.obj, 0) > 0);
        archive.add(new Point(obj, rec, it));
    }
}
