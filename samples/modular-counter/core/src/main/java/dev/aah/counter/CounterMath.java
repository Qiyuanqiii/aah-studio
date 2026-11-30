package dev.aah.counter;

import org.apache.commons.codec.DecoderException;
import org.apache.commons.codec.binary.Hex;

public final class CounterMath {
    private CounterMath() {}

    public static int next(int count, String hexStep) {
        try {
            byte[] step = Hex.decodeHex(hexStep.toCharArray());
            if (step.length != 1) throw new IllegalArgumentException("Expected one byte");
            return count + (step[0] & 255);
        } catch (DecoderException malformed) {
            throw new IllegalArgumentException("Invalid hexadecimal step", malformed);
        }
    }
}
