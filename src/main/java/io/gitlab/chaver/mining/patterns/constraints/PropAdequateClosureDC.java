/*
 * This file is part of io.gitlab.chaver:choco-mining (https://gitlab.com/chaver/choco-mining)
 *
 * Copyright (c) 2023, IMT Atlantique
 *
 * Licensed under the MIT license.
 *
 * See LICENSE file in the project root for full license information.
 */
package io.gitlab.chaver.mining.patterns.constraints;

import io.gitlab.chaver.mining.patterns.io.TransactionalDatabase;
import io.gitlab.chaver.mining.patterns.measure.compute.MeasureComputer;
import org.chocosolver.solver.exception.ContradictionException;
import org.chocosolver.solver.variables.BoolVar;

import java.util.List;

public class PropAdequateClosureDC extends PropAdequateClosure {

    public PropAdequateClosureDC(TransactionalDatabase database, List<MeasureComputer> computers, BoolVar[] items) {
        super(database, computers, items);
    }

    @Override
    public void checkDC() throws ContradictionException {
        rule3();
    }
}
