package com.example.sample;

public class App {
    private static int sharedOffset = 10;

    public static void main(String[] args) {
        int count = args.length;
        Calculator calc = new Calculator(sharedOffset);
        int sum = calc.add(count, 5);
        int doubled = calc.doubleValue(sum);
        String label = formatResult(doubled);
        System.out.println(label);
    }

    public static String formatResult(int value) {
        int adjusted = value + 1;
        return "result=" + adjusted;
    }
}
