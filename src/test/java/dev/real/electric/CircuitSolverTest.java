package dev.real.electric;

import java.util.ArrayList;
import java.util.List;

import dev.real.electric.CircuitSolver.Branch;

public final class CircuitSolverTest {
    public static void main(String[] args) {
        groundedCircuitReportsLoadVoltage();
        longWireMatchesHandCalculation();
        shortCircuitDrawsSourceLimitedCurrent();
        parallelLampsPullDownTerminalVoltage();
        sourcesCanDriveCurrentIntoEachOther();
        floatingCircuitKeepsVoltageDifferences();
        solvesLargeSparseChain();
        solvesLargeSparseCircuitWithCycles();
        solvesGridWithManyCycles();
        rejectsInvalidBranches();
        System.out.println("CircuitSolver checks passed");
    }

    private static void groundedCircuitReportsLoadVoltage() {
        var voltage = CircuitSolver.solve(2, List.of(
                new Branch(0, -1, 0.5, 12), new Branch(0, 1, 0.0336, 0), new Branch(1, -1, 7.2, 0)));
        close(11.224164684, voltage[0], 1e-6);
        close(11.172028551, voltage[1], 1e-6);
    }

    private static void longWireMatchesHandCalculation() {
        var voltage = CircuitSolver.solve(2, List.of(
                new Branch(0, -1, 0.5, 12), new Branch(0, 1, 3.36, 0), new Branch(1, -1, 7.2, 0)));
        close(7.811934901, voltage[1], 1e-6);
    }

    private static void shortCircuitDrawsSourceLimitedCurrent() {
        var voltage = CircuitSolver.solve(1, List.of(
                new Branch(0, -1, 0.5, 24), new Branch(0, -1, 0.01, 0)));
        close(47.058823529, voltage[0] / 0.01, 1e-6);
    }

    private static void parallelLampsPullDownTerminalVoltage() {
        var voltage = CircuitSolver.solve(1, List.of(new Branch(0, -1, 0.5, 12),
                new Branch(0, -1, 7.2, 0), new Branch(0, -1, 7.2, 0), new Branch(0, -1, 7.2, 0)));
        close(9.931034483, voltage[0], 1e-6);
    }

    private static void sourcesCanDriveCurrentIntoEachOther() {
        var voltage = CircuitSolver.solve(1, List.of(new Branch(0, -1, 0.5, 12), new Branch(0, -1, 1, 6)));
        close(10, voltage[0], 1e-12);
        close(-4, (voltage[0] - 12) / 0.5, 1e-12);
        close(4, voltage[0] - 6, 1e-12);
    }

    private static void floatingCircuitKeepsVoltageDifferences() {
        var voltage = CircuitSolver.solve(5, List.of(new Branch(1, 0, 0.5, 12),
                new Branch(1, 0, 7.2, 0), new Branch(4, -1, 1, 6), new Branch(1, 3, 1, 0)));
        close(0, voltage[0], 1e-12);
        close(11.220779221, voltage[1] - voltage[0], 1e-6);
        close(0, voltage[2], 1e-12);
        close(voltage[1], voltage[3], 1e-12);
        close(6, voltage[4], 1e-12);
    }

    private static void solvesLargeSparseChain() {
        var branches = new ArrayList<Branch>();
        branches.add(new Branch(0, -1, 0.5, 12));
        for (int i = 1; i < 4096; i++) {
            branches.add(new Branch(i - 1, i, 0.0168, 0));
        }
        branches.add(new Branch(4095, -1, 7.2, 0));
        var voltage = CircuitSolver.solve(4096, branches);
        double amperes = 12 / (0.5 + 4095 * 0.0168 + 7.2);
        close(12 - amperes * 0.5, voltage[0], 1e-6);
        close(amperes * (2047 * 0.0168 + 7.2), voltage[2048], 1e-6);
        close(amperes * 7.2, voltage[4095], 1e-6);
    }

    private static void solvesLargeSparseCircuitWithCycles() {
        var branches = new ArrayList<Branch>();
        branches.add(new Branch(0, -1, 0.5, 12));
        for (int i = 1; i < 256; i++) {
            branches.add(new Branch(i - 1, i, 1, 0));
            branches.add(new Branch(i - 1, i, 1, 0));
        }
        branches.add(new Branch(255, -1, 7.2, 0));
        var voltage = CircuitSolver.solve(256, branches);
        close(12 * 7.2 / (0.5 + 255 * 0.5 + 7.2), voltage[255], 1e-6);
    }

    private static void solvesGridWithManyCycles() {
        var branches = new ArrayList<Branch>();
        branches.add(new Branch(0, -1, 0.5, 12));
        for (int i = 1; i < 4096; i++) {
            if (i % 64 != 0) branches.add(new Branch(i - 1, i, 0.0168, 0));
            if (i >= 64) branches.add(new Branch(i - 64, i, 0.0168, 0));
        }
        branches.add(new Branch(4095, -1, 7.2, 0));
        var voltage = CircuitSolver.solve(4096, branches);
        close(voltage[1], voltage[64], 1e-6);
        double[] netCurrent = new double[voltage.length];
        for (Branch branch : branches) {
            double otherVoltage = branch.b() == -1 ? 0 : voltage[branch.b()];
            double amperes = (voltage[branch.a()] - otherVoltage - branch.emf()) / branch.ohms();
            netCurrent[branch.a()] += amperes;
            if (branch.b() != -1) netCurrent[branch.b()] -= amperes;
        }
        for (double amperes : netCurrent) close(0, amperes, 1e-7);
    }

    private static void rejectsInvalidBranches() {
        for (Branch branch : List.of(new Branch(0, -1, 0, 0), new Branch(0, -1, -1, 0),
                new Branch(0, -1, Double.NaN, 0), new Branch(0, -1, 1, Double.POSITIVE_INFINITY),
                new Branch(1, -1, 1, 0), new Branch(0, -2, 1, 0))) {
            try {
                CircuitSolver.solve(1, List.of(branch));
                throw new AssertionError("Invalid branch accepted: " + branch);
            } catch (IllegalArgumentException expected) {
                // Invalid networks are rejected before solving.
            }
        }
    }

    private static void close(double expected, double actual, double tolerance) {
        if (!(Math.abs(expected - actual) <= tolerance)) {
            throw new AssertionError("Expected " + expected + " within " + tolerance + ", got " + actual);
        }
    }
}
