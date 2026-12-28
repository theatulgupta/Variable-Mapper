package com.example.sample;

public class Calculator {
    private final int base;

    public Calculator(int base) {
        this.base = base;
    }

    public int add(int left, int right) {
        int total = left + right + this.base;
        return total;
    }

    public int doubleValue(int input) {
        int result = input * 2;
        if (result > 20) {
            result = result - 3;
        }
        return result;
    }

    // intentionally unreachable from App.main to verify reachability filtering
    public int unusedMethod(int x) {
        int temp = x * x;
        return temp;
    }
}
