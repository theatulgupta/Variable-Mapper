package com.mapper.core.model;

// represents one published mapping from an IR variable name to a Java source name or expression
public record MappingEntry(String irVariable, String srcVariable, int line)
        implements Comparable<MappingEntry> {

    @Override
    public int compareTo(MappingEntry other) {
        int byLine = Integer.compare(this.line, other.line);
        if (byLine != 0) {
            return byLine;
        }
        int byIr = this.irVariable.compareTo(other.irVariable);
        if (byIr != 0) {
            return byIr;
        }
        return this.srcVariable.compareTo(other.srcVariable);
    }
}
