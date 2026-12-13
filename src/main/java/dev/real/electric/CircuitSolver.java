package dev.real.electric;

import java.util.Arrays;
import java.util.List;

/** Steady-state DC nodal analysis with voltages in volts and branch resistances in ohms. */
public final class CircuitSolver {
    private CircuitSolver() {}

    /** Current from a to b is (Va - Vb - emf) / ohms. Endpoint b may be -1 for ground. */
    public record Branch(int a, int b, double ohms, double emf) {}

    /**
     * Returns one voltage per node. In each floating component the lowest-indexed node defines zero.
     * Invalid inputs are rejected with IllegalArgumentException. Arithmetic failure is reported
     * with ArithmeticException so a caller can disconnect the affected network.
     */
    public static double[] solve(int count, List<Branch> branches) {
        if (count < 0 || count > 4096 || branches == null) {
            throw new IllegalArgumentException("Expected 0 to 4096 nodes and a branch list");
        }
        var graph = new Network(count, branches);
        double[] solution = count < 64 ? graph.solveDense() : graph.solveSparse();
        for (double voltage : solution) {
            if (!Double.isFinite(voltage)) {
                throw new ArithmeticException("Non-finite circuit voltage");
            }
        }
        return Arrays.copyOf(solution, count);
    }

    private record Edge(int a, int b, double conductance, double ohms) {}

    private static final class Network {
        private final int ground;
        private final Edge[] edges;
        private final double[] rhs;
        private final boolean[] fixed;
        private final int[] parent;
        private final double[] parentOhms;
        private final int[] traversal;
        private int visited;
        private int treeEdges;

        Network(int count, List<Branch> branches) {
            ground = count;
            int size = count + 1;
            edges = new Edge[branches.size()];
            rhs = new double[size];
            fixed = new boolean[size];
            parent = new int[size];
            Arrays.fill(parent, -1);
            parentOhms = new double[size];
            traversal = new int[size];
            int[] first = new int[size];
            Arrays.fill(first, -1);
            int[] next = new int[2 * edges.length];
            int index = 0;
            for (Branch branch : branches) {
                if (branch == null || branch.a() < 0 || branch.a() >= count
                        || branch.b() < -1 || branch.b() >= count || branch.a() == branch.b()
                        || !(branch.ohms() > 0) || !Double.isFinite(branch.ohms())
                        || !Double.isFinite(branch.emf())) {
                    throw new IllegalArgumentException("Invalid circuit branch: " + branch);
                }
                int a = branch.a();
                int b = branch.b() == -1 ? ground : branch.b();
                double g = 1.0 / branch.ohms();
                double injection = g * branch.emf();
                if (!Double.isFinite(g) || !Double.isFinite(injection)) {
                    throw new IllegalArgumentException("Circuit branch exceeds numerical range: " + branch);
                }
                edges[index] = new Edge(a, b, g, branch.ohms());
                rhs[a] += injection;
                if (b != ground) rhs[b] -= injection;
                next[2 * index] = first[a];
                first[a] = 2 * index;
                next[2 * index + 1] = first[b];
                first[b] = 2 * index + 1;
                index++;
            }
            traverse(ground, first, next);
            for (int node = 0; node < count; node++) {
                if (parent[node] == -1) traverse(node, first, next);
                if (!Double.isFinite(rhs[node])) {
                    throw new ArithmeticException("Non-finite nodal current injection");
                }
            }
        }

        private void traverse(int root, int[] first, int[] next) {
            int start = visited;
            fixed[root] = true;
            rhs[root] = 0;
            parent[root] = root;
            traversal[visited++] = root;
            for (int i = start; i < visited; i++) {
                int node = traversal[i];
                for (int arc = first[node]; arc != -1; arc = next[arc]) {
                    Edge edge = edges[arc / 2];
                    int neighbor = (arc & 1) == 0 ? edge.b() : edge.a();
                    if (parent[neighbor] == -1) {
                        treeEdges++;
                        parent[neighbor] = node;
                        parentOhms[neighbor] = edge.ohms();
                        traversal[visited++] = neighbor;
                    }
                }
            }
        }

        private double[] solveDense() {
            double[][] matrix = new double[ground][ground];
            for (Edge edge : edges) {
                int a = edge.a();
                int b = edge.b();
                double g = edge.conductance();
                if (!fixed[a]) matrix[a][a] += g;
                if (!fixed[b]) matrix[b][b] += g;
                if (!fixed[a] && !fixed[b]) {
                    matrix[a][b] -= g;
                    matrix[b][a] -= g;
                }
            }
            for (int i = 0; i < ground; i++) {
                if (fixed[i]) matrix[i][i] = 1;
            }
            // The reduced conductance matrix is symmetric positive definite.
            for (int col = 0; col < ground; col++) {
                double pivot = matrix[col][col];
                if (!(pivot > 0) || !Double.isFinite(pivot)) {
                    throw new ArithmeticException("Invalid circuit matrix pivot");
                }
                for (int row = col + 1; row < ground; row++) {
                    if (matrix[row][col] == 0) continue;
                    double multiplier = matrix[row][col] / pivot;
                    for (int k = col + 1; k < ground; k++) {
                        matrix[row][k] -= multiplier * matrix[col][k];
                    }
                    rhs[row] -= multiplier * rhs[col];
                }
            }
            double[] result = new double[rhs.length];
            for (int row = ground - 1; row >= 0; row--) {
                double value = rhs[row];
                for (int col = row + 1; col < ground; col++) {
                    value -= matrix[row][col] * result[col];
                }
                result[row] = value / matrix[row][row];
            }
            return result;
        }

        private double[] solveSparse() {
            double[] result = new double[rhs.length];
            double[] residual = rhs.clone();
            double initialError = maxAbs(residual);
            if (initialError == 0) return result;
            double tolerance = initialError * 1e-10;
            double[] correction = new double[rhs.length];
            double[] direction = new double[rhs.length];
            double[] product = new double[rhs.length];
            // A nearly acyclic network converges quickly with the tree alone. Meshes benefit
            // from retaining all original branch positions in an incomplete factorization.
            SparseFactor factor = edges.length - treeEdges > 16 ? new SparseFactor() : null;
            if (factor != null && !factor.factorize()) factor = null;
            applyPreconditioner(factor, residual, direction);
            double energy = dot(residual, direction);
            for (int step = 0; step < 2 * ground; step++) {
                double conductanceEnergy = multiply(direction, product);
                if (!(conductanceEnergy > 0) || !(energy > 0)) break;
                double alpha = energy / conductanceEnergy;
                if (!Double.isFinite(alpha)) break;
                for (int i = 0; i < ground; i++) {
                    result[i] += alpha * direction[i];
                    residual[i] -= alpha * product[i];
                }
                boolean restart = maxAbs(residual) <= tolerance;
                if (restart) {
                    // Recompute the residual from the voltages to detect recursive round-off.
                    multiply(result, product);
                    for (int i = 0; i < ground; i++) residual[i] = rhs[i] - product[i];
                    if (maxAbs(residual) <= tolerance) return result;
                }
                applyPreconditioner(factor, residual, correction);
                double nextEnergy = dot(residual, correction);
                double beta = restart ? 0 : nextEnergy / energy;
                for (int i = 0; i < ground; i++) {
                    direction[i] = correction[i] + beta * direction[i];
                }
                energy = nextEnergy;
            }
            throw new ArithmeticException("Circuit solver did not converge");
        }

        private double multiply(double[] voltage, double[] current) {
            Arrays.fill(current, 0);
            double energy = 0;
            for (Edge edge : edges) {
                int a = edge.a();
                int b = edge.b();
                double difference = voltage[a] - voltage[b];
                double flow = difference * edge.conductance();
                if (!fixed[a]) current[a] += flow;
                if (!fixed[b]) current[b] -= flow;
                energy += difference * flow;
            }
            return energy;
        }

        private void applyPreconditioner(SparseFactor factor, double[] current, double[] voltage) {
            if (factor == null) applyTreeInverse(current, voltage);
            else factor.apply(current, voltage);
        }

        private final class SparseFactor {
            private final double[] diagonal = new double[rhs.length];
            private final int[] rowStart = new int[rhs.length + 1];
            private final int[] columns = new int[edges.length];
            private final double[] weights = new double[edges.length];

            SparseFactor() {
                long[] positions = new long[edges.length];
                int length = 0;
                for (int i = 0; i < edges.length; i++) {
                    Edge edge = edges[i];
                    int a = edge.a();
                    int b = edge.b();
                    double g = edge.conductance();
                    if (!fixed[a]) diagonal[a] += g;
                    if (!fixed[b]) diagonal[b] += g;
                    if (!fixed[a] && !fixed[b]) {
                        int row = Math.max(a, b);
                        int col = Math.min(a, b);
                        long position = row * (long) ground + col;
                        positions[length++] = (position << 32) | i;
                    }
                }
                Arrays.sort(positions, 0, length);
                int entries = 0;
                int row = 0;
                long previousPosition = -1;
                for (int i = 0; i < length; i++) {
                    long position = positions[i] >>> 32;
                    int nextRow = (int) (position / ground);
                    while (row < nextRow) rowStart[++row] = entries;
                    if (position != previousPosition) {
                        columns[entries++] = (int) (position % ground);
                        previousPosition = position;
                    }
                    weights[entries - 1] -= edges[(int) positions[i]].conductance();
                }
                while (row < rhs.length) rowStart[++row] = entries;
            }

            boolean factorize() {
                int entries = rowStart[rhs.length];
                int[] columnStart = new int[rhs.length + 1];
                for (int i = 0; i < entries; i++) columnStart[columns[i] + 1]++;
                for (int i = 1; i < columnStart.length; i++) {
                    // Avoid a quadratic fill search on a high-degree hub.
                    if (columnStart[i] > 32) return false;
                    columnStart[i] += columnStart[i - 1];
                }
                int[] cursor = columnStart.clone();
                int[] rows = new int[entries];
                int[] positions = new int[entries];
                for (int row = 0; row < rhs.length; row++) {
                    for (int entry = rowStart[row]; entry < rowStart[row + 1]; entry++) {
                        int position = cursor[columns[entry]]++;
                        rows[position] = row;
                        positions[position] = entry;
                    }
                }
                for (int col = 0; col < rhs.length; col++) {
                    double pivot = fixed[col] ? 1 : diagonal[col];
                    if (!(pivot > 0) || !Double.isFinite(pivot)) return false;
                    diagonal[col] = Math.sqrt(pivot);
                    for (int i = columnStart[col]; i < columnStart[col + 1]; i++) {
                        weights[positions[i]] /= diagonal[col];
                    }
                    for (int i = columnStart[col]; i < columnStart[col + 1]; i++) {
                        int row = rows[i];
                        double value = weights[positions[i]];
                        diagonal[row] -= value * value;
                        for (int j = columnStart[col]; j < i; j++) {
                            int otherRow = rows[j];
                            double update = value * weights[positions[j]];
                            int location = Arrays.binarySearch(columns, rowStart[row], rowStart[row + 1], otherRow);
                            if (location >= 0) {
                                weights[location] -= update;
                            } else {
                                // Approximate the missing off-diagonal update on both diagonals.
                                // Leaving a fraction out preserves a positive pivot in floating meshes.
                                diagonal[row] -= 0.97 * update;
                                diagonal[otherRow] -= 0.97 * update;
                            }
                        }
                    }
                }
                return true;
            }

            void apply(double[] current, double[] voltage) {
                System.arraycopy(current, 0, voltage, 0, current.length);
                for (int row = 0; row < rhs.length; row++) {
                    double value = voltage[row];
                    for (int entry = rowStart[row]; entry < rowStart[row + 1]; entry++) {
                        value -= weights[entry] * voltage[columns[entry]];
                    }
                    voltage[row] = value / diagonal[row];
                }
                for (int row = rhs.length - 1; row >= 0; row--) {
                    voltage[row] /= diagonal[row];
                    for (int entry = rowStart[row]; entry < rowStart[row + 1]; entry++) {
                        voltage[columns[entry]] -= weights[entry] * voltage[row];
                    }
                }
            }
        }

        private void applyTreeInverse(double[] current, double[] voltage) {
            // A tree edge carries the sum of the injections in its child subtree.
            // Recover voltages by integrating those currents from the reference nodes.
            System.arraycopy(current, 0, voltage, 0, current.length);
            for (int i = visited - 1; i >= 0; i--) {
                int node = traversal[i];
                if (!fixed[node]) voltage[parent[node]] += voltage[node];
            }
            for (int i = 0; i < visited; i++) {
                int node = traversal[i];
                voltage[node] = fixed[node] ? 0 : voltage[parent[node]] + parentOhms[node] * voltage[node];
            }
        }

        private static double dot(double[] a, double[] b) {
            double result = 0;
            for (int i = 0; i < a.length; i++) result += a[i] * b[i];
            return result;
        }

        private static double maxAbs(double[] values) {
            double result = 0;
            for (double value : values) result = Math.max(result, Math.abs(value));
            return result;
        }
    }
}
