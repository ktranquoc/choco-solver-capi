package org.chocosolver.capi;

import io.gitlab.chaver.mining.patterns.constraints.PropAdequateClosure;
import io.gitlab.chaver.mining.patterns.constraints.PropAdequateClosureDC;
import io.gitlab.chaver.mining.patterns.constraints.PropAdequateClosureWC;
import io.gitlab.chaver.mining.patterns.constraints.PropCoverSize;
import io.gitlab.chaver.mining.patterns.io.TransactionalDatabase;
import io.gitlab.chaver.mining.patterns.measure.compute.Freq1Computer;
import io.gitlab.chaver.mining.patterns.measure.compute.FreqComputer;
import io.gitlab.chaver.mining.patterns.measure.compute.MaxFreqComputer;
import io.gitlab.chaver.mining.patterns.measure.compute.MaxValComputer;
import io.gitlab.chaver.mining.patterns.measure.compute.MeanValComputer;
import io.gitlab.chaver.mining.patterns.measure.compute.MeasureComputer;
import io.gitlab.chaver.mining.patterns.measure.compute.MinValComputer;
import io.gitlab.chaver.mining.patterns.search.loop.monitors.SkylineMonitor;
import io.gitlab.chaver.mining.patterns.search.strategy.selectors.variables.MinCov;
import org.chocosolver.solver.Model;
import org.chocosolver.solver.constraints.Constraint;
import org.chocosolver.solver.search.strategy.Search;
import org.chocosolver.solver.search.strategy.selectors.values.IntDomainMin;
import org.chocosolver.solver.variables.BoolVar;
import org.chocosolver.solver.variables.IntVar;
import org.graalvm.nativeimage.IsolateThread;
import org.graalvm.nativeimage.ObjectHandle;
import org.graalvm.nativeimage.ObjectHandles;
import org.graalvm.nativeimage.c.function.CEntryPoint;
import org.graalvm.nativeimage.c.type.CCharPointer;
import org.graalvm.nativeimage.c.type.CTypeConversion;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;

/**
 * C entry points to the hot parts of ClosedSky (Choco-Mining, Vernerey and Loudni): the CoverSize and AdequateClosure
 * propagators and the MinCov variable selector, so that the Python port (pychoco_mining.patterns) posts them instead
 * of its Python propagators. The Java sources are those of Choco-Mining 1.0.2 (package io.gitlab.chaver.mining.patterns,
 * MIT licence), with AdequateClosure taking its measure computers directly instead of Measure objects.
 */
public class MiningApi {

    private static final String API_PREFIX = "MiningApi_";

    private static final ObjectHandles globalHandles = ObjectHandles.getGlobal();

    /**
     * A transactional database from a list of tokens separated by spaces: {@code nbTransactions nbItems nbClass
     * nbValues}, then for every item its id and its transactions as a hexadecimal integer (bit t = transaction t),
     * then for every value file the {@code nbItems} values.
     */
    @CEntryPoint(name = Constants.METHOD_PREFIX + API_PREFIX + "database")
    public static ObjectHandle database(IsolateThread thread, CCharPointer spec) {
        String[] tok = CTypeConversion.toJavaString(spec).trim().split("\\s+");
        int p = 0;
        int nbTransactions = Integer.parseInt(tok[p++]);
        int nbItems = Integer.parseInt(tok[p++]);
        int nbClass = Integer.parseInt(tok[p++]);
        int nbValues = Integer.parseInt(tok[p++]);
        int[] items = new int[nbItems];
        BitSet[] vertical = new BitSet[nbItems];
        for (int i = 0; i < nbItems; i++) {
            items[i] = Integer.parseInt(tok[p++]);
            BigInteger b = new BigInteger(tok[p++], 16);
            vertical[i] = BitSet.valueOf(reverse(b.toByteArray()));
        }
        int[][] values = new int[nbValues][nbItems];
        for (int v = 0; v < nbValues; v++) {
            for (int i = 0; i < nbItems; i++) {
                values[v][i] = Integer.parseInt(tok[p++]);
            }
        }
        return globalHandles.create(new TransactionalDatabase(items, values, nbClass, vertical, nbTransactions));
    }

    private static byte[] reverse(byte[] big) {
        byte[] little = new byte[big.length];
        for (int i = 0; i < big.length; i++) {
            little[i] = big[big.length - 1 - i];
        }
        return little;
    }

    /** CoverSize: {@code freq} is the frequency of the itemset {@code items} (of the first class with classCover). */
    @CEntryPoint(name = Constants.METHOD_PREFIX + API_PREFIX + "cover_size")
    public static ObjectHandle coverSize(IsolateThread thread, ObjectHandle dbHandle, ObjectHandle freqHandle,
                                         ObjectHandle itemsHandle, int classCover) {
        TransactionalDatabase db = globalHandles.get(dbHandle);
        IntVar freq = globalHandles.get(freqHandle);
        BoolVar[] items = globalHandles.get(itemsHandle);
        return globalHandles.create(new Constraint("CoverSize", new PropCoverSize(db, freq, items, classCover != 0)));
    }

    /**
     * AdequateClosure (domain consistency, or the weak version with {@code wc}) for the measures of {@code measures}:
     * tokens {@code freq}, {@code freq1}, {@code maxfreq}, {@code min:N}, {@code max:N}, {@code mean:N} (N = value
     * file), separated by spaces. Null for an unknown measure.
     */
    @CEntryPoint(name = Constants.METHOD_PREFIX + API_PREFIX + "adequate_closure")
    public static ObjectHandle adequateClosure(IsolateThread thread, ObjectHandle dbHandle, CCharPointer measures,
                                               ObjectHandle itemsHandle, int wc) {
        TransactionalDatabase db = globalHandles.get(dbHandle);
        BoolVar[] items = globalHandles.get(itemsHandle);
        Model model = items[0].getModel();
        List<MeasureComputer> computers = new ArrayList<>();
        for (String m : CTypeConversion.toJavaString(measures).trim().split("\\s+")) {
            String[] kv = m.split(":");
            switch (kv[0]) {
                case "freq" -> computers.add(new FreqComputer(db, model));
                case "freq1" -> computers.add(new Freq1Computer(db, model));
                case "maxfreq" -> computers.add(new MaxFreqComputer(db, model));
                case "min" -> computers.add(new MinValComputer(db, model, Integer.parseInt(kv[1])));
                case "max" -> computers.add(new MaxValComputer(db, model, Integer.parseInt(kv[1])));
                case "mean" -> computers.add(new MeanValComputer(db, model, Integer.parseInt(kv[1])));
                default -> {
                    return globalHandles.create(null);
                }
            }
        }
        PropAdequateClosure prop = wc != 0 ? new PropAdequateClosureWC(db, computers, items)
                : new PropAdequateClosureDC(db, computers, items);
        return globalHandles.create(new Constraint("AdequateClosure", prop));
    }

    /** The search of ClosedSky: MinCov over the items, smallest value first. */
    @CEntryPoint(name = Constants.METHOD_PREFIX + API_PREFIX + "install_mincov")
    public static int installMinCov(IsolateThread thread, ObjectHandle modelHandle, ObjectHandle dbHandle,
                                    ObjectHandle itemsHandle) {
        Model model = globalHandles.get(modelHandle);
        TransactionalDatabase db = globalHandles.get(dbHandle);
        BoolVar[] items = globalHandles.get(itemsHandle);
        model.getSolver().setSearch(Search.intVarSearch(new MinCov(model, db), new IntDomainMin(), items));
        return 1;
    }

    /**
     * The skypattern monitor: a Pareto maximizer of {@code objectives}, posted and plugged on the model of the items;
     * each archived point also records the values of {@code record} and the indices of the items set to 1.
     */
    @CEntryPoint(name = Constants.METHOD_PREFIX + API_PREFIX + "skyline")
    public static ObjectHandle skyline(IsolateThread thread, ObjectHandle objHandle, ObjectHandle recordHandle,
                                       ObjectHandle itemsHandle, int strict) {
        IntVar[] obj = globalHandles.get(objHandle);
        IntVar[] record = globalHandles.get(recordHandle);
        BoolVar[] items = globalHandles.get(itemsHandle);
        Model model = items[0].getModel();
        SkylineMonitor m = new SkylineMonitor(obj, record, items, strict != 0);
        model.post(new Constraint("Pareto", m));
        model.getSolver().plugMonitor(m);
        return globalHandles.create(m);
    }

    /** Number of archived points. */
    @CEntryPoint(name = Constants.METHOD_PREFIX + API_PREFIX + "skyline_size")
    public static int skylineSize(IsolateThread thread, ObjectHandle h) {
        return ((SkylineMonitor) globalHandles.get(h)).getArchive().size();
    }

    /** Number of items of archived point i. */
    @CEntryPoint(name = Constants.METHOD_PREFIX + API_PREFIX + "skyline_nb_items")
    public static int skylineNbItems(IsolateThread thread, ObjectHandle h, int i) {
        return ((SkylineMonitor) globalHandles.get(h)).getArchive().get(i).items.length;
    }

    /** Index (in the item variables) of item j of archived point i. */
    @CEntryPoint(name = Constants.METHOD_PREFIX + API_PREFIX + "skyline_item")
    public static int skylineItem(IsolateThread thread, ObjectHandle h, int i, int j) {
        return ((SkylineMonitor) globalHandles.get(h)).getArchive().get(i).items[j];
    }

    /** Value of recorded variable k for archived point i. */
    @CEntryPoint(name = Constants.METHOD_PREFIX + API_PREFIX + "skyline_value")
    public static int skylineValue(IsolateThread thread, ObjectHandle h, int i, int k) {
        return ((SkylineMonitor) globalHandles.get(h)).getArchive().get(i).record[k];
    }
}
