package dev.real.electric.api;

public record GridView(int blocks, int nodes, double voltage, double current, double powerW) {
    public static final GridView EMPTY = new GridView(0, 0, 0, 0, 0);
}
