package com.tracewayapp.traceway.util;

import java.util.function.DoubleUnaryOperator;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Values computed by Go on amd64, to the last bit. Java's own functions differ from some of them. */
class PortableMathFunctionsTest {
    private static void assertValues(DoubleUnaryOperator function, double... pairs) {
        for (int i = 0; i < pairs.length; i += 2) {
            assertEquals(pairs[i + 1], function.applyAsDouble(pairs[i]), "at " + pairs[i]);
        }
    }

    @Test
    void exp() {
        assertValues(PortableMath::exp,
            122.125, 1.0919772800765654e+53,
            1.3730838986202167e-06, 1.0000013730848414);
    }

    @Test
    void log() {
        assertValues(PortableMath::log,
            818741.3580060529, 13.615523510768782,
            71.875, 4.2749284991175145,
            1.5395721603475722e+27, 62.60130207071009,
            34482223694723.04, 31.171465051950854);
    }

    @Test
    void log10() {
        assertValues(PortableMath::log10,
            16.87750864989166, 1.227308339241172,
            3.58266122840908e-270, -269.4457942561901,
            2.2218409742060047e+265, 265.3467129715732,
            3.614801607465844e+187, 187.55808446673507,
            461.2070224689191, 2.6638959113639493);
    }

    @Test
    void sin() {
        assertValues(PortableMath::sin,
            0.634071563680989, 0.5924298010030729,
            -1071.0243799286218, -0.255838476174688,
            -4603793198.913686, 0.4815468941320094,
            1190441988753302.8, -0.6203654717600275);
    }

    @Test
    void cos() {
        assertValues(PortableMath::cos,
            -1.5618903392697847, 0.008905869793449976,
            -0.10128855984509111, 0.9948746979361207,
            9924459854884.91, 0.9988243635807629,
            -4.911723978643604e+230, 0.906307019462413);
    }

    @Test
    void tan() {
        assertValues(PortableMath::tan,
            -1815.067565913271, 0.9754824084636785,
            -76.875, -10.604674932137225,
            1.6862404301304354e+16, 0.6493556826521328,
            8.935621901062756e+201, -0.4909138759101803);
    }
}
