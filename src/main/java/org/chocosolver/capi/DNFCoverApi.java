package org.chocosolver.capi;

import croacq.cover.CoverData;
import croacq.cover.DNFCover;
import croacq.cover.MonotoneLiteral;
import croacq.cover.PropDNFCover;
import croacq.learn.PropDominance;
import croacq.learn.PropExclusionBound;
import croacq.learn.PropExtensionBound;
import croacq.learn.SearchKind;
import croacq.snacq.PropBlockCovers;
import org.chocosolver.solver.Model;
import org.chocosolver.solver.constraints.Constraint;
import org.chocosolver.solver.variables.BoolVar;
import org.chocosolver.solver.variables.IntVar;
import org.graalvm.nativeimage.IsolateThread;
import org.graalvm.nativeimage.ObjectHandle;
import org.graalvm.nativeimage.ObjectHandles;
import org.graalvm.nativeimage.c.function.CEntryPoint;
import org.graalvm.nativeimage.c.type.CCharPointer;
import org.graalvm.nativeimage.c.type.CTypeConversion;

import java.math.BigInteger;

/**
 * C entry points to the Java DNFCover constraint (package {@code croacq.cover}) and to the propagators and search of
 * its learner (package {@code croacq.learn}), so that a Python model can post them instead of Python propagators.
 * A null handle stands for an absent optional argument (Python {@code None}).
 */
public class DNFCoverApi {

    private static final String API_PREFIX = "DNFCoverApi_";

    private static final ObjectHandles globalHandles = ObjectHandles.getGlobal();

    /**
     * The data of the constraint from a list of integers separated by spaces:
     * {@code m n B}, then for every literal {@code top} and its {@code m} entries, then the {@code m} positive
     * weights, the {@code m} negative weights, and for every bag its size, its examples and its weight.
     */
    @CEntryPoint(name = Constants.METHOD_PREFIX + API_PREFIX + "data")
    public static ObjectHandle data(IsolateThread thread, CCharPointer spec) {
        String[] tok = CTypeConversion.toJavaString(spec).trim().split("\\s+");
        int[] p = {0};
        int m = next(tok, p);
        int n = next(tok, p);
        int nbBags = next(tok, p);
        MonotoneLiteral[] lits = new MonotoneLiteral[n];
        for (int j = 0; j < n; j++) {
            int top = next(tok, p);
            int[] entry = new int[m];
            for (int e = 0; e < m; e++) {
                entry[e] = next(tok, p);
            }
            String[] labels = new String[top];
            for (int v = 0; v < top; v++) {
                labels[v] = "l" + j + "<=" + v;
            }
            lits[j] = MonotoneLiteral.of("l" + j, MonotoneLiteral.Kind.CUSTOM, top, entry, labels);
        }
        int[] wPos = new int[m];
        int[] wNeg = new int[m];
        for (int e = 0; e < m; e++) {
            wPos[e] = next(tok, p);
        }
        for (int e = 0; e < m; e++) {
            wNeg[e] = next(tok, p);
        }
        int[][] bags = new int[nbBags][];
        int[] wBag = new int[nbBags];
        for (int b = 0; b < nbBags; b++) {
            bags[b] = new int[next(tok, p)];
            for (int i = 0; i < bags[b].length; i++) {
                bags[b][i] = next(tok, p);
            }
            wBag[b] = next(tok, p);
        }
        return globalHandles.create(CoverData.of(lits, wPos, wNeg, bags, wBag));
    }

    private static int next(String[] tok, int[] p) {
        return Integer.parseInt(tok[p[0]++]);
    }

    /** The global DNFCover constraint; {@code flags}: bit 0 envelope rules, bit 1 kernel rules, bit 2 fixpoint. */
    @CEntryPoint(name = Constants.METHOD_PREFIX + API_PREFIX + "cover")
    public static ObjectHandle cover(IsolateThread thread, ObjectHandle dataHandle, ObjectHandle thetaHandle,
                                     ObjectHandle activeHandle, ObjectHandle posHandle, ObjectHandle negHandle,
                                     ObjectHandle posRuleHandle, ObjectHandle negRuleHandle, int flags) {
        CoverData data = globalHandles.get(dataHandle);
        IntVar[][] theta = globalHandles.get(thetaHandle);
        IntVar[] active = globalHandles.get(activeHandle);
        IntVar pos = globalHandles.get(posHandle);
        IntVar neg = globalHandles.get(negHandle);
        IntVar[] posRule = globalHandles.get(posRuleHandle);
        IntVar[] negRule = globalHandles.get(negRuleHandle);
        PropDNFCover.Options o = new PropDNFCover.Options();
        o.envelopeRules = (flags & 1) != 0;
        o.kernelRules = (flags & 2) != 0;
        o.fixpoint = (flags & 4) != 0;
        return globalHandles.create(new Constraint("DNFCover",
                new PropDNFCover(data, theta, active, pos, neg, posRule, negRule, o)));
    }

    /** The dominance rules of the learner. */
    @CEntryPoint(name = Constants.METHOD_PREFIX + API_PREFIX + "dominance")
    public static ObjectHandle dominance(IsolateThread thread, ObjectHandle dataHandle, ObjectHandle thetaHandle,
                                         ObjectHandle activeHandle, int ruleLevel, int privatePositive) {
        CoverData data = globalHandles.get(dataHandle);
        IntVar[][] theta = globalHandles.get(thetaHandle);
        IntVar[] active = globalHandles.get(activeHandle);
        return globalHandles.create(new Constraint("Dominance",
                new PropDominance(data, theta, active, ruleLevel != 0, privatePositive != 0)));
    }

    /** The exclusion bound of the learner. */
    @CEntryPoint(name = Constants.METHOD_PREFIX + API_PREFIX + "exclusion_bound")
    public static ObjectHandle exclusionBound(IsolateThread thread, ObjectHandle dataHandle,
                                              ObjectHandle thetaHandle, ObjectHandle activeHandle,
                                              ObjectHandle posHandle, ObjectHandle objHandle, long fnWeight,
                                              long fpWeight, long literalWeight, long ruleWeight, int maxLen) {
        CoverData data = globalHandles.get(dataHandle);
        IntVar[][] theta = globalHandles.get(thetaHandle);
        IntVar[] active = globalHandles.get(activeHandle);
        IntVar pos = globalHandles.get(posHandle);
        IntVar obj = globalHandles.get(objHandle);
        return globalHandles.create(new Constraint("ExclusionBound", new PropExclusionBound(data, theta, active, pos,
                obj, fnWeight, fpWeight, literalWeight, ruleWeight, maxLen)));
    }

    /** The extension bound of the learner (one rule). */
    @CEntryPoint(name = Constants.METHOD_PREFIX + API_PREFIX + "extension_bound")
    public static ObjectHandle extensionBound(IsolateThread thread, ObjectHandle dataHandle,
                                              ObjectHandle thetaHandle, ObjectHandle activeHandle,
                                              ObjectHandle objHandle, long fnWeight, long fpWeight,
                                              long literalWeight, long ruleWeight, int maxLen) {
        CoverData data = globalHandles.get(dataHandle);
        IntVar[] theta = globalHandles.get(thetaHandle);
        IntVar active = globalHandles.get(activeHandle);
        IntVar obj = globalHandles.get(objHandle);
        return globalHandles.create(new Constraint("ExtensionBound", new PropExtensionBound(data, theta, active, obj,
                fnWeight, fpWeight, literalWeight, ruleWeight, maxLen)));
    }

    /**
     * Installs a search of the learner (with last-conflict) on the model's solver; {@code kind} is the name of a
     * {@link SearchKind}. Returns 1, or 0 for an unknown kind.
     */
    @CEntryPoint(name = Constants.METHOD_PREFIX + API_PREFIX + "install_search")
    public static int installSearch(IsolateThread thread, ObjectHandle modelHandle, CCharPointer kind,
                                    ObjectHandle thetaHandle, ObjectHandle activeHandle, ObjectHandle posHandle,
                                    ObjectHandle negHandle, ObjectHandle posRuleHandle, ObjectHandle negRuleHandle,
                                    long seed, ObjectHandle dataHandle, int fnWeight, int fpWeight,
                                    int literalWeight) {
        Model model = globalHandles.get(modelHandle);
        SearchKind k;
        try {
            k = SearchKind.valueOf(CTypeConversion.toJavaString(kind));
        } catch (IllegalArgumentException e) {
            return 0;
        }
        IntVar[][] theta = globalHandles.get(thetaHandle);
        BoolVar[] active = globalHandles.get(activeHandle);
        IntVar pos = globalHandles.get(posHandle);
        IntVar neg = globalHandles.get(negHandle);
        IntVar[] posRule = globalHandles.get(posRuleHandle);
        IntVar[] negRule = globalHandles.get(negRuleHandle);
        CoverData data = globalHandles.get(dataHandle);
        DNFCover.Vars x = new DNFCover.Vars(theta, active, pos, neg, posRule, negRule);
        k.install(model, x, seed, data, fnWeight, fpWeight, literalWeight);
        return 1;
    }

    /**
     * Native {@code PropBlockCovers} (committee and disagreement searches of SnAcq). {@code spec}: the mask, then
     * the blocked covers, as hexadecimal integers separated by spaces (bit e = example e); the mask {@code -} for
     * none.
     */
    @CEntryPoint(name = Constants.METHOD_PREFIX + API_PREFIX + "block_covers")
    public static ObjectHandle blockCovers(IsolateThread thread, ObjectHandle dataHandle, ObjectHandle thetaHandle,
                                           ObjectHandle activeHandle, CCharPointer spec) {
        CoverData data = globalHandles.get(dataHandle);
        IntVar[][] theta = globalHandles.get(thetaHandle);
        IntVar[] active = globalHandles.get(activeHandle);
        String[] tok = CTypeConversion.toJavaString(spec).trim().split("\\s+");
        int w = data.nbWords();
        long[] mask = tok[0].equals("-") ? null : words(tok[0], w);
        long[][] blocked = new long[tok.length - 1][];
        for (int i = 1; i < tok.length; i++) {
            blocked[i - 1] = words(tok[i], w);
        }
        return globalHandles.create(new Constraint("BlockCovers",
                new PropBlockCovers(data, theta, active, blocked, mask)));
    }

    private static long[] words(String hex, int w) {
        BigInteger x = new BigInteger(hex, 16);
        long[] out = new long[w];
        for (int i = 0; i < w; i++) {
            out[i] = x.shiftRight(64 * i).longValue();
        }
        return out;
    }
}
