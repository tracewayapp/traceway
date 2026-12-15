package tracequery

import (
	"math"
	"testing"
)

func TestHistogramBucketPowerOfTwoBoundaries(t *testing.T) {
	for _, bound := range []float64{math.SmallestNonzeroFloat64, 1.0 / 1024, 1024, 1 << 50} {
		if got := histogramBucket(bound); got != bound {
			t.Errorf("bucket for %g = %g", bound, got)
		}
		above := math.Nextafter(bound, math.Inf(1))
		if got := histogramBucket(above); got != 2*bound {
			t.Errorf("bucket for %g = %g, want %g", above, got, 2*bound)
		}
	}
}
